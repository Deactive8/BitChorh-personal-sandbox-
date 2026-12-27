package com.music.bitchord

import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore

/** Temporary, for a test build: saves why the app died as a text file in Downloads. */
object CrashRecorder {

    fun install(context: Context) {
        runCatching { reportLastExit(context) }
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                save(context, "crash", "Thread: ${thread.name}\n${error.stackTraceToString()}\n--- log ---\n${ownLog()}")
            }
            next?.uncaughtException(thread, error)
        }
    }

    /** Catches what the handler can't: native crashes and freezes. */
    private fun reportLastExit(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val last = manager.getHistoricalProcessExitReasons(null, 0, 1).firstOrNull() ?: return
        // A native tombstone is binary, so only its readable runs are kept.
        val trace = last.traceInputStream?.use { it.readBytes() }
            ?.toString(Charsets.ISO_8859_1)
            ?.replace(Regex("[^\\x20-\\x7E\\n\\t]+"), "\n")
            .orEmpty()
        save(context, "lastexit", "$last\n--- trace ---\n${trace.take(200_000)}")
    }

    private fun ownLog(): String = runCatching {
        ProcessBuilder("logcat", "-d", "-t", "400").redirectErrorStream(true).start()
            .inputStream.bufferedReader().use { it.readText() }
    }.getOrDefault("unavailable")

    private fun save(context: Context, kind: String, body: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "bitchord-$kind-${System.currentTimeMillis()}.txt")
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
        val header = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, " +
            "${Build.SUPPORTED_ABIS.joinToString()}\n"
        resolver.openOutputStream(uri)?.use { it.write((header + body).toByteArray()) }
    }
}
