package com.mexcai.trader

import android.content.Context
import android.content.Intent
import android.net.Uri
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

class GitHubUpdater(private val context: Context) {

    data class UpdateInfo(
        val hasUpdate: Boolean,
        val currentVersion: String,
        val latestVersion: String,
        val downloadUrl: String,
        val releaseNotes: String
    )

    fun checkLatestRelease(owner: String, repo: String, token: String = ""): UpdateInfo {
        val current = BuildConfig.VERSION_NAME
        if (owner.isBlank() || repo.isBlank()) {
            return UpdateInfo(false, current, current, "", "Вкажіть GitHub Owner та Repo у Налаштуваннях.")
        }
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://api.github.com/repos/$owner/$repo/releases/latest")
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
                val hint = if (code == 404) {
                    "HTTP 404: репозиторій приватний (додайте GitHub Token) або ще немає опублікованого Release."
                } else {
                    "GitHub API відповів HTTP $code."
                }
                return UpdateInfo(false, current, current, "", hint)
            }
            val raw = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
            val json = JSONObject(raw)
            val tag = json.optString("tag_name", current).removePrefix("v")
            val notes = json.optString("body", "")
            var apkUrl = json.optString("html_url", "")
            val assets = json.optJSONArray("assets")
            if (assets != null && token.isBlank()) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = a.optString("browser_download_url", apkUrl)
                        break
                    }
                }
            }
            val newer = isNewerVersion(tag, current)
            UpdateInfo(newer && apkUrl.isNotBlank(), current, tag, apkUrl, notes)
        } catch (e: Exception) {
            UpdateInfo(false, current, current, "", "Помилка перевірки: ${e.message}")
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Play-Protect compliant OTA update: opens the official GitHub Release APK link in the system browser
     * without requiring the restricted REQUEST_INSTALL_PACKAGES permission.
     */
    fun downloadAndInstall(downloadUrl: String, onProgress: (Int) -> Unit): String {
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
