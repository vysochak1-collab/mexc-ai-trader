package com.mexcai.trader

import android.content.Context
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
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
    @Volatile private var localIpPrefix: String = "192.168."

    private val pcHtmlCache: String by lazy {
        try {
            context.assets.open("pc_dashboard.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            "<html><body style='background:#070b14;color:#fff;font-family:sans-serif;padding:20px'><h2>MEXC AI Trader PC Bridge</h2><p>API available at /api/state</p></body></html>"
        }
    }

    @Synchronized
    fun start(port: Int): String {
        val safePort = port.coerceIn(1024, 65000)
        if (running.get() && currentPort == safePort && serverSocket?.isClosed == false) {
            val url = buildUrl(safePort)
            AppRuntime.pcServerUrl = url
            return url
        }
        stop()
        currentPort = safePort
        return try {
            val localIp = getLocalIpAddress()
            if (localIp != null && localIp.count { it == '.' } == 3) {
                localIpPrefix = localIp.substringBeforeLast(".") + "."
            }
            // Bind explicitly to IPv4 0.0.0.0 so Android OEM kernels never drop IPv4 LAN clients
            val ss = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), safePort), 50)
            }
            val pool = Executors.newFixedThreadPool(16)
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
                name = "PcBridgeAccept"
                isDaemon = true
                start()
            }
            val url = buildUrl(safePort)
            AppRuntime.pcServerUrl = url
            url
        } catch (e: Exception) {
            AppRuntime.pcServerUrl = "Помилка порту $safePort: ${e.message}"
            AppRuntime.pcServerUrl
        }
    }

    @Synchronized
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

    private fun isLocalLanAddress(addr: InetAddress?): Boolean {
        if (addr == null) return false
        if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress) return true
        val raw = (addr.hostAddress ?: "").lowercase(Locale.US).substringBefore("%")
        val clean = raw.removePrefix("::ffff:")
        return clean == "127.0.0.1" ||
            clean == "::1" ||
            clean.startsWith(localIpPrefix) ||
            clean.startsWith("192.168.") ||
            clean.startsWith("10.") ||
            clean.startsWith("172.") ||
            clean.startsWith("100.") ||
            clean.startsWith("169.254.") ||
            clean.startsWith("fe80:") ||
            clean.startsWith("fc") ||
            clean.startsWith("fd")
    }

    private fun readHttpRequest(input: InputStream): Triple<String, String, String>? {
        val headerBuf = ByteArrayOutputStream(1024)
        var b: Int
        var state = 0
        while (headerBuf.size() < 32768) {
            b = input.read()
            if (b == -1) break
            // Reject raw TLS ClientHello (0x16) if browser attempted https:// on plain HTTP port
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
            socket.soTimeout = 5000
            socket.tcpNoDelay = true
            try { socket.setSoLinger(true, 2) } catch (_: Exception) {}

            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val out = BufferedOutputStream(socket.getOutputStream(), 16384)

            val parsed = readHttpRequest(input) ?: return
            val (method, rawTarget, bodyStr) = parsed
            val path = rawTarget.substringBefore("?")
            val queryParams = parseQueryParams(rawTarget)

            if (method == "OPTIONS" || path == "/favicon.ico") {
                sendResponse(out, 204, "text/plain", "")
            } else if (path == "/ping") {
                val pong = JSONObject()
                    .put("ok", true)
                    .put("version", BuildConfig.VERSION_NAME)
                    .put("exchange", AppRuntime.activeExchange())
                    .toString()
                sendResponse(out, 200, "application/json; charset=utf-8", pong)
            } else if (path == "/api/action") {
                val resp = if (method == "POST" && bodyStr.isNotBlank()) {
                    handlePcAction(bodyStr, queryParams)
                } else {
                    handlePcAction("", queryParams)
                }
                sendResponse(out, 200, "application/json; charset=utf-8", resp)
            } else if (path == "/api/state") {
                val stateJson = try {
                    AppRuntime.buildFullStateJson().toString()
                } catch (e: Exception) {
                    JSONObject().put("ok", false).put("error", e.message ?: "state_error").toString()
                }
                sendResponse(out, 200, "application/json; charset=utf-8", stateJson)
            } else {
                sendResponse(out, 200, "text/html; charset=utf-8", pcHtmlCache)
            }

            // Graceful TCP half-close + drain prevents Linux RST (Chrome ERR_CONNECTION_CLOSED)
            try {
                socket.shutdownOutput()
                socket.soTimeout = 150
                val drain = ByteArray(512)
                while (input.read(drain) > 0) {
                    // drain until client FIN or short timeout
                }
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
        } finally {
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
        if (bytes.isNotEmpty()) {
            var offset = 0
            while (offset < bytes.size) {
                val chunk = minOf(8192, bytes.size - offset)
                out.write(bytes, offset, chunk)
                offset += chunk
            }
        }
        out.flush()
    }

    private fun buildUrl(port: Int): String {
        val ip = getLocalIpAddress() ?: "127.0.0.1"
        return "http://$ip:$port"
    }

    private fun getLocalIpAddress(): String? {
        return try {
            var fallbackIp: String? = null
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val ifName = (nif.name ?: "").lowercase(Locale.US)
                val isWifi = ifName.startsWith("wlan") || ifName.startsWith("wifi") || ifName.startsWith("ap") || ifName.startsWith("eth")
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        if (host.startsWith("192.168.") || host.startsWith("10.") || host.startsWith("172.")) {
                            if (isWifi) return host
                            if (fallbackIp == null) fallbackIp = host
                        }
                    }
                }
            }
            fallbackIp
        } catch (_: Exception) {
            null
        }
    }
}
