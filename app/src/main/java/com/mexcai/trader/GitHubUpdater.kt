package com.mexcai.trader

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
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

    fun checkLatestRelease(owner: String, repo: String): UpdateInfo {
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
            }
            if (conn.responseCode !in 200..299) {
                return UpdateInfo(false, current, current, "", "GitHub API відповів HTTP ${conn.responseCode}. Перевірте назву репозиторію або наявність Release.")
            }
            val raw = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
            val json = JSONObject(raw)
            val tag = json.optString("tag_name", current).removePrefix("v")
            val notes = json.optString("body", "")
            var apkUrl = ""
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = a.optString("browser_download_url", "")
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

    fun downloadAndInstall(downloadUrl: String, onProgress: (Int) -> Unit): String {
        var conn: HttpURLConnection? = null
        return try {
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val apkFile = File(updatesDir, "mexc_ai_update.apk")
            if (apkFile.exists()) apkFile.delete()

            val url = URL(downloadUrl)
            conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "MexcAiTrader-OTA")
            }
            val total = conn.contentLength.coerceAtLeast(1)
            var downloaded = 0
            conn.inputStream.use { input ->
                FileOutputStream(apkFile).use { output ->
                    val buf = ByteArray(8192)
                    var read: Int
                    while (input.read(buf).also { read = it } != -1) {
                        output.write(buf, 0, read)
                        downloaded += read
                        onProgress(((downloaded * 100L) / total).toInt().coerceIn(0, 100))
                    }
                }
            }

            val apkUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(installIntent)
            "OK"
        } catch (e: Exception) {
            "Помилка завантаження APK: ${e.message}"
        } finally {
            conn?.disconnect()
        }
    }

    private fun isNewerVersion(latest: String, current: String): Boolean {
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
