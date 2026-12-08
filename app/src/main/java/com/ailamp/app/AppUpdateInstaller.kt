package com.ailamp.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

internal object AppUpdateInstaller {
    private val client = OkHttpClient.Builder()
        .readTimeout(30, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()

    class IncompatibleApk : IOException()

    suspend fun download(
        context: Context,
        release: AppReleaseCheck.Release,
        onProgress: (Int) -> Unit,
    ): File {
        val expectedBytes = release.apkSize ?: throw IOException("Release APK unavailable")
        val directory = File(context.cacheDir, "app-updates").apply { mkdirs() }
        val destination = File(directory, "AI-Lamp.apk")
        val temporary = File.createTempFile("update-", ".apk", context.cacheDir)
        val coroutine = currentCoroutineContext()
        try {
            val request = Request.Builder().url(release.apkUrl).build()
            client.newCall(request).execute().use { response ->
                val body = response.body
                if (!response.isSuccessful || body == null) throw IOException("APK download failed")
                body.byteStream().use { input ->
                    temporary.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var received = 0L
                        var lastPercent = 0
                        while (true) {
                            coroutine.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            received += count
                            if (received > expectedBytes) throw IOException("Unexpected APK size")
                            output.write(buffer, 0, count)
                            val percent = (received * 100 / expectedBytes).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        }
                        if (received != expectedBytes) throw IOException("Incomplete APK")
                    }
                }
            }
            coroutine.ensureActive()
            verify(context, temporary, release.tag.removePrefix("v"))
            coroutine.ensureActive()
            if (!temporary.renameTo(destination)) throw IOException("Unable to stage APK")
            return destination
        } finally {
            temporary.delete()
        }
    }

    @Suppress("DEPRECATION")
    private fun verify(context: Context, apk: File, expectedVersion: String) {
        // Some Android versions only collect archive certificates when GET_SIGNATURES is set.
        val flags = PackageManager.GET_SIGNATURES or
            (if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else 0)
        val pm = context.packageManager
        val candidate = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: throw IncompatibleApk()
        val installed = pm.getPackageInfo(context.packageName, flags)

        fun signers(info: PackageInfo) =
            (if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else null)
                ?.toSet() ?: info.signatures?.toSet().orEmpty()

        val candidateSigners = signers(candidate)
        if (candidate.packageName != context.packageName || candidate.versionName != expectedVersion ||
            candidate.versionCode <= installed.versionCode || candidateSigners.isEmpty() ||
            candidateSigners != signers(installed)
        ) throw IncompatibleApk()
    }

    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
        context.startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
    }
}
