package com.mexcai.trader

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Multi-Exchange Real-Time Futures WebSocket Client supporting:
 *  - MEXC Futures:    wss://contract.mexc.com/edge (sub.tickers + sub.ticker, ping {"method":"ping"})
 *  - Bybit V5 Linear: wss://stream.bybit.com/v5/public/linear (tickers.<SYM> snapshot+delta, ping {"op":"ping"})
 *  - Binance USDT-M:  wss://fstream.binance.com/ws/!miniTicker@arr
 */
class MexcWebSocketClient(
    private val onTickersReceived: (List<TickerSnapshot>) -> Unit,
    private val onStateChanged: (state: String, connected: Boolean, gapMs: Long) -> Unit
) {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ExchangeWsHeartbeat").apply { isDaemon = true }
    }

    private val shouldRun = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val consecutivePrimaryFailures = AtomicInteger(0)
    private val reconnectAttempt = AtomicInteger(0)

    private val subLock = Any()
    private val subscribedKeys = ConcurrentHashMap.newKeySet<String>()
    private val desiredSymbols = LinkedHashSet<String>() // guarded by subLock so BTC + open trades stay first

    @Volatile private var primaryExchange: String = ExchangeConfig.MEXC
    @Volatile private var connectedExchange: String = ExchangeConfig.MEXC
    @Volatile private var activeSocket: WebSocket? = null
    @Volatile private var lastMessageAtMs: Long = 0L
    @Volatile private var disconnectedSinceMs: Long = 0L
    @Volatile private var backupSinceMs: Long = 0L

    private var heartbeatTask: ScheduledFuture<*>? = null
    private var reconnectTask: ScheduledFuture<*>? = null

    fun start(initialSymbols: Set<String> = emptySet(), exchange: String = AppRuntime.activeExchange()) {
        val normEx = ExchangeConfig.normalize(exchange)
        val exchangeChanged = normEx != primaryExchange
        primaryExchange = normEx

        val ordered = LinkedHashSet<String>()
        ordered.add("BTCUSDT")
        initialSymbols.forEach { s ->
            val norm = s.uppercase(Locale.US).replace("_", "")
            if (norm.endsWith("USDT")) ordered.add(norm)
        }
        synchronized(subLock) {
            desiredSymbols.clear()
            desiredSymbols.addAll(ordered)
        }

        if (!shouldRun.compareAndSet(false, true)) {
            if (exchangeChanged) {
                restartForExchange(normEx, ordered)
            } else {
                syncSubscriptions(ordered)
            }
            return
        }
        consecutivePrimaryFailures.set(0)
        reconnectAttempt.set(0)
        startHeartbeatWatchdog()
        connectNow()
    }

    fun restartForExchange(exchange: String, symbols: Set<String> = emptySet()) {
        val normEx = ExchangeConfig.normalize(exchange)
        primaryExchange = normEx
        synchronized(subLock) {
            desiredSymbols.clear()
            desiredSymbols.add("BTCUSDT")
            symbols.forEach { s ->
                val norm = s.uppercase(Locale.US).replace("_", "")
                if (norm.endsWith("USDT")) desiredSymbols.add(norm)
            }
        }
        if (!shouldRun.get()) return
        consecutivePrimaryFailures.set(0)
        reconnectAttempt.set(0)
        reconnectTask?.cancel(false)
        connected.set(false)
        subscribedKeys.clear()
        try { activeSocket?.cancel() } catch (_: Exception) {}
        activeSocket = null
        connectNow()
    }

    fun stop() {
        shouldRun.set(false)
        connected.set(false)
        heartbeatTask?.cancel(false)
        heartbeatTask = null
        reconnectTask?.cancel(false)
        reconnectTask = null
        subscribedKeys.clear()
        try {
            activeSocket?.close(1000, "Scanner stopped")
        } catch (_: Exception) {
        }
        activeSocket = null
        AppRuntime.wsSubscribedCount = 0
        onStateChanged("OFF", false, 0L)
    }

    fun shutdown() {
        stop()
        try { scheduler.shutdownNow() } catch (_: Exception) {}
        try { client.dispatcher.executorService.shutdown() } catch (_: Exception) {}
        try { client.connectionPool.evictAll() } catch (_: Exception) {}
    }

    fun isConnected(): Boolean = connected.get() && (System.currentTimeMillis() - lastMessageAtMs) < 55_000L

    fun syncSubscriptions(symbols: Set<String>) = synchronized(subLock) {
        val nextSet = LinkedHashSet<String>()
        nextSet.add("BTCUSDT")
        for (s in symbols) {
            val norm = s.uppercase(Locale.US).replace("_", "")
            if (norm.endsWith("USDT")) nextSet.add(norm)
        }
        desiredSymbols.clear()
        desiredSymbols.addAll(nextSet)

        val ws = activeSocket ?: return
        if (!connected.get()) return

        when (connectedExchange) {
            ExchangeConfig.MEXC -> {
                val desiredMexc = nextSet.map { ExchangeConfig.toMexcPair(it) }.toHashSet()
                val toRemove = subscribedKeys.filter { !desiredMexc.contains(it) }
                for (mSym in toRemove) {
                    sendMexcJson(ws, "unsub.ticker", mSym)
                    subscribedKeys.remove(mSym)
                }
                val toAdd = desiredMexc.filter { !subscribedKeys.contains(it) }
                for (mSym in toAdd) {
                    sendMexcJson(ws, "sub.ticker", mSym)
                    subscribedKeys.add(mSym)
                }
                AppRuntime.wsSubscribedCount = subscribedKeys.size
            }
            ExchangeConfig.BYBIT -> {
                val desiredTopics = nextSet.take(80).map { "tickers.${ExchangeConfig.toLinearContractSymbol(it)}" }.toHashSet()
                val toRemove = subscribedKeys.filter { !desiredTopics.contains(it) }
                if (toRemove.isNotEmpty()) {
                    sendBybitTopicBatches(ws, "unsubscribe", toRemove)
                    toRemove.forEach { subscribedKeys.remove(it) }
                }
                val toAdd = desiredTopics.filter { !subscribedKeys.contains(it) }
                if (toAdd.isNotEmpty()) {
                    sendBybitTopicBatches(ws, "subscribe", toAdd)
                    subscribedKeys.addAll(toAdd)
                }
                AppRuntime.wsSubscribedCount = subscribedKeys.size
            }
            else -> {
                AppRuntime.wsSubscribedCount = desiredSymbols.size
            }
        }
    }

    private fun startHeartbeatWatchdog() {
        heartbeatTask?.cancel(false)
        heartbeatTask = scheduler.scheduleAtFixedRate({
            if (!shouldRun.get()) return@scheduleAtFixedRate
            val ws = activeSocket
            val now = System.currentTimeMillis()
            if (connected.get() && ws != null) {
                try {
                    when (connectedExchange) {
                        ExchangeConfig.MEXC -> ws.send("""{"method":"ping"}""")
                        ExchangeConfig.BYBIT -> ws.send("""{"op":"ping"}""")
                        else -> Unit
                    }
                } catch (_: Exception) {
                }
                if (lastMessageAtMs > 0L && (now - lastMessageAtMs) > 45_000L) {
                    markDisconnectedAndReconnect("Watchdog timeout")
                } else if (connectedExchange != primaryExchange && backupSinceMs > 0L && now - backupSinceMs > BACKUP_RETRY_MS) {
                    // v28.12: go back to the user's own exchange. The backup stream used to stay for as long as it
                    // lived, with prices of another exchange and without the coins that are listed only on MEXC.
                    consecutivePrimaryFailures.set(0)
                    reconnectAttempt.set(0)
                    markDisconnectedAndReconnect("Back to primary exchange")
                }
            }
        }, 18, 18, TimeUnit.SECONDS)
    }

    private fun pickTargetExchange(): String {
        val fails = consecutivePrimaryFailures.get()
        if (fails >= 2 && (fails % 4 != 0)) {
            return when (primaryExchange) {
                ExchangeConfig.BINANCE -> ExchangeConfig.BYBIT
                else -> ExchangeConfig.BINANCE
            }
        }
        return primaryExchange
    }

    private fun connectNow() {
        if (!shouldRun.get()) return
        try { activeSocket?.cancel() } catch (_: Exception) {}
        activeSocket = null
        subscribedKeys.clear()

        val targetEx = pickTargetExchange()
        connectedExchange = targetEx

        val endpoint = when (targetEx) {
            ExchangeConfig.BYBIT -> "wss://stream.bybit.com/v5/public/linear"
            ExchangeConfig.BINANCE -> "wss://fstream.binance.com/ws/!miniTicker@arr"
            else -> "wss://contract.mexc.com/edge"
        }
        onStateChanged("CONNECTING", false, 0L)

        val req = Request.Builder()
            .url(endpoint)
            .header("User-Agent", "MexcAiTrader/${BuildConfig.VERSION_NAME}")
            .build()

        activeSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== activeSocket || !shouldRun.get()) {
                    webSocket.close(1000, "Stale")
                    return
                }
                val now = System.currentTimeMillis()
                val gapMs = if (disconnectedSinceMs > 0L) (now - disconnectedSinceMs) else 0L
                disconnectedSinceMs = 0L
                lastMessageAtMs = now
                connected.set(true)
                reconnectAttempt.set(0)
                if (targetEx == primaryExchange) {
                    consecutivePrimaryFailures.set(0)
                    backupSinceMs = 0L
                } else {
                    backupSinceMs = now
                }

                when (targetEx) {
                    ExchangeConfig.MEXC -> {
                        webSocket.send("""{"method":"sub.tickers","param":{}}""")
                        synchronized(subLock) {
                            val toSub = desiredSymbols.map { ExchangeConfig.toMexcPair(it) }
                            for (mSym in toSub) {
                                sendMexcJson(webSocket, "sub.ticker", mSym)
                                subscribedKeys.add(mSym)
                            }
                            AppRuntime.wsSubscribedCount = subscribedKeys.size
                        }
                    }
                    ExchangeConfig.BYBIT -> {
                        synchronized(subLock) {
                            val topics = desiredSymbols.take(80).map { "tickers.${ExchangeConfig.toLinearContractSymbol(it)}" }
                            sendBybitTopicBatches(webSocket, "subscribe", topics)
                            subscribedKeys.addAll(topics)
                            AppRuntime.wsSubscribedCount = subscribedKeys.size
                        }
                    }
                    else -> {
                        AppRuntime.wsSubscribedCount = desiredSymbols.size
                    }
                }
                onStateChanged(ExchangeConfig.wsStateTag(targetEx), true, gapMs)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== activeSocket || !shouldRun.get() || AppRuntime.activeExchange() != primaryExchange) return
                lastMessageAtMs = System.currentTimeMillis()
                AppRuntime.wsLastMsgMs = lastMessageAtMs
                try {
                    when (targetEx) {
                        ExchangeConfig.BYBIT -> parseBybitMessage(text)
                        ExchangeConfig.BINANCE -> parseBinanceMiniTickerArr(text)
                        else -> parseMexcMessage(text)
                    }
                } catch (_: Exception) {
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (webSocket === activeSocket) markDisconnectedAndReconnect("Closing $code")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket === activeSocket) markDisconnectedAndReconnect("Closed $code")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket === activeSocket) {
                    // If the backup fails too, the phone itself is offline: start again with the primary exchange.
                    // Without this, 10 seconds without internet were enough to end up on the backup exchange.
                    if (targetEx == primaryExchange) consecutivePrimaryFailures.incrementAndGet()
                    else consecutivePrimaryFailures.set(0)
                    markDisconnectedAndReconnect("Failure: ${t.message}")
                }
            }
        })
    }

    private fun markDisconnectedAndReconnect(@Suppress("UNUSED_PARAMETER") reason: String) {
        if (!shouldRun.get()) return
        val wasConn = connected.getAndSet(false)
        if (wasConn || disconnectedSinceMs == 0L) {
            disconnectedSinceMs = System.currentTimeMillis()
        }
        subscribedKeys.clear()
        AppRuntime.wsSubscribedCount = 0
        try { activeSocket?.cancel() } catch (_: Exception) {}
        activeSocket = null

        onStateChanged("REST_FALLBACK", false, 0L)

        val attempt = reconnectAttempt.incrementAndGet()
        val delaySec = when {
            attempt <= 1 -> 2L
            attempt == 2 -> 4L
            attempt == 3 -> 8L
            attempt == 4 -> 15L
            else -> 30L
        }
        reconnectTask?.cancel(false)
        reconnectTask = scheduler.schedule({
            if (shouldRun.get()) connectNow()
        }, delaySec, TimeUnit.SECONDS)
    }

    private fun parseMexcMessage(text: String) {
        if (!text.startsWith("{")) return
        val root = JSONObject(text)
        val channel = root.optString("channel", "")
        if (channel == "pong" || channel.startsWith("rs.")) return

        when (channel) {
            "push.ticker" -> {
                val obj = root.optJSONObject("data") ?: return
                val snap = parseMexcTickerObj(obj) ?: return
                onTickersReceived(listOf(snap))
            }
            "push.tickers" -> {
                val arr = root.optJSONArray("data") ?: return
                val batch = ArrayList<TickerSnapshot>(arr.length())
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val snap = parseMexcTickerObj(item)
                    if (snap != null) batch.add(snap)
                }
                if (batch.isNotEmpty()) onTickersReceived(batch)
            }
        }
    }

    private fun parseMexcTickerObj(item: JSONObject): TickerSnapshot? {
        val mSym = item.optString("symbol", "")
        if (!mSym.endsWith("_USDT")) return null
        val normSym = mSym.replace("_", "")
        val lastPrice = item.optDouble("lastPrice", 0.0)
        if (!lastPrice.isFinite() || lastPrice <= 0.0) return null

        val prev = AppRuntime.getTicker(normSym)
        val funding = if (item.has("fundingRate")) item.optDouble("fundingRate", prev?.fundingRate ?: 0.0) else (prev?.fundingRate ?: 0.0)
        val holdVol = if (item.has("holdVol")) item.optDouble("holdVol", prev?.openInterest ?: 0.0) else (prev?.openInterest ?: 0.0)
        val vol24 = when {
            item.has("amount24") -> item.optDouble("amount24", prev?.volume24h ?: 0.0)
            else -> prev?.volume24h ?: 0.0 // "volume24" is in contracts and must not replace the USDT turnover
        }
        val chgPct = if (item.has("riseFallRate")) item.optDouble("riseFallRate", 0.0) * 100.0 else (prev?.change24hPct ?: 0.0)
        val nextFt = prev?.nextFundingTime ?: estimateNextFundingUtc()

        return TickerSnapshot(
            symbol = normSym,
            mexcSymbol = mSym,
            lastPrice = lastPrice,
            fundingRate = funding,
            nextFundingTime = nextFt,
            openInterest = holdVol,
            volume24h = vol24,
            change24hPct = chgPct
        )
    }

    private fun parseBybitMessage(text: String) {
        if (!text.startsWith("{")) return
        val root = JSONObject(text)
        val op = root.optString("op", "")
        if (op == "pong" || op == "subscribe" || op == "unsubscribe") return
        val topic = root.optString("topic", "")
        if (!topic.startsWith("tickers.")) return
        val d = root.optJSONObject("data") ?: return
        val sym = d.optString("symbol", topic.removePrefix("tickers.")).uppercase(Locale.US)
        if (!sym.endsWith("USDT")) return

        val prev = AppRuntime.getTicker(sym)
        val lastPrice = if (d.has("lastPrice")) {
            d.optString("lastPrice", "0").toDoubleOrNull() ?: (prev?.lastPrice ?: 0.0)
        } else {
            prev?.lastPrice ?: 0.0
        }
        if (!lastPrice.isFinite() || lastPrice <= 0.0) return

        val funding = if (d.has("fundingRate")) {
            d.optString("fundingRate", "0").toDoubleOrNull() ?: (prev?.fundingRate ?: 0.0)
        } else {
            prev?.fundingRate ?: 0.0
        }
        val nextFt = if (d.has("nextFundingTime")) {
            d.optString("nextFundingTime", "0").toLongOrNull()?.takeIf { it > 0L }
                ?: (prev?.nextFundingTime ?: estimateNextFundingUtc())
        } else {
            prev?.nextFundingTime ?: estimateNextFundingUtc()
        }
        val oi = if (d.has("openInterest")) {
            d.optString("openInterest", "0").toDoubleOrNull() ?: (prev?.openInterest ?: 0.0)
        } else {
            prev?.openInterest ?: 0.0
        }
        val vol24 = if (d.has("turnover24h")) {
            d.optString("turnover24h", "0").toDoubleOrNull() ?: (prev?.volume24h ?: 0.0)
        } else {
            prev?.volume24h ?: 0.0
        }
        val chgPct = if (d.has("price24hPcnt")) {
            (d.optString("price24hPcnt", "0").toDoubleOrNull() ?: 0.0) * 100.0
        } else {
            prev?.change24hPct ?: 0.0
        }

        onTickersReceived(
            listOf(
                TickerSnapshot(
                    symbol = sym,
                    mexcSymbol = sym,
                    lastPrice = lastPrice,
                    fundingRate = funding,
                    nextFundingTime = nextFt,
                    openInterest = oi,
                    volume24h = vol24,
                    change24hPct = chgPct
                )
            )
        )
    }

    private fun parseBinanceMiniTickerArr(text: String) {
        if (!text.startsWith("[")) return
        val arr = JSONArray(text)
        val batch = ArrayList<TickerSnapshot>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val sym = item.optString("s", "").uppercase(Locale.US)
            if (!sym.endsWith("USDT")) continue
            val close = item.optString("c", "0").toDoubleOrNull() ?: 0.0
            val open = item.optString("o", "0").toDoubleOrNull() ?: 0.0
            val qVol = item.optString("q", "0").toDoubleOrNull() ?: 0.0
            if (close <= 0.0) continue
            val chg = if (open > 0.0) ((close - open) / open) * 100.0 else 0.0
            val prev = AppRuntime.getTicker(sym)
            batch.add(
                TickerSnapshot(
                    symbol = sym,
                    mexcSymbol = sym,
                    lastPrice = close,
                    fundingRate = prev?.fundingRate ?: 0.0,
                    nextFundingTime = prev?.nextFundingTime ?: estimateNextFundingUtc(),
                    openInterest = prev?.openInterest ?: 0.0,
                    volume24h = if (qVol > 0.0) qVol else (prev?.volume24h ?: 0.0),
                    change24hPct = chg
                )
            )
        }
        if (batch.isNotEmpty()) onTickersReceived(batch)
    }

    private fun sendMexcJson(ws: WebSocket, method: String, mexcSym: String) {
        try {
            val msg = JSONObject()
                .put("method", method)
                .put("param", JSONObject().put("symbol", mexcSym))
                .toString()
            ws.send(msg)
        } catch (_: Exception) {
        }
    }

    private fun sendBybitTopicBatches(ws: WebSocket, op: String, topics: List<String>) {
        val chunks = topics.chunked(10)
        for (chunk in chunks) {
            try {
                val args = JSONArray()
                for (t in chunk) args.put(t)
                val msg = JSONObject()
                    .put("op", op)
                    .put("args", args)
                    .toString()
                ws.send(msg)
            } catch (_: Exception) {
            }
        }
    }

    private fun estimateNextFundingUtc(): Long {
        val now = System.currentTimeMillis()
        val eightHours = 8L * 3600L * 1000L
        return ((now / eightHours) + 1L) * eightHours
    }

    private companion object {
        /** How long the backup exchange may serve prices before the primary one is tried again. */
        const val BACKUP_RETRY_MS = 10L * 60L * 1000L
    }
}
