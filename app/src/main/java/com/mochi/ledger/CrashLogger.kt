package com.mochi.ledger

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object CrashLogger {
    private fun crashFile(context: Context): File = File(context.filesDir, "crash_last.log")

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
        try {
            val text = buildReport(Thread.currentThread(), RuntimeException("[$tag] background exception (caught)", throwable))
            crashFile(context.applicationContext).writeText(text, Charsets.UTF_8)
        } catch (_: Exception) { }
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
    }
}
