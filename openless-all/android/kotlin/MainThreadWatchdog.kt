package com.openless.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * [LOCAL-ONLY] Records where the main thread is stuck when it stops
 * responding, so a hang (the app or keyboard not coming up) leaves evidence
 * without root or an ANR trace. A background thread posts a no-op to the
 * main looper every [PING_MS]; if one has not run after [STALL_MS] it writes
 * the main thread's stack once to files/logs/main-thread-stalls.log (and
 * logcat), then notes how long the stall lasted when the main thread
 * answers again. Costs one tiny message every couple of seconds.
 */
internal object MainThreadWatchdog {
    private const val TAG = "OpenLessWatchdog"
    private const val PING_MS = 2_000L
    private const val STALL_MS = 5_000L
    private const val MAX_LOG_BYTES = 256 * 1024L

    @Volatile private var lastAnswered = SystemClock.uptimeMillis()
    @Volatile private var started = false

    fun start(context: Context) {
        if (started) return
        started = true
        val log = File(context.filesDir, "logs/main-thread-stalls.log")
        val main = Handler(Looper.getMainLooper())
        val process = if (android.os.Build.VERSION.SDK_INT >= 28) android.app.Application.getProcessName() else "pid ${android.os.Process.myPid()}"
        Thread({
            var reportedStallAt = 0L
            while (true) {
                main.post { lastAnswered = SystemClock.uptimeMillis() }
                try { Thread.sleep(PING_MS) } catch (_: InterruptedException) { return@Thread }
                val now = SystemClock.uptimeMillis()
                val silentFor = now - lastAnswered
                if (silentFor >= STALL_MS) {
                    if (reportedStallAt == 0L) {
                        reportedStallAt = lastAnswered
                        val stack = Looper.getMainLooper().thread.stackTrace.joinToString("\n") { "    at $it" }
                        write(log, "main thread unresponsive for ${silentFor}ms ($process)\n$stack")
                    }
                } else if (reportedStallAt != 0L) {
                    write(log, "main thread responsive again; stalled ~${lastAnswered - reportedStallAt}ms ($process)")
                    reportedStallAt = 0L
                }
            }
        }, "openless-main-watchdog").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    private fun write(file: File, message: String) {
        Log.w(TAG, message)
        runCatching {
            file.parentFile?.mkdirs()
            if (file.length() > MAX_LOG_BYTES) file.writeText("")
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            file.appendText("[$time] $message\n\n")
        }
    }
}
