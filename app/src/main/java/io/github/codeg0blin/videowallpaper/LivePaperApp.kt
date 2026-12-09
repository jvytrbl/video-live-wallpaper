package io.github.codeg0blin.videowallpaper

import android.app.Application
import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * App-wide setup. Installs a crash catcher for the whole process (the app
 * screens and the wallpaper share one process): if anything crashes, the
 * error is saved to a private file and the diagnostic log before Android
 * closes the app, and the next launch offers to share the report.
 * Nothing is ever sent anywhere automatically — the app has no internet.
 */
class LivePaperApp : Application() {

    override fun onCreate() {
        super.onCreate()
        DiagLog.init(this)
        CrashReports.install(this)
    }
}

object CrashReports {
    private const val FILE = "last_crash.txt"
    private const val MAX_CHARS = 12_000

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                save(app, thread, error)
            } catch (_: Throwable) {
                // Never let the crash catcher itself get in the way.
            }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun save(context: Context, thread: Thread, error: Throwable) {
        val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        val version = try {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        } catch (_: Exception) { "?" }
        val report = buildString {
            append("LivePaper crash report\n")
            append("Time: ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())).append('\n')
            append("Version: ").append(version).append('\n')
            append("Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append("), ")
            append(Build.MODEL).append('\n')
            append("Thread: ").append(thread.name).append("\n\n")
            append(trace.take(MAX_CHARS))
        }
        File(context.filesDir, FILE).writeText(report)
        DiagLog.log("CRASH on ${thread.name}: ${error.javaClass.simpleName}: ${error.message}")
    }

    /** The report from the last crash, if one hasn't been dealt with yet. */
    fun pending(context: Context): String? =
        File(context.filesDir, FILE).takeIf { it.exists() }?.readText()

    fun clear(context: Context) {
        File(context.filesDir, FILE).delete()
    }
}
