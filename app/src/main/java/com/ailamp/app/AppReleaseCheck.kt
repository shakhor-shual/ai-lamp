package com.ailamp.app

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal object AppReleaseCheck {
    private const val REPOSITORY = "shakhor-shual/ai-lamp"
    private val versionPattern = Regex("""v?([0-9]{1,9})\.([0-9]{1,9})\.([0-9]{1,9})""")
    private val client = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()

    data class Release(val tag: String, val apkName: String, val apkSize: Long?) {
        val url: String get() = "https://github.com/$REPOSITORY/releases/tag/$tag"
        val apkUrl: String get() = "https://github.com/$REPOSITORY/releases/download/$tag/$apkName"
    }

    private fun version(value: String): List<Int>? =
        versionPattern.matchEntire(value)?.groupValues?.drop(1)?.map(String::toInt)

    @Throws(IOException::class)
    fun findUpdate(installedVersion: String, apkName: String): Release? {
        val installed = version(installedVersion) ?: throw IOException("Unrecognized installed version")
        val request = Request.Builder()
            .url("https://api.github.com/repos/$REPOSITORY/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("GitHub returned HTTP ${response.code}")
            val release = JSONObject(response.body?.string().orEmpty())
            if (release.optBoolean("draft") || release.optBoolean("prerelease")) return@use null
            val tag = release.getString("tag_name")
            val available = version(tag) ?: throw IOException("Unrecognized release tag")
            val firstDifference = available.indices.firstOrNull { available[it] != installed[it] }
            if (firstDifference == null || available[firstDifference] < installed[firstDifference]) return@use null
            val assets = release.optJSONArray("assets")
            val apk = (0 until (assets?.length() ?: 0))
                .mapNotNull { assets?.optJSONObject(it) }
                .firstOrNull { it.optString("name") == apkName && it.optString("state") == "uploaded" }
                ?: return@use null
            Release(tag, apkName, apk.optLong("size").takeIf { it > 0 })
        }
    }
}
