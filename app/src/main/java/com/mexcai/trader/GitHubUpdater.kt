package com.mexcai.trader

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

class GitHubUpdater(private val context: Context) {

    data class UpdateInfo(
        val hasUpdate: Boolean,
        val currentVersion: String,
        val latestVersion: String,
        val downloadUrl: String,
        val releaseNotes: String,
        /** false = the check itself failed (network, wrong repo); [message] says why. */
        val ok: Boolean = true,
        val message: String = "",
        /** The new APK is signed with another key, so Android will refuse to install it over this app. */
        val signatureConflict: Boolean = false,
        val checkedAt: Long = System.currentTimeMillis()
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("ok", ok)
            put("hasUpdate", hasUpdate)
            put("currentVersion", currentVersion)
            put("latestVersion", latestVersion)
            put("downloadUrl", downloadUrl)
            put("message", message)
            put("signatureConflict", signatureConflict)
            put("checkedAt", checkedAt)
        }
    }

    fun checkLatestRelease(owner: String, repo: String, token: String = ""): UpdateInfo {
        val current = BuildConfig.VERSION_NAME
        fun failed(why: String) = UpdateInfo(false, current, current, "", "", ok = false, message = why)
        if (owner.isBlank() || repo.isBlank()) return failed("Вкажіть GitHub Owner та Repo у налаштуваннях.")
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://api.github.com/repos/${owner.trim()}/${repo.trim()}/releases/latest")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "MexcAiTrader/$current")
                if (token.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return failed(
                    when (code) {
                        404 -> "GitHub: 404. Репозиторій приватний (додайте GitHub Token) або ще немає жодного Release."
                        401 -> "GitHub: 401. Токен недійсний або прострочений."
                        403, 429 -> "GitHub тимчасово обмежив запити. Спробуйте за годину."
                        else -> "GitHub відповів HTTP $code."
                    }
                )
            }
            val raw = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
            parseRelease(raw, current, tokenUsed = token.isNotBlank(), ownSigner = ownSignerSha256())
        } catch (e: Exception) {
            failed("Немає зв'язку з GitHub (${e.message ?: e.javaClass.simpleName}).")
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Play-Protect compliant OTA update: opens the official GitHub Release APK link in the system browser
     * without requiring the restricted REQUEST_INSTALL_PACKAGES permission.
     */
    fun downloadAndInstall(downloadUrl: String, onProgress: (Int) -> Unit): String {
        if (!downloadUrl.startsWith("https://github.com/")) return "Посилання не з GitHub, відкривати не буду."
        return try {
            onProgress(100)
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "OK"
        } catch (e: Exception) {
            "Помилка відкриття завантаження: ${e.message}"
        }
    }

    /** SHA-256 of the certificate this installed copy is signed with, lower-case hex, "" when unknown. */
    @Suppress("DEPRECATION")
    private fun ownSignerSha256(): String = try {
        val pm = context.packageManager
        val sig = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                .signingInfo?.apkContentsSigners?.firstOrNull()
        } else {
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures?.firstOrNull()
        }
        if (sig == null) "" else MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
            .joinToString("") { String.format(Locale.US, "%02x", it) }
    } catch (_: Exception) {
        ""
    }

    companion object {
        private val SIGNER_LINE = Regex("signer-sha256:\\s*([0-9a-fA-F]{64})")

        /** Pure part of the check (unit-tested): GitHub "latest release" JSON -> what the app shows. */
        fun parseRelease(raw: String, current: String, tokenUsed: Boolean, ownSigner: String): UpdateInfo {
            val json = JSONObject(raw)
            val tag = json.optString("tag_name", "").trim().removePrefix("v")
            if (tag.isBlank()) {
                return UpdateInfo(false, current, current, "", "", ok = false, message = "GitHub повернув Release без номера версії.")
            }
            val notes = json.optString("body", "")
            val page = json.optString("html_url", "")
            var apkUrl = ""
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    if (a.optString("name", "").endsWith(".apk", ignoreCase = true)) {
                        apkUrl = a.optString("browser_download_url", "")
                        break
                    }
                }
            }
            val newer = isNewerVersion(tag, current)
            if (newer && apkUrl.isBlank()) {
                return UpdateInfo(false, current, tag, "", notes, message = "Є версія $tag, але APK ще збирається. Спробуйте за кілька хвилин.")
            }
            val newSigner = SIGNER_LINE.find(notes)?.groupValues?.get(1)?.lowercase(Locale.US) ?: ""
            // A private repo's asset link needs a login, so with a token the release page is opened instead
            val url = if (tokenUsed && page.isNotBlank()) page else apkUrl
            return UpdateInfo(
                hasUpdate = newer,
                currentVersion = current,
                latestVersion = tag,
                downloadUrl = url,
                releaseNotes = notes,
                signatureConflict = newer && newSigner.isNotBlank() && ownSigner.isNotBlank() && newSigner != ownSigner
            )
        }

        fun isNewerVersion(latest: String, current: String): Boolean {
            val lParts = latest.split(".").map { it.filter { ch -> ch.isDigit() }.toIntOrNull() ?: 0 }
            val cParts = current.split(".").map { it.filter { ch -> ch.isDigit() }.toIntOrNull() ?: 0 }
            val maxLen = maxOf(lParts.size, cParts.size)
            for (i in 0 until maxLen) {
                val l = lParts.getOrElse(i) { 0 }
                val c = cParts.getOrElse(i) { 0 }
                if (l != c) return l > c
            }
            return false
        }
    }
}
