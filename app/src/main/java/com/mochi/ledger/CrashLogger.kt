package com.mochi.ledger

import android.content.Context
import com.mochi.ledger.capture.DiagnosticEngine
import com.mochi.ledger.capture.DiagnosticSeverity
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object CrashLogger {
    private const val STABILITY_PREFS_NAME = "mochi_stability_prefs"
    private const val KEY_BG_EXCEPTION_COUNT = "bg_exception_count"
    private val counterLock = Any()

    private fun crashFile(context: Context): File = File(context.filesDir, "crash_last.log")

    private fun stabilityPrefs(context: Context) =
        context.applicationContext.getSharedPreferences(STABILITY_PREFS_NAME, Context.MODE_PRIVATE)

    fun getBackgroundExceptionCount(context: Context): Int = synchronized(counterLock) {
        runCatching {
            stabilityPrefs(context).getInt(KEY_BG_EXCEPTION_COUNT, 0)
        }.getOrDefault(0)
    }

    private fun incrementBackgroundExceptionCount(context: Context) {
        synchronized(counterLock) {
            runCatching {
                val sp = stabilityPrefs(context)
                val next = sp.getInt(KEY_BG_EXCEPTION_COUNT, 0) + 1
                sp.edit().putInt(KEY_BG_EXCEPTION_COUNT, next).apply()
            }
        }
    }

    private fun resetBackgroundExceptionCount(context: Context) {
        synchronized(counterLock) {
            runCatching {
                stabilityPrefs(context).edit().putInt(KEY_BG_EXCEPTION_COUNT, 0).apply()
            }
        }
    }

    fun install(context: Context) {
        val appContext = context.applicationContext
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val text = buildReport(thread, throwable)
                crashFile(appContext).writeText(text, Charsets.UTF_8)
            } catch (_: Exception) { }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    fun logBackgroundException(context: Context, tag: String, throwable: Throwable) {
        val appContext = context.applicationContext
        try {
            val text = buildReport(Thread.currentThread(), RuntimeException("[$tag] background exception (caught)", throwable))
            crashFile(appContext).writeText(text, Charsets.UTF_8)
        } catch (_: Exception) { }
        incrementBackgroundExceptionCount(appContext)
        runCatching {
            DiagnosticEngine.log(appContext, "CRASH_BG", "[$tag] ${throwable.javaClass.simpleName}", DiagnosticSeverity.WARN)
        }
    }

    private fun buildReport(thread: Thread, throwable: Throwable): String {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())
        return "Time: $time\nThread: ${thread.name}\nStack:\n$sw"
    }

    fun readCrashLog(context: Context): String? {
        val f = crashFile(context)
        return if (f.exists() && f.length() > 0L) f.readText(Charsets.UTF_8) else null
    }

    fun clearCrashLog(context: Context) {
        val f = crashFile(context)
        if (f.exists()) f.delete()
        resetBackgroundExceptionCount(context)
    }
}
