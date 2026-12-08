package com.hinnka.mycamera.about

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Lightweight GitHub Releases update detection for the About page.
 * Fetches the latest published release (no auth) and compares it with the
 * installed versionName. All network errors are swallowed silently.
 */
object AboutUpdateChecker {
    private const val TAG = "AboutUpdateChecker"
    private const val API_URL = "https://api.github.com/repos/zax-universe/azxcam/releases/latest"

    const val REPOSITORY_URL = "https://github.com/zax-universe/azxcam"
    const val DEVELOPER_EMAIL = "azam@azx.web.id"
    const val TELEGRAM_CHANNEL_URL = "https://t.me/ambadev"
    const val TELEGRAM_COMMUNITY_URL = "https://t.me/azxcam"
    const val WEBSITE_URL = "https://azx.web.id"
    const val CAMERA_WEBSITE_URL = "https://cam.azx.web.id"
    const val GPL_SOURCE_URL = "https://github.com/eszdman/PhotonCamera"

    data class LatestRelease(
        val tagName: String,
        val htmlUrl: String
    )

    /**
     * Blocking network call — must be invoked from a background dispatcher.
     * Returns null on any failure (offline, HTTP error, malformed JSON).
     */
    fun fetchLatestRelease(): LatestRelease? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(API_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Accept", "application/vnd.github+json")
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            val root = JSONObject(body)
            val tagName = root.optString("tag_name").orEmpty()
            val htmlUrl = root.optString("html_url").orEmpty()
            if (tagName.isBlank()) return null
            LatestRelease(
                tagName = tagName,
                htmlUrl = htmlUrl.ifBlank { REPOSITORY_URL }
            )
        } catch (error: Exception) {
            android.util.Log.w(TAG, "Release check failed", error)
            null
        } finally {
            connection?.disconnect()
        }
    }

    /** True when [latest] is a strictly newer version than [installed]. */
    fun isNewer(installed: String, latest: String): Boolean {
        val installedParts = parseVersion(installed) ?: return false
        val latestParts = parseVersion(latest) ?: return false
        val size = maxOf(installedParts.size, latestParts.size)
        for (index in 0 until size) {
            val a = installedParts.getOrElse(index) { 0 }
            val b = latestParts.getOrElse(index) { 0 }
            if (a != b) return b > a
        }
        return false
    }

    private fun parseVersion(version: String): List<Int>? {
        val cleaned = version.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-').substringBefore('+')
        if (cleaned.isEmpty()) return null
        return try {
            cleaned.split('.').map { it.trim().toInt() }
        } catch (error: NumberFormatException) {
            null
        }
    }
}
