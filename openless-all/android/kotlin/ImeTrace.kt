package com.openless.app

import android.os.Build
import android.os.Trace

/*
 * [LOCAL-ONLY, from mainline #1533] Perfetto / systrace sections for the
 * keyboard's hot paths, so a "typing feels slow" report shows which step took
 * the time. Section names only: never text, keys or candidates. They cost a
 * flag check when no trace is recording.
 *
 * Read them with: Perfetto (ui.perfetto.dev) "Record new trace" with the app's
 * process, or `adb shell perfetto -o /data/misc/perfetto-traces/ime.pftrace -t 10s
 * -a com.openless.app gfx view input`; then search for "OL.ime".
 */

/** Runs [action] inside a trace section named [name]. */
internal inline fun <T> imeStage(name: String, action: () -> T): T {
    Trace.beginSection(name)
    try { return action() } finally { Trace.endSection() }
}

/** Marks the start of time spent waiting in a queue; pair with [imeQueueEnd] and the same [cookie]. */
internal fun imeQueueBegin(name: String, cookie: Int): Boolean {
    val tracing = Build.VERSION.SDK_INT >= 29 && Trace.isEnabled()
    if (tracing) Trace.beginAsyncSection(name, cookie)
    return tracing
}

internal fun imeQueueEnd(name: String, cookie: Int, tracing: Boolean) {
    if (tracing && Build.VERSION.SDK_INT >= 29) Trace.endAsyncSection(name, cookie)
}
