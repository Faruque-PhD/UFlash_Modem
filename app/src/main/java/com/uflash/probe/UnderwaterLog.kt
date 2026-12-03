package com.uflash.probe

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Offline-friendly log helpers for runs where the phone cannot be connected.
 * SessionLog already writes every event immediately to app-private external files; this
 * helper adds an explicit mirror into a public Documents/UFlashLogs folder so logs can be
 * retrieved later over USB/MTP/file manager without opening the app or requiring network.
 */
object UnderwaterLog {

    fun exportToDocuments(ctx: Context, source: File): File? {
        // MediaStore appends .txt to a text/plain item whose display name ends in .log.
        // Use the final name up front so the path we log matches the file on disk.
        val name = source.name.removeSuffix(".log") + ".txt"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = ctx.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOCUMENTS + "/UFlashLogs"
                    )
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Files.getContentUri("external"), values) ?: return null
                resolver.openOutputStream(uri, "w")?.use { out ->
                    FileInputStream(source).use { it.copyTo(out) }
                } ?: return null
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                // Also return the expected conventional path for UI/logs.
                File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
                    "UFlashLogs/$name"
                )
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
                    "UFlashLogs"
                )
                check(dir.exists() || dir.mkdirs()) { "Could not create ${dir.absolutePath}" }
                val dest = File(dir, name)
                FileInputStream(source).use { input ->
                    FileOutputStream(dest, false).use { output -> input.copyTo(output) }
                }
                dest
            }
        } catch (_: Exception) {
            null
        }
    }

    fun exportNote(ctx: Context): String {
        val publicDir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "Documents/UFlashLogs/ (MediaStore, visible in Files app/MTP)"
        } else {
            @Suppress("DEPRECATION")
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "UFlashLogs").absolutePath
        }
        val privateDir = (ctx.getExternalFilesDir(null) ?: ctx.filesDir).absolutePath + "/logs"
        return "private=$privateDir public=$publicDir"
    }

    fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
}
