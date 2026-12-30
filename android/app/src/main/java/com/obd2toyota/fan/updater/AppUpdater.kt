package com.obd2toyota.fan.updater

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class ReleaseInfo(
    val tagName: String,
    val version: String,
    val apkName: String,
    val apkApiUrl: String,
    val browserDownloadUrl: String,
    val notes: String
)

sealed class UpdateCheckResult {
    data class UpdateAvailable(val release: ReleaseInfo) : UpdateCheckResult()
    data class UpToDate(val currentVersion: String) : UpdateCheckResult()
    data class NeedsAuthOrPublic(val code: Int, val message: String) : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

object AppUpdater {
    private const val REPO = "kitgit74/OBD2-Toyota"
    private const val PREFS = "updater_prefs"
    private const val KEY_TOKEN = "github_token"

    fun getSavedToken(context: Context): String {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TOKEN, "") ?: ""
    }

    fun saveToken(context: Context, token: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TOKEN, token.trim())
            .apply()
    }

    suspend fun checkLatestRelease(currentVersion: String, token: String): UpdateCheckResult =
        withContext(Dispatchers.IO) {
            try {
                val url = URL("https://api.github.com/repos/$REPO/releases/latest")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 10000
                    readTimeout = 15000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "OBD2ToyotaFan/$currentVersion")
                    if (token.isNotBlank()) {
                        setRequestProperty("Authorization", "Bearer ${token.trim()}")
                    }
                }

                val code = conn.responseCode
                if (code == 401 || code == 404) {
                    val msg = if (token.isBlank()) {
                        "Репозиторій приватний (HTTP $code). Зроби його публічним або вкажи GitHub token."
                    } else {
                        "Немає доступу (HTTP $code). Перевір GitHub token."
                    }
                    return@withContext UpdateCheckResult.NeedsAuthOrPublic(code, msg)
                }
                if (code !in 200..299) {
                    return@withContext UpdateCheckResult.Error("GitHub HTTP $code")
                }

                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                val tag = json.optString("tag_name", "")
                val remoteVersion = tag.removePrefix("v").removePrefix("V").trim()
                val notes = json.optString("body", "")
                val assets = json.optJSONArray("assets")

                var apkName = ""
                var apkApiUrl = ""
                var browserUrl = ""
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        val name = asset.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkName = name
                            apkApiUrl = asset.optString("url", "")
                            browserUrl = asset.optString("browser_download_url", "")
                            break
                        }
                    }
                }

                if (apkApiUrl.isBlank() && browserUrl.isBlank()) {
                    return@withContext UpdateCheckResult.Error("У релізі $tag не знайдено APK-файл")
                }

                if (isNewerVersion(remoteVersion, currentVersion)) {
                    UpdateCheckResult.UpdateAvailable(
                        ReleaseInfo(
                            tagName = tag,
                            version = remoteVersion,
                            apkName = apkName,
                            apkApiUrl = apkApiUrl,
                            browserDownloadUrl = browserUrl,
                            notes = notes
                        )
                    )
                } else {
                    UpdateCheckResult.UpToDate(currentVersion)
                }
            } catch (e: Exception) {
                UpdateCheckResult.Error("Помилка перевірки: ${e.message}")
            }
        }

    suspend fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        token: String,
        onProgress: (Float) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            val useApiAsset = token.isNotBlank() && release.apkApiUrl.isNotBlank()
            val targetUrl = if (useApiAsset) release.apkApiUrl else release.browserDownloadUrl
            var conn = openConnection(targetUrl, useApiAsset, token)

            // Handle GitHub asset redirects (302 to signed S3/release-assets URL without auth header)
            var redirects = 0
            while (conn.responseCode in listOf(301, 302, 303, 307, 308) && redirects < 5) {
                val loc = conn.getHeaderField("Location") ?: break
                conn.disconnect()
                conn = openConnection(loc, useApiAccept = false, token = "")
                redirects++
            }

            if (conn.responseCode !in 200..299) {
                return@withContext Result.failure(Exception("HTTP ${conn.responseCode} при завантаженні APK"))
            }

            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val apkFile = File(updatesDir, release.apkName.ifBlank { "update.apk" })
            val totalBytes = conn.contentLengthLong.takeIf { it > 0 } ?: -1L

            conn.inputStream.use { inp ->
                FileOutputStream(apkFile).use { out ->
                    val buf = ByteArray(16 * 1024)
                    var downloaded = 0L
                    while (true) {
                        val read = inp.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        downloaded += read
                        if (totalBytes > 0) {
                            onProgress((downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f))
                        }
                    }
                }
            }
            onProgress(1f)
            Result.success(apkFile)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun openConnection(urlStr: String, useApiAccept: Boolean, token: String): HttpURLConnection {
        return (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 15000
            readTimeout = 30000
            setRequestProperty("User-Agent", "OBD2ToyotaFan-Updater")
            if (useApiAccept) {
                setRequestProperty("Accept", "application/octet-stream")
            }
            if (token.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${token.trim()}")
            }
        }
    }

    fun installApk(context: Context, apkFile: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            return false
        }

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
        return true
    }

    private fun isNewerVersion(remote: String, local: String): Boolean {
        val rParts = remote.split(".").map { it.toIntOrNull() ?: 0 }
        val lParts = local.split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }
}
