package com.mexcai.trader

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class PcBridgeServer(private val context: Context) {

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var httpPool: ExecutorService? = null
    private var currentPort = 8765

    private val pcHtmlCache: String by lazy {
        try {
            context.assets.open("pc_dashboard.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            "<html><body style='background:#070b14;color:#fff;font-family:sans-serif;padding:20px'><h2>MEXC AI Trader PC Bridge</h2><p>API available at /api/state</p></body></html>"
        }
    }

    fun start(port: Int): String {
        if (running.get() && currentPort == port) {
            return buildUrl(port)
        }
        stop()
        currentPort = port
        return try {
            val ss = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port), 32)
            }
            val pool = Executors.newFixedThreadPool(12)
            serverSocket = ss
            httpPool = pool
            running.set(true)
            acceptThread = Thread {
                while (running.get()) {
                    try {
                        val client = ss.accept()
                        if (isLocalLanAddress(client.inetAddress)) {
                            pool.execute { handleClient(client) }
                        } else {
                            try { client.close() } catch (_: Exception) {}
                        }
                    } catch (_: Exception) {
                        if (!running.get()) break
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val url = buildUrl(port)
            AppRuntime.pcServerUrl = url
            url
        } catch (e: Exception) {
            AppRuntime.pcServerUrl = "Помилка порту $port: ${e.message}"
            AppRuntime.pcServerUrl
        }
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        try {
            httpPool?.shutdownNow()
        } catch (_: Exception) {
        }
        httpPool = null
        AppRuntime.pcServerUrl = ""
    }

    /**
     * Handles IPv4, IPv6, and Android dual-stack IPv4-mapped IPv6 (e.g. ::ffff:192.168.1.x)
     * so LAN browsers on the same Wi-Fi are never dropped with ERR_CONNECTION_CLOSED.
     */
    private fun isLocalLanAddress(addr: InetAddress?): Boolean {
        if (addr == null) return false
        if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress) return true
        val raw = (addr.hostAddress ?: "").lowercase(Locale.US).substringBefore("%")
        val clean = raw.removePrefix("::ffff:")
        return clean == "127.0.0.1" ||
            clean == "::1" ||
            clean.startsWith("192.168.") ||
            clean.startsWith("10.") ||
            clean.startsWith("172.") ||
            clean.startsWith("169.254.") ||
            clean.startsWith("fe80:") ||
            clean.startsWith("fc") ||
            clean.startsWith("fd")
    }

    private fun readHttpRequest(input: InputStream): Triple<String, String, String>? {
        val headerBuf = ByteArrayOutputStream()
        var b: Int
        var state = 0
        while (headerBuf.size() < 32768) {
            b = input.read()
            if (b == -1) break
            // Fast-reject TLS ClientHello (0x16) if browser attempted https:// on plain HTTP port
            if (headerBuf.size() == 0 && b == 0x16) return null
            headerBuf.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                else -> 0
            }
            if (state == 4) break
        }
        if (headerBuf.size() == 0) return null
        val headerText = headerBuf.toString("UTF-8")
        val lines = headerText.split("\r\n")
        val reqLine = lines.firstOrNull()?.trim() ?: return null
        val parts = reqLine.split(" ")
        if (parts.size < 2) return null
        val method = parts[0].uppercase(Locale.US)
        val rawTarget = parts[1]

        var contentLength = 0
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
            }
        }

        var bodyStr = ""
        if (contentLength > 0) {
            val capped = contentLength.coerceIn(0, 65536)
            val bodyBytes = ByteArray(capped)
            var totalRead = 0
            while (totalRead < capped) {
                val r = input.read(bodyBytes, totalRead, capped - totalRead)
                if (r <= 0) break
                totalRead += r
            }
            bodyStr = String(bodyBytes, 0, totalRead, Charsets.UTF_8)
        }
        return Triple(method, rawTarget, bodyStr)
    }

    private fun parseQueryParams(rawTarget: String): Map<String, String> {
        val qIdx = rawTarget.indexOf('?')
        if (qIdx < 0 || qIdx + 1 >= rawTarget.length) return emptyMap()
        val qs = rawTarget.substring(qIdx + 1)
        val map = HashMap<String, String>()
        for (pair in qs.split("&")) {
            if (pair.isBlank()) continue
            val eq = pair.indexOf('=')
            val k = if (eq >= 0) pair.substring(0, eq) else pair
            val v = if (eq >= 0 && eq + 1 < pair.length) pair.substring(eq + 1) else ""
            try {
                map[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
            } catch (_: Exception) {
                map[k] = v
            }
        }
        return map
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 4000
            socket.tcpNoDelay = true
            val input = socket.getInputStream()
            val out = socket.getOutputStream()

            val parsed = readHttpRequest(input) ?: return
            val (method, rawTarget, bodyStr) = parsed
            val path = rawTarget.substringBefore("?")
            val queryParams = parseQueryParams(rawTarget)

            if (method == "OPTIONS" || path == "/favicon.ico") {
                sendResponse(out, 204, "text/plain", "")
                return
            }

            if (path == "/api/action") {
                val resp = if (method == "POST" && bodyStr.isNotBlank()) {
                    handlePcAction(bodyStr, queryParams)
                } else {
                    handlePcAction("", queryParams)
                }
                sendResponse(out, 200, "application/json; charset=utf-8", resp)
                return
            }

            when (path) {
                "/api/state" -> {
                    val stateJson = try {
                        AppRuntime.buildFullStateJson().toString()
                    } catch (e: Exception) {
                        JSONObject().put("ok", false).put("error", e.message ?: "state_error").toString()
                    }
                    sendResponse(out, 200, "application/json; charset=utf-8", stateJson)
                }
                else -> {
                    sendResponse(out, 200, "text/html; charset=utf-8", pcHtmlCache)
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                socket.shutdownOutput()
            } catch (_: Exception) {
            }
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun handlePcAction(bodyStr: String, queryParams: Map<String, String>): String {
        return try {
            val req = if (bodyStr.trim().startsWith("{")) JSONObject(bodyStr) else JSONObject()
            val action = req.optString("action", queryParams["action"] ?: "").trim().lowercase(Locale.US)
            val signalId = req.optString("signalId", queryParams["signalId"] ?: "").trim()
            val price = if (req.has("price")) {
                req.optDouble("price", 0.0)
            } else {
                queryParams["price"]?.toDoubleOrNull() ?: 0.0
            }

            when (action) {
                "enter" -> {
                    val sig = AppRuntime.journal.findById(signalId)
                    if (sig != null) {
                        val upd = AppRuntime.confirmUserEntry(sig, price)
                        JSONObject()
                            .put("ok", true)
                            .put("action", "enter")
                            .put("message", "Вхід підтверджено: ${upd.symbol} (${upd.strategy} | ${upd.session})")
                            .put("signal", upd.toJson())
                            .toString()
                    } else {
                        JSONObject().put("ok", false).put("error", "Сигнал не знайдено ($signalId)").toString()
                    }
                }
                "partial_tp" -> {
                    val step = req.optInt("step", queryParams["step"]?.toIntOrNull() ?: 1)
                    val upd = AppRuntime.confirmPartialTp(signalId, step, price)
                    if (upd != null) {
                        JSONObject()
                            .put("ok", true)
                            .put("action", "partial_tp")
                            .put("message", if (step >= 2) "💎 TP2 зафіксовано (${upd.symbol})" else "💰 TP1 зафіксовано (${upd.symbol}) • SL→БУ")
                            .put("signal", upd.toJson())
                            .toString()
                    } else {
                        JSONObject().put("ok", false).put("error", "Сигнал не знайдено").toString()
                    }
                }
                "apply_weekly_profit" -> {
                    val amt = if (req.has("amount")) req.optDouble("amount", 0.0) else (queryParams["amount"]?.toDoubleOrNull() ?: 0.0)
                    val mode = req.optString("mode", queryParams["mode"] ?: "ADD_CURRENT")
                    val (updSet, msg) = AppRuntime.applyEditableWeeklyProfit(amt, mode)
                    JSONObject()
                        .put("ok", true)
                        .put("action", "apply_weekly_profit")
                        .put("depositUsdt", updSet.depositUsdt)
                        .put("message", msg)
                        .toString()
                }
                "exit" -> {
                    val upd = AppRuntime.confirmUserExit(signalId, price)
                    if (upd != null) {
                        JSONObject()
                            .put("ok", true)
                            .put("action", "exit")
                            .put("message", "Вихід: ${upd.symbol} ${upd.status} (${String.format(Locale.US, "%.2f", upd.pnlPct)}%)")
                            .put("signal", upd.toJson())
                            .toString()
                    } else {
                        JSONObject().put("ok", false).put("error", "Сигнал вже закрито або не знайдено").toString()
                    }
                }
                "set_deposit" -> {
                    val dep = if (req.has("deposit")) req.optDouble("deposit", 0.0) else (queryParams["deposit"]?.toDoubleOrNull() ?: 0.0)
                    if (dep >= 10.0) {
                        val updSet = AppRuntime.updateDeposit(dep)
                        JSONObject()
                            .put("ok", true)
                            .put("action", "set_deposit")
                            .put("depositUsdt", updSet.depositUsdt)
                            .put("message", "Депозит оновлено: $${String.format(Locale.US, "%.2f", updSet.depositUsdt)} • Розміри позицій перераховано")
                            .toString()
                    } else {
                        JSONObject().put("ok", false).put("error", "Мінімальний депозит — $10").toString()
                    }
                }
                "set_exchange" -> {
                    val rawEx = req.optString("exchange", queryParams["exchange"] ?: "").trim()
                    val updSet = AppRuntime.updateExchange(rawEx)
                    if (AppRuntime.scannerRunning.get()) {
                        try {
                            context.startService(android.content.Intent(context, MonitorService::class.java).apply {
                                this.action = MonitorService.ACTION_SWITCH_EXCHANGE
                            })
                        } catch (_: Exception) {}
                    }
                    JSONObject()
                        .put("ok", true)
                        .put("action", "set_exchange")
                        .put("exchange", updSet.exchange)
                        .put("exchangeLabel", ExchangeConfig.displayName(updSet.exchange))
                        .put("message", "Біржу перемкнуто на ${ExchangeConfig.displayName(updSet.exchange)}")
                        .toString()
                }
                else -> JSONObject().put("ok", false).put("error", "Невідома дія: $action").toString()
            }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "error").toString()
        }
    }

    private fun sendResponse(out: OutputStream, status: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val statusText = when (status) {
            200 -> "OK"
            204 -> "No Content"
            else -> "Error"
        }
        val headers = buildString {
            append("HTTP/1.1 $status $statusText\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Private-Network: true\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        if (bytes.isNotEmpty()) out.write(bytes)
        out.flush()
    }

    private fun buildUrl(port: Int): String {
        val ip = getLocalIpAddress() ?: "127.0.0.1"
        return "http://$ip:$port"
    }

    private fun getLocalIpAddress(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        if (host.startsWith("192.168.") || host.startsWith("10.") || host.startsWith("172.")) {
                            return host
                        }
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }
}
