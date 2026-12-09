package io.github.codeg0blin.videowallpaper

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tiny on-device event log so wallpaper problems can be diagnosed without a
 * computer (no adb/logcat needed). Keeps the most recent [MAX_LINES] lines
 * in a private file; MainActivity can share it as text. Contains only
 * playback events — no file names, no personal data.
 */
object DiagLog {
    private const val MAX_LINES = 400
    private const val FILE_NAME = "wallpaper_diag.log"

    private val lock = Any()
    private val lines = ArrayDeque<String>()
    private var file: File? = null
    private val lastThrottled = HashMap<String, Long>()
    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        synchronized(lock) {
            if (file != null) return
            val f = File(context.applicationContext.filesDir, FILE_NAME)
            file = f
            if (f.exists()) {
                try {
                    f.readLines().takeLast(MAX_LINES).forEach { lines.addLast(it) }
                } catch (_: Exception) {
                }
            }
        }
    }

    fun log(message: String) {
        synchronized(lock) {
            lines.addLast("${timeFormat.format(Date())} $message")
            while (lines.size > MAX_LINES) lines.removeFirst()
            try {
                file?.writeText(lines.joinToString("\n", postfix = "\n"))
            } catch (_: Exception) {
            }
        }
    }

    /** Logs at most once every 5 seconds per [key], for repeating errors. */
    fun logThrottled(key: String, message: String) {
        val now = SystemClock.uptimeMillis()
        synchronized(lock) {
            val last = lastThrottled[key]
            if (last != null && now - last < 5_000) return
            lastThrottled[key] = now
        }
        log(message)
    }

    fun dump(context: Context): String {
        init(context)
        synchronized(lock) {
            return if (lines.isEmpty()) "(log is empty)" else lines.joinToString("\n")
        }
    }

    fun clear() {
        synchronized(lock) {
            lines.clear()
            try {
                file?.delete()
            } catch (_: Exception) {
            }
        }
    }
}
