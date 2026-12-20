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
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class PcBridgeServer(private val context: Context) {

    private data class ParsedHttpRequest(
        val method: String,
        val rawTarget: String,
        val headers: Map<String, String>,
        val body: String
    )

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var httpPool: ExecutorService? = null
    private var currentPort = 8765
    @Volatile private var boundHost: String = "127.0.0.1"
    @Volatile private var localIpPrefix: String = "192.168."

    private val pcHtmlCache: String by lazy {
        try {
            context.assets.open("pc_dashboard.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            "<html><body style='background:#070b14;color:#fff;font-family:sans-serif;padding:20px'><h2>MEXC AI Trader PC Bridge v28.8</h2><p>Requires X-Bridge-Token header.</p></body></html>"
        }
    }

    @Synchronized
    fun start(port: Int): String {
        val safePort = port.coerceIn(1024, 65000)
        if (running.get() && currentPort == safePort && serverSocket?.isClosed == false) {
            val url = "http://$boundHost:$safePort"
            AppRuntime.pcServerUrl = url
            return url
        }
        stop()
        currentPort = safePort
        return try {
            val localIp = getLocalIpAddress() ?: "127.0.0.1"
            boundHost = localIp
            if (localIp.count { it == '.' } == 3) {
                localIpPrefix = localIp.substringBeforeLast(".") + "."
            }
            // Security fix: bind explicitly to the active LAN IPv4 (or loopback) interface only.
            val bindAddr = InetAddress.getByName(localIp)
            val ss = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(bindAddr, safePort), 32)
            }
            val pool = Executors.newFixedThreadPool(8)
            serverSocket = ss
            httpPool = pool
            running.set(true)
            acceptThread = Thread {
                while (running.get()) {
                    try {
                        val client = ss.accept()
                        pool.execute { handleClient(client) }
                    } catch (_: Exception) {
                        if (!running.get()) break
                    }
                }
            }.apply {
                name = "PcBridgeAccept"
                isDaemon = true
                start()
            }
            val url = "http://$localIp:$safePort"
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
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        try { httpPool?.shutdownNow() } catch (_: Exception) {}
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
            clean.startsWith("172.")
    }

    private fun isAuthorized(headers: Map<String, String>): Boolean {
        val expected = AppRuntime.prefs.load().pcAuthToken.trim()
        if (expected.length < 16) return false
        val provided = (headers["x-bridge-token"] ?: "").trim()
        if (provided.isEmpty()) return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            provided.toByteArray(Charsets.UTF_8)
        )
    }

    private fun readHttpRequest(input: InputStream): ParsedHttpRequest? {
        val headerBuf = ByteArrayOutputStream(1024)
        var b: Int
        var state = 0
        while (headerBuf.size() < 16384) {
            b = input.read()
            if (b == -1) break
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

        val headers = HashMap<String, String>()
        var contentLength = 0
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colon = line.indexOf(':')
            if (colon > 0) {
                val k = line.substring(0, colon).trim().lowercase(Locale.US)
                val v = line.substring(colon + 1).trim()
                headers[k] = v
                if (k == "content-length") {
                    contentLength = v.toIntOrNull() ?: 0
                }
            }
        }

        var bodyStr = ""
        if (contentLength > 0) {
            val capped = contentLength.coerceIn(0, 32768)
            val bodyBytes = ByteArray(capped)
            var totalRead = 0
            while (totalRead < capped) {
                val r = input.read(bodyBytes, totalRead, capped - totalRead)
                if (r <= 0) break
                totalRead += r
            }
            bodyStr = String(bodyBytes, 0, totalRead, Charsets.UTF_8)
        }
        return ParsedHttpRequest(method, rawTarget, headers, bodyStr)
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 5000
            socket.tcpNoDelay = true
            try { socket.setSoLinger(false, 0) } catch (_: Exception) {}

            val out = BufferedOutputStream(socket.getOutputStream(), 16384)
            // Security fix: enforce LAN-only client address check on EVERY connection!
            if (!isLocalLanAddress(socket.inetAddress)) {
                sendResponse(out, 403, "application/json; charset=utf-8", """{"ok":false,"error":"Forbidden: LAN only"}""")
                return
            }

            val input = BufferedInputStream(socket.getInputStream(), 8192)
            val parsed = readHttpRequest(input) ?: return
            val path = parsed.rawTarget.substringBefore("?")

            if (path == "/favicon.ico") {
                sendResponse(out, 204, "text/plain", "")
            } else if (parsed.method == "OPTIONS") {
                sendResponse(out, 405, "text/plain", "Method Not Allowed")
            } else if (path == "/ping") {
                val pong = JSONObject()
                    .put("ok", true)
                    .put("version", BuildConfig.VERSION_NAME)
                    .put("authRequired", true)
                    .toString()
                sendResponse(out, 200, "application/json; charset=utf-8", pong)
            } else if (path == "/api/state") {
                if (!isAuthorized(parsed.headers)) {
                    sendResponse(out, 401, "application/json; charset=utf-8", """{"ok":false,"error":"Необхідний X-Bridge-Token із додатку на телефоні"}""")
                } else {
                    val stateJson = try {
                        // Security fix: NEVER include Telegram/GitHub/Bridge secrets in /api/state!
                        AppRuntime.buildFullStateJson(includeSecrets = false).toString()
                    } catch (e: Exception) {
                        JSONObject().put("ok", false).put("error", e.message ?: "state_error").toString()
                    }
                    sendResponse(out, 200, "application/json; charset=utf-8", stateJson)
                }
            } else if (path == "/api/action") {
                if (parsed.method != "POST") {
                    sendResponse(out, 405, "application/json; charset=utf-8", """{"ok":false,"error":"Тільки POST із X-Bridge-Token"}""")
                } else if (!isAuthorized(parsed.headers)) {
                    sendResponse(out, 401, "application/json; charset=utf-8", """{"ok":false,"error":"Невірний або відсутній X-Bridge-Token"}""")
                } else {
                    val resp = handlePcAction(parsed.body)
                    sendResponse(out, 200, "application/json; charset=utf-8", resp)
                }
            } else if (path == "/" || path == "/index.html") {
                sendResponse(out, 200, "text/html; charset=utf-8", pcHtmlCache)
            } else {
                sendResponse(out, 404, "text/plain", "Not Found")
            }

            try { socket.shutdownOutput() } catch (_: Exception) {}
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun handlePcAction(bodyStr: String): String {
        return try {
            val req = if (bodyStr.trim().startsWith("{")) JSONObject(bodyStr) else JSONObject()
            val action = req.optString("action", "").trim().lowercase(Locale.US)
            val signalId = req.optString("signalId", "").trim()
            val price = req.optDouble("price", 0.0)

            when (action) {
                "enter" -> {
                    val sig = AppRuntime.journal.findById(signalId)
                    if (sig != null) {
                        val entryErr = AppRuntime.validateUserEntry(sig, price)
                        if (entryErr != null) {
                            JSONObject().put("ok", false).put("action", "enter").put("error", entryErr).toString()
                        } else {
                            val upd = AppRuntime.confirmUserEntry(sig, price)
                            JSONObject()
                                .put("ok", true)
                                .put("action", "enter")
                                .put("message", "Вхід підтверджено: ${upd.symbol} (${upd.canonicalEngine()})")
                                .put("signal", upd.toJson())
                                .toString()
                        }
                    } else {
                        JSONObject().put("ok", false).put("error", "Сигнал не знайдено ($signalId)").toString()
                    }
                }
                "pyramid" -> {
                    val step = req.optInt("step", 1)
                    val upd = AppRuntime.confirmUserPyramid(signalId, step, price)
                    if (upd != null) {
                        JSONObject()
                            .put("ok", true)
                            .put("action", "pyramid")
                            .put("message", if (step >= 2) "🚀 Піраміду 2 (+35%) підтверджено (${upd.symbol})" else "🔥 Піраміду 1 (+50%) підтверджено (${upd.symbol})")
                            .put("signal", upd.toJson())
                            .toString()
                    } else {
                        JSONObject().put("ok", false).put("error", "Сигнал не знайдено або піраміду вже підтверджено").toString()
                    }
                }
                "partial_tp" -> {
                    val step = req.optInt("step", 1)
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
                    val amt = req.optDouble("amount", 0.0)
                    val mode = req.optString("mode", "ADD_CURRENT")
                    val (updSet, msg) = AppRuntime.applyEditableMonthlyProfit(amt, mode)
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
                    val dep = req.optDouble("deposit", 0.0)
                    if (dep.isFinite() && dep >= 10.0) {
                        val updSet = AppRuntime.updateDeposit(dep)
                        JSONObject()
                            .put("ok", true)
                            .put("action", "set_deposit")
                            .put("depositUsdt", updSet.depositUsdt)
                            .put("message", "Депозит оновлено: $${String.format(Locale.US, "%.2f", updSet.depositUsdt)}")
                            .toString()
                    } else {
                        JSONObject().put("ok", false).put("error", "Мінімальний депозит — $10").toString()
                    }
                }
                "set_exchange" -> {
                    val rawEx = req.optString("exchange", "").trim()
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
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            else -> "Error"
        }
        // Security fix: strictly same-origin responses (no wildcard CORS).
        val headers = buildString {
            append("HTTP/1.1 $status $statusText\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("X-Frame-Options: DENY\r\n")
            append("Referrer-Policy: no-referrer\r\n")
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
