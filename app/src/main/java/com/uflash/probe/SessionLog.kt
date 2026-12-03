package com.uflash.probe

import android.content.Context
import android.os.Build
import android.os.SystemClock
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Writes each event to an app-private file immediately so a run survives process death. */
class SessionLog(ctx: Context) {
    private val startedAtMs = System.currentTimeMillis()
    private val startedAtElapsedMs = SystemClock.elapsedRealtime()
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = java.util.TimeZone.getTimeZone("UTC")
    }
    val file: File

    init {
        val dir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "logs")
        check(dir.exists() || dir.mkdirs()) { "Could not create log directory: ${dir.absolutePath}" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(startedAtMs))
        file = File(dir, "uflash_session_$stamp.log")
        val version = try {
            @Suppress("DEPRECATION")
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "unknown"
        } catch (_: Exception) { "unknown" }
        append("SESSION_START appVersion=$version device=${Build.MANUFACTURER} ${Build.MODEL} " +
            "android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT}")
    }

    @Synchronized
    fun append(message: String) {
        val wall = timeFormat.format(Date())
        val elapsed = SystemClock.elapsedRealtime() - startedAtElapsedMs
        FileOutputStream(file, true).bufferedWriter(Charsets.UTF_8).use {
            it.append(wall).append(" elapsed_ms=").append(elapsed.toString())
                .append(" ").append(message.replace('\n', ' ')).append('\n')
        }
    }

    fun sessionDurationMs(): Long = SystemClock.elapsedRealtime() - startedAtElapsedMs
}
