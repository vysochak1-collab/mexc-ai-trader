package com.mexcai.trader

import android.content.Context
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class PcBridgeServer(private val context: Context) {

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var currentPort = 8765

    private val pcHtmlCache: String by lazy {
        try {
            context.assets.open("pc_dashboard.html").bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            "<html><body style='background:#0b0f17;color:#fff;font-family:sans-serif;padding:20px'><h2>MEXC AI Trader PC Bridge</h2><p>API available at /api/state</p></body></html>"
        }
    }

    fun start(port: Int): String {
        if (running.get() && currentPort == port) {
            return buildUrl(port)
        }
        stop()
        currentPort = port
        return try {
            val ss = ServerSocket(port)
            serverSocket = ss
            running.set(true)
            acceptThread = Thread {
                while (running.get()) {
                    try {
                        val client = ss.accept()
                        Thread { handleClient(client) }.start()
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
        AppRuntime.pcServerUrl = ""
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val out = socket.getOutputStream()

            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore("?")

            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }

            if (method == "OPTIONS") {
                sendResponse(out, 204, "text/plain", "")
                return
            }

            if (method == "POST" && path == "/api/action") {
                val bodyChars = CharArray(contentLength.coerceIn(0, 65536))
                var readTotal = 0
                while (readTotal < bodyChars.size) {
                    val r = reader.read(bodyChars, readTotal, bodyChars.size - readTotal)
                    if (r <= 0) break
                    readTotal += r
                }
                val bodyStr = String(bodyChars, 0, readTotal)
                val resp = handlePcAction(bodyStr)
                sendResponse(out, 200, "application/json; charset=utf-8", resp)
                return
            }

            when (path) {
                "/api/state" -> {
                    val stateJson = AppRuntime.buildFullStateJson().toString()
                    sendResponse(out, 200, "application/json; charset=utf-8", stateJson)
                }
                else -> {
                    sendResponse(out, 200, "text/html; charset=utf-8", pcHtmlCache)
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun handlePcAction(bodyStr: String): String {
        return try {
            val req = JSONObject(bodyStr)
            val action = req.optString("action", "")
            val signalId = req.optString("signalId", "")
            val price = req.optDouble("price", 0.0)
            when (action) {
                "enter" -> {
                    val sig = AppRuntime.journal.findById(signalId)
                    if (sig != null) {
                        val upd = AppRuntime.confirmUserEntry(sig, price)
                        JSONObject().put("ok", true).put("signal", upd.toJson()).toString()
                    } else {
                        JSONObject().put("ok", false).put("error", "Signal not found").toString()
                    }
                }
                "exit" -> {
                    val upd = AppRuntime.confirmUserExit(signalId, price)
                    if (upd != null) {
                        JSONObject().put("ok", true).put("signal", upd.toJson()).toString()
                    } else {
                        JSONObject().put("ok", false).put("error", "Signal not found").toString()
                    }
                }
                else -> JSONObject().put("ok", false).put("error", "Unknown action").toString()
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
