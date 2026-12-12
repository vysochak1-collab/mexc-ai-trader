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
 * Production Real-Time MEXC Futures WebSocket Client (wss://contract.mexc.com/edge)
 * with automatic Binance Futures WebSocket backup (wss://fstream.binance.com/ws/!miniTicker@arr).
 *
 * Features:
 *  - Subscribes to all-market MEXC tickers (sub.tickers) + high-frequency single-symbol streams (sub.ticker)
 *    for open signals, BTCUSDT benchmark, and active Chart symbol.
 *  - Streams live lastPrice, fundingRate, holdVol (live Open Interest for OI Delta 1H), riseFallRate, volume24h.
 *  - Official MEXC JSON heartbeat {"method":"ping"} every 18s + 45s silent-drop watchdog.
 *  - Exponential backoff reconnect (2s -> 4s -> 8s -> 15s -> 30s) with automatic failover to Binance WS
 *    after 2 consecutive MEXC failures, and periodic recovery back to MEXC primary.
 */
class MexcWebSocketClient(
    private val onTickersReceived: (List<TickerSnapshot>) -> Unit,
    private val onStateChanged: (state: String, connected: Boolean, gapMs: Long) -> Unit
) {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // Required for persistent WebSockets
        .writeTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "MexcWsHeartbeat").apply { isDaemon = true }
    }

    private val shouldRun = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val consecutiveMexcFailures = AtomicInteger(0)
    private val reconnectAttempt = AtomicInteger(0)

    private val subLock = Any()
    private val subscribedMexcSymbols = ConcurrentHashMap.newKeySet<String>()
    private val desiredSymbols = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var activeSocket: WebSocket? = null
    @Volatile private var usingBinanceBackup: Boolean = false
    @Volatile private var lastMessageAtMs: Long = 0L
    @Volatile private var disconnectedSinceMs: Long = 0L

    private var heartbeatTask: ScheduledFuture<*>? = null
    private var reconnectTask: ScheduledFuture<*>? = null

    fun start(initialSymbols: Set<String> = emptySet()) {
        desiredSymbols.clear()
        desiredSymbols.add("BTCUSDT")
        initialSymbols.forEach { s ->
            val norm = s.uppercase(Locale.US).replace("_", "")
            if (norm.endsWith("USDT")) desiredSymbols.add(norm)
        }

        if (!shouldRun.compareAndSet(false, true)) {
            syncSubscriptions(desiredSymbols)
            return
        }
        consecutiveMexcFailures.set(0)
        reconnectAttempt.set(0)
        usingBinanceBackup = false
        startHeartbeatWatchdog()
        connectNow()
    }

    fun stop() {
        shouldRun.set(false)
        connected.set(false)
        heartbeatTask?.cancel(false)
        heartbeatTask = null
        reconnectTask?.cancel(false)
        reconnectTask = null
        subscribedMexcSymbols.clear()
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

    /**
     * Dynamically updates high-frequency sub.ticker subscriptions (open trades + chart symbol + BTCUSDT).
     */
    fun syncSubscriptions(symbols: Set<String>) = synchronized(subLock) {
        val nextSet = HashSet<String>()
        nextSet.add("BTCUSDT")
        for (s in symbols) {
            val norm = s.uppercase(Locale.US).replace("_", "")
            if (norm.endsWith("USDT")) nextSet.add(norm)
        }
        desiredSymbols.clear()
        desiredSymbols.addAll(nextSet)

        val ws = activeSocket ?: return
        if (!connected.get() || usingBinanceBackup) return

        val desiredMexc = nextSet.map { toMexcSym(it) }.toHashSet()
        val toRemove = subscribedMexcSymbols.filter { !desiredMexc.contains(it) }
        for (mSym in toRemove) {
            sendMexcJson(ws, "unsub.ticker", mSym)
            subscribedMexcSymbols.remove(mSym)
        }
        val toAdd = desiredMexc.filter { !subscribedMexcSymbols.contains(it) }
        for (mSym in toAdd) {
            sendMexcJson(ws, "sub.ticker", mSym)
            subscribedMexcSymbols.add(mSym)
        }
        AppRuntime.wsSubscribedCount = subscribedMexcSymbols.size
    }

    private fun startHeartbeatWatchdog() {
        heartbeatTask?.cancel(false)
        heartbeatTask = scheduler.scheduleAtFixedRate({
            if (!shouldRun.get()) return@scheduleAtFixedRate
            val ws = activeSocket
            val now = System.currentTimeMillis()
            if (connected.get() && ws != null) {
                if (!usingBinanceBackup) {
                    // MEXC Futures requires periodic JSON ping to keep connection alive
                    try {
                        ws.send("""{"method":"ping"}""")
                    } catch (_: Exception) {
                    }
                }
                // Silent drop watchdog: if no messages/pongs for 45s -> force clean reconnect
                if (lastMessageAtMs > 0L && (now - lastMessageAtMs) > 45_000L) {
                    markDisconnectedAndReconnect("Watchdog timeout")
                }
            }
        }, 18, 18, TimeUnit.SECONDS)
    }

    private fun connectNow() {
        if (!shouldRun.get()) return
        try {
            activeSocket?.cancel()
        } catch (_: Exception) {
        }
        activeSocket = null
        subscribedMexcSymbols.clear()

        // Failover to Binance Futures WS if MEXC WS failed twice consecutively; periodically retry MEXC
        val useBinance = consecutiveMexcFailures.get() >= 2 && (consecutiveMexcFailures.get() % 4 != 0)
        usingBinanceBackup = useBinance

        val endpoint = if (useBinance) {
            "wss://fstream.binance.com/ws/!miniTicker@arr"
        } else {
            "wss://contract.mexc.com/edge"
        }
        onStateChanged("CONNECTING", false, 0L)

        val req = Request.Builder()
            .url(endpoint)
            .header("User-Agent", "MexcAiTrader/25.7")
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

                if (!useBinance) {
                    consecutiveMexcFailures.set(0)
                    // 1) All-market futures ticker stream (low bandwidth, instant market-wide updates)
                    webSocket.send("""{"method":"sub.tickers","param":{}}""")
                    // 2) High-frequency single-symbol streams for open trades, BTC, and active Chart
                    synchronized(subLock) {
                        val toSub = desiredSymbols.map { toMexcSym(it) }
                        for (mSym in toSub) {
                            sendMexcJson(webSocket, "sub.ticker", mSym)
                            subscribedMexcSymbols.add(mSym)
                        }
                        AppRuntime.wsSubscribedCount = subscribedMexcSymbols.size
                    }
                    onStateChanged("WS_MEXC", true, gapMs)
                } else {
                    AppRuntime.wsSubscribedCount = desiredSymbols.size
                    onStateChanged("WS_BINANCE", true, gapMs)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== activeSocket || !shouldRun.get()) return
                lastMessageAtMs = System.currentTimeMillis()
                AppRuntime.wsLastMsgMs = lastMessageAtMs
                try {
                    if (useBinance) {
                        parseBinanceMiniTickerArr(text)
                    } else {
                        parseMexcMessage(text)
                    }
                } catch (_: Exception) {
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (webSocket === activeSocket) {
                    markDisconnectedAndReconnect("Closing $code")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket === activeSocket) {
                    markDisconnectedAndReconnect("Closed $code")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket === activeSocket) {
                    if (!useBinance) consecutiveMexcFailures.incrementAndGet()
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
        subscribedMexcSymbols.clear()
        AppRuntime.wsSubscribedCount = 0
        try {
            activeSocket?.cancel()
        } catch (_: Exception) {
        }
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
                if (batch.isNotEmpty()) {
                    onTickersReceived(batch)
                }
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
            item.has("volume24") -> item.optDouble("volume24", prev?.volume24h ?: 0.0)
            else -> prev?.volume24h ?: 0.0
        }
        val chgPct = if (item.has("riseFallRate")) {
            item.optDouble("riseFallRate", 0.0) * 100.0
        } else {
            prev?.change24hPct ?: 0.0
        }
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

    private fun parseBinanceMiniTickerArr(text: String) {
        if (!text.startsWith("[")) return
        val arr = JSONArray(text)
        val batch = ArrayList<TickerSnapshot>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val sym = item.optString("s", "")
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
                    mexcSymbol = toMexcSym(sym),
                    lastPrice = close,
                    fundingRate = prev?.fundingRate ?: 0.0,
                    nextFundingTime = prev?.nextFundingTime ?: estimateNextFundingUtc(),
                    openInterest = prev?.openInterest ?: 0.0,
                    volume24h = if (qVol > 0.0) qVol else (prev?.volume24h ?: 0.0),
                    change24hPct = chg
                )
            )
        }
        if (batch.isNotEmpty()) {
            onTickersReceived(batch)
        }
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

    private fun toMexcSym(normSym: String): String {
        val clean = normSym.uppercase(Locale.US).replace("_", "")
        return if (clean.endsWith("USDT")) clean.removeSuffix("USDT") + "_USDT" else clean
    }

    private fun estimateNextFundingUtc(): Long {
        val now = System.currentTimeMillis()
        val eightHours = 8L * 3600L * 1000L
        return ((now / eightHours) + 1L) * eightHours
    }
}
