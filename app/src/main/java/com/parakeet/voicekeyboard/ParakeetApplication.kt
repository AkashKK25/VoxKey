package com.parakeet.voicekeyboard

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ParakeetApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                PrintWriter(sw).use { w ->
                    w.println(header())
                    w.println("Thread: ${thread.name}")
                    throwable.printStackTrace(w)
                }
                File(filesDir, CRASH_LOG_FILE).writeText(sw.toString())
            } catch (_: Throwable) {
            }
            previousHandler?.uncaughtException(thread, throwable)
        }

        // Crashes in native code and kills by Android leave no Java stack trace. Ask Android why
        // the previous run ended and keep a short note for the setup screen.
        if (Build.VERSION.SDK_INT >= 30) {
            Thread { recordPreviousExit() }.start()
        }
    }

    private fun header(): String {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val version = try {
            val info = packageManager.getPackageInfo(packageName, 0)
            info.versionName ?: "?"
        } catch (_: Throwable) {
            "?"
        }
        return "VoxKey $version · $time\n" +
            "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
    }

    private fun recordPreviousExit() {
        try {
            val prefs = getSharedPreferences("parakeet_prefs", Context.MODE_PRIVATE)
            val seen = prefs.getLong(KEY_LAST_EXIT_SEEN, 0L)
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val exits = am.getHistoricalProcessExitReasons(packageName, 0, 5)
            val newest = exits.maxByOrNull { it.timestamp } ?: return
            if (newest.timestamp <= seen) return
            prefs.edit().putLong(KEY_LAST_EXIT_SEEN, newest.timestamp).apply()

            for (exit in exits.sortedByDescending { it.timestamp }) {
                if (exit.timestamp <= seen) break
                val reason = describeExit(exit) ?: continue
                val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(exit.timestamp))
                val text = buildString {
                    append("Android ended the app unexpectedly\n")
                    append(time).append(" · ").append(reason).append('\n')
                    append("Process: ").append(exit.processName)
                    val extra = exit.description
                    if (!extra.isNullOrBlank()) append('\n').append(extra)
                    append('\n').append(header())
                }
                File(filesDir, EXIT_LOG_FILE).writeText(text)
                break
            }
        } catch (_: Throwable) {
        }
    }

    /** A readable reason, or null when the exit was normal or harmless. */
    private fun describeExit(exit: ApplicationExitInfo): String? {
        // A process that was only cached in the background and got cleaned up is normal.
        val wasInUse = exit.importance < ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE
        return when (exit.reason) {
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native crash"
            ApplicationExitInfo.REASON_ANR -> "Not responding (ANR)"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "Failed to start"
            ApplicationExitInfo.REASON_LOW_MEMORY ->
                if (wasInUse) "Stopped because the phone ran low on memory" else null
            ApplicationExitInfo.REASON_SIGNALED ->
                if (wasInUse) "Killed by the system (signal ${exit.status})" else null
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE ->
                if (wasInUse) "Stopped for using too many resources" else null
            else -> null
        }
    }

    companion object {
        const val CRASH_LOG_FILE = "last_crash.txt"
        const val EXIT_LOG_FILE = "last_exit.txt"
        private const val KEY_LAST_EXIT_SEEN = "last_exit_seen"
    }
}
