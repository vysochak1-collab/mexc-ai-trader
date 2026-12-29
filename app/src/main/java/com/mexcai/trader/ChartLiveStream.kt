package com.mexcai.trader

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Dedicated Ultra-Fast Real-Time WebSocket for the live Chart tab (~180ms tick latency).
 * Automatically streams from the user's selected exchange:
 *  - MEXC:    wss://contract.mexc.com/edge (sub.deal + sub.ticker)
 *  - Bybit:   wss://stream.bybit.com/v5/public/linear (publicTrade.<SYM> + tickers.<SYM>)
 *  - Binance: wss://fstream.binance.com/ws/<sym>@aggTrade
 */
class ChartLiveStream(
    private val onLiveTick: (symbol: String, price: Double, change24hPct: Double?, fundingBps: Double?, tsMs: Long, source: String) -> Unit
) {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ChartWsStream").apply { isDaemon = true }
    }

    private val lock = Any()
    private val active = AtomicBoolean(false)
    private val primaryFails = AtomicInteger(0)

    @Volatile private var currentSymbol: String = ""
    @Volatile private var currentExchange: String = ExchangeConfig.MEXC
    @Volatile private var connectedExchange: String = ExchangeConfig.MEXC
    @Volatile private var onlyThere: Boolean = false
    @Volatile private var socket: WebSocket? = null
    @Volatile private var lastMsgMs: Long = 0L
    @Volatile private var lastEmitMs: Long = 0L

    private var pingTask: ScheduledFuture<*>? = null
    private var reconnectTask: ScheduledFuture<*>? = null

    /** [onlyThere]: a stock contract exists on this exchange alone (v28.20), so no backup exchange is tried and the choice of the exchange for crypto does not matter. */
    fun subscribe(symbol: String, exchange: String = AppRuntime.activeExchange(), onlyThere: Boolean = false) {
        val norm = symbol.trim().uppercase(Locale.US).replace("_", "")
        val normEx = ExchangeConfig.normalize(exchange)
        if (!norm.endsWith("USDT")) return
        synchronized(lock) {
            if (active.get() && norm == currentSymbol && normEx == currentExchange &&
                socket != null && (System.currentTimeMillis() - lastMsgMs) < 30_000L
            ) {
                return
            }
            currentSymbol = norm
            currentExchange = normEx
            this.onlyThere = onlyThere
            active.set(true)
            primaryFails.set(0)
            lastEmitMs = 0L
            startPingLoopLocked()
            connectLocked(norm, normEx)
        }
    }

    fun stop() {
        synchronized(lock) {
            active.set(false)
            pingTask?.cancel(false)
            pingTask = null
            reconnectTask?.cancel(false)
            reconnectTask = null
            try { socket?.close(1000, "Chart paused") } catch (_: Exception) {}
            socket = null
        }
    }

    fun shutdown() {
        stop()
        try { scheduler.shutdownNow() } catch (_: Exception) {}
        try { client.dispatcher.executorService.shutdown() } catch (_: Exception) {}
        try { client.connectionPool.evictAll() } catch (_: Exception) {}
    }

    fun isStreaming(symbol: String): Boolean {
        val norm = symbol.trim().uppercase(Locale.US).replace("_", "")
        return active.get() && currentSymbol == norm && socket != null && (System.currentTimeMillis() - lastMsgMs) < 12_000L
    }

    private fun startPingLoopLocked() {
        pingTask?.cancel(false)
        pingTask = scheduler.scheduleAtFixedRate({
            if (!active.get()) return@scheduleAtFixedRate
            val ws = socket
            val now = System.currentTimeMillis()
            if (ws != null) {
                try {
                    when (connectedExchange) {
                        ExchangeConfig.MEXC -> ws.send("""{"method":"ping"}""")
                        ExchangeConfig.BYBIT -> ws.send("""{"op":"ping"}""")
                        else -> Unit
                    }
                } catch (_: Exception) {
                }
                if (lastMsgMs > 0L && (now - lastMsgMs) > 25_000L) {
                    scheduleReconnect("Timeout")
                }
            }
        }, 14, 14, TimeUnit.SECONDS)
    }

    private fun connectLocked(normSym: String, primaryEx: String) {
        try { socket?.cancel() } catch (_: Exception) {}
        socket = null
        reconnectTask?.cancel(false)

        val fails = primaryFails.get()
        val targetEx = if (!onlyThere && fails >= 2 && (fails % 4 != 0)) {
            if (primaryEx == ExchangeConfig.BINANCE) ExchangeConfig.BYBIT else ExchangeConfig.BINANCE
        } else {
            primaryEx
        }
        connectedExchange = targetEx

        val mexcSym = ExchangeConfig.toMexcPair(normSym)
        val linearSym = ExchangeConfig.toLinearContractSymbol(normSym)
        val url = when (targetEx) {
            ExchangeConfig.BYBIT -> "wss://stream.bybit.com/v5/public/linear"
            ExchangeConfig.BINANCE -> "wss://fstream.binance.com/ws/${linearSym.lowercase(Locale.US)}@aggTrade"
            else -> "wss://contract.mexc.com/edge"
        }

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "MexcAiTrader/${BuildConfig.VERSION_NAME}")
            .build()

        val targetSym = normSym
        socket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== socket || !active.get() || currentSymbol != targetSym || currentExchange != primaryEx) {
                    webSocket.close(1000, "Stale")
                    return
                }
                lastMsgMs = System.currentTimeMillis()
                if (targetEx == primaryEx) primaryFails.set(0)

                when (targetEx) {
                    ExchangeConfig.MEXC -> {
                        val dealSub = JSONObject()
                            .put("method", "sub.deal")
                            .put("param", JSONObject().put("symbol", mexcSym))
                            .toString()
                        val tickSub = JSONObject()
                            .put("method", "sub.ticker")
                            .put("param", JSONObject().put("symbol", mexcSym))
                            .toString()
                        webSocket.send(dealSub)
                        webSocket.send(tickSub)
                    }
                    ExchangeConfig.BYBIT -> {
                        val args = JSONArray()
                            .put("publicTrade.$linearSym")
                            .put("tickers.$linearSym")
                        val sub = JSONObject()
                            .put("op", "subscribe")
                            .put("args", args)
                            .toString()
                        webSocket.send(sub)
                    }
                    else -> Unit
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== socket || !active.get() || currentSymbol != targetSym || !onlyThere && AppRuntime.activeExchange() != primaryEx) return
                val now = System.currentTimeMillis()
                lastMsgMs = now
                try {
                    when (targetEx) {
                        ExchangeConfig.BYBIT -> parseBybitChartMsg(targetSym, text, now)
                        ExchangeConfig.BINANCE -> parseBinanceAggTrade(targetSym, text, now)
                        else -> parseMexcChartMsg(targetSym, text, now)
                    }
                } catch (_: Exception) {
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (webSocket === socket) scheduleReconnect("Closing")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket === socket) scheduleReconnect("Closed")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket === socket) {
                    if (targetEx == primaryEx) primaryFails.incrementAndGet()
                    scheduleReconnect("Failure")
                }
            }
        })
    }

    private fun scheduleReconnect(@Suppress("UNUSED_PARAMETER") reason: String) {
        synchronized(lock) {
            if (!active.get()) return
            try { socket?.cancel() } catch (_: Exception) {}
            socket = null
            reconnectTask?.cancel(false)
            val sym = currentSymbol
            val ex = currentExchange
            reconnectTask = scheduler.schedule({
                synchronized(lock) {
                    if (active.get() && currentSymbol == sym && currentExchange == ex) {
                        connectLocked(sym, ex)
                    }
                }
            }, 2, TimeUnit.SECONDS)
        }
    }

    private fun parseMexcChartMsg(normSym: String, text: String, now: Long) {
        if (!text.startsWith("{")) return
        val root = JSONObject(text)
        val ch = root.optString("channel", "")
        if (ch == "pong" || ch.startsWith("rs.")) return

        if (ch == "push.deal") {
            var px = 0.0
            val dataAny = root.opt("data")
            if (dataAny is JSONObject) {
                px = dataAny.optDouble("p", 0.0)
            } else if (dataAny is JSONArray && dataAny.length() > 0) {
                px = dataAny.optJSONObject(dataAny.length() - 1)?.optDouble("p", 0.0) ?: 0.0
            }
            if (px.isFinite() && px > 0.0) emitThrottled(normSym, px, null, null, now, "MEXC_DEAL")
        } else if (ch == "push.ticker") {
            val d = root.optJSONObject("data") ?: return
            val px = d.optDouble("lastPrice", 0.0)
            if (px.isFinite() && px > 0.0) {
                val chg = if (d.has("riseFallRate")) d.optDouble("riseFallRate", 0.0) * 100.0 else null
                val fBps = if (d.has("fundingRate")) d.optDouble("fundingRate", 0.0) * 10_000.0 else null
                emitThrottled(normSym, px, chg, fBps, now, "MEXC_WS")
            }
        }
    }

    private fun parseBybitChartMsg(normSym: String, text: String, now: Long) {
        if (!text.startsWith("{")) return
        val root = JSONObject(text)
        val topic = root.optString("topic", "")
        if (topic.startsWith("publicTrade.")) {
            val arr = root.optJSONArray("data") ?: return
            if (arr.length() == 0) return
            val px = arr.optJSONObject(arr.length() - 1)?.optString("p", "0")?.toDoubleOrNull() ?: 0.0
            if (px.isFinite() && px > 0.0) emitThrottled(normSym, px, null, null, now, "BYBIT_TRADE")
        } else if (topic.startsWith("tickers.")) {
            val d = root.optJSONObject("data") ?: return
            val prev = AppRuntime.getTicker(normSym)
            val px = if (d.has("lastPrice")) (d.optString("lastPrice", "0").toDoubleOrNull() ?: 0.0) else (prev?.lastPrice ?: 0.0)
            if (px.isFinite() && px > 0.0) {
                val chg = if (d.has("price24hPcnt")) (d.optString("price24hPcnt", "0").toDoubleOrNull() ?: 0.0) * 100.0 else null
                val fBps = if (d.has("fundingRate")) (d.optString("fundingRate", "0").toDoubleOrNull() ?: 0.0) * 10_000.0 else null
                emitThrottled(normSym, px, chg, fBps, now, "BYBIT_WS")
            }
        }
    }

    private fun parseBinanceAggTrade(normSym: String, text: String, now: Long) {
        if (!text.startsWith("{")) return
        val root = JSONObject(text)
        val px = root.optString("p", "0").toDoubleOrNull() ?: 0.0
        if (px.isFinite() && px > 0.0) emitThrottled(normSym, px, null, null, now, "BIN_TRADE")
    }

    private fun emitThrottled(
        sym: String,
        price: Double,
        chg24: Double?,
        fBps: Double?,
        now: Long,
        src: String
    ) {
        if (now - lastEmitMs < 180L && chg24 == null) return
        lastEmitMs = now

        val prev = AppRuntime.getTicker(sym)
        if (prev != null) {
            AppRuntime.latestTickers[sym] = prev.copy(
                lastPrice = price,
                priceTsMs = now,
                change24hPct = chg24 ?: prev.change24hPct,
                fundingRate = if (fBps != null) fBps / 10_000.0 else prev.fundingRate
            )
        }
        onLiveTick(sym, price, chg24 ?: prev?.change24hPct, fBps ?: prev?.let { it.fundingRate * 10_000.0 }, now, src)
    }
}
