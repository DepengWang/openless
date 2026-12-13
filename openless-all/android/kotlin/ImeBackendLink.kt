package com.openless.app

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.View

/**
 * [LOCAL-ONLY] The keyboard's link to the backend: the runtime service, the
 * heartbeat, the "is the voice link alive" status dot in every panel header,
 * which recognizer the next dictation uses, and the recheck after a mic tap
 * found the backend not ready. Moved out of OpenLessImeService unchanged;
 * function bodies run with the service as receiver.
 */
internal class ImeBackendLink(private val service: OpenLessImeService) {
    /** For the settings page's diagnostics line. */
    val hasIndicator: Boolean get() = backendLinkIndicator != null

    /** Starts the heartbeat (service onCreate). */
    fun startHeartbeat() { backendHeartbeatHandler.post(backendHeartbeatRunnable) }

    /** Stops the heartbeat and the dot's animation (service onDestroy). */
    fun stopHeartbeat() {
        backendHeartbeatHandler.removeCallbacks(backendHeartbeatRunnable)
        backendLinkPulseAnimator?.cancel()
    }

    /** A mic tap found the backend not ready: start timing the recovery (once per recheck loop). */
    fun onNotReadyAtMicTap() {
        if (awaitingBackendReadyRecheck) return
        backendRecheckStartedAtMs = android.os.SystemClock.elapsedRealtime()
        android.util.Log.w("OpenLessImeService", "backend not ready at mic tap; starting recovery watch")
        OpenLessProcessRestartStats(service, "mictap").recordStart()
    }

    /** A new status dot for a panel header, already colored and pulsing. */
    fun buildIndicator(): View = with(service) {
        // Status dot: see backendLinkIndicator's field comment. Reassigned
        // here on every panel rebuild (buildBrandView() is shared by every
        // panel's own header), then immediately colored so it never shows a
        // stale state (e.g. still green right after a rebuild that happened
        // while actually recording) — visible everywhere per product
        // request, not just the Voice panel.
        backendLinkIndicator = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(linkReadyColor)
            }
        }
        // Continuous breathing pulse so the dot reads as "alive" rather
        // than a static badge — cancels whatever animator was running on
        // the previous panel's now-discarded indicator first, since each
        // rebuild creates a brand new View instance.
        backendLinkPulseAnimator?.cancel()
        backendLinkPulseAnimator = android.animation.ObjectAnimator.ofFloat(backendLinkIndicator, View.ALPHA, 1f, 0.35f).apply {
            duration = BACKEND_LINK_READY_PULSE_DURATION_MS
            repeatMode = android.animation.ValueAnimator.REVERSE
            repeatCount = android.animation.ValueAnimator.INFINITE
            start()
        }
        updateBackendLinkIndicator()
        return backendLinkIndicator!!
    }

    // Small always-on status dot next to the Logo (every panel's header
    // rebuilds this via buildBrandView()) — a glance-able "is the backend
    // voice link actually alive right now" signal, for the symptom where
    // tapping the mic silently did nothing (no waveform movement) because
    // the link had quietly dropped, then recovered on its own moments
    // later. Reassigned on every panel rebuild, same pattern as
    // voiceButton/status below.
    private var backendLinkIndicator: View? = null
    private var backendLinkPulseAnimator: android.animation.ObjectAnimator? = null
    // Which recognizer the next dictation uses, as nativeAsrRoute() reports
    // it ("cloud", "local", "localRaw", "unavailable"). The idle dot shows
    // local in dark green and pure-local raw output (no usable polish
    // channel, or no network to reach it) in light white. Refreshed off the
    // main thread by refreshAsrRoute().
    private var asrRoute = "cloud"
    private var networkAvailable = true
    private val asrRouteRefreshing = java.util.concurrent.atomic.AtomicBoolean(false)
    // Updated only by the heartbeat check (see startBackendHeartbeat()),
    // not by the normal recording/processing/done states — those already
    // take priority in updateBackendLinkIndicator(). False means the most
    // recent heartbeat found isBackendReady() false.
    private var backendLinkHealthy = true
    private val backendHeartbeatHandler = Handler(Looper.getMainLooper())
    private val backendHeartbeatRunnable = object : Runnable {
        override fun run() {
            runBackendHeartbeatCheck()
            backendHeartbeatHandler.postDelayed(this, BACKEND_HEARTBEAT_INTERVAL_MS)
        }
    }
    /** [LOCAL-ONLY] The status dot's "ready" green for the current palette. */
    private val linkReadyColor: Int
        get() = service.imeColors.statusReady(LINK_COLOR_READY)

    // Also requires a registered Activity Context (see
    // OpenLessNative.nativeHasRegisteredActivityContext()'s doc comment),
    // not just a running backend: the Rust backend can stay healthy long
    // after its last Activity is destroyed, but every dictation/waveform
    // status notification silently fails without one — recording would
    // otherwise start with zero visible feedback (no waveform, no red
    // warning, nothing), looking exactly like the mic tap did nothing.
    internal fun isBackendReady(): Boolean = try {
        OpenLessNative.requireBackendContract()
        OpenLessNative.nativeHasRegisteredActivityContext()
    } catch (error: Throwable) {
        false
    }

    /**
     * Runs every BACKEND_HEARTBEAT_INTERVAL_MS for the service's whole
     * lifetime (started in onCreate(), stopped in onDestroy()) — not just
     * while actively recording — so backendLinkIndicator can catch the link
     * having quietly dropped *before* the user taps the mic and gets no
     * waveform, instead of only reacting after a failed tap (see "mictap").
     * On a bad reading it also proactively calls ensureBackendReady() the
     * same way a failed mic tap already does, so the self-recovery this
     * symptom relies on gets a head start instead of waiting for the next
     * tap.
     */
    private fun runBackendHeartbeatCheck(): Unit = with(service) {
        val ready = isBackendReady()
        backendLinkHealthy = ready
        lastHeartbeatElapsedRealtime = android.os.SystemClock.elapsedRealtime()
        lastHeartbeatReady = ready
        // Always repaint the currently mounted indicator. Previously this was
        // skipped while recording/processing, and a recovery could remain
        // visually stale until the user switched panels and rebuilt the View.
        updateBackendLinkIndicator()
        if (!ready) {
            OpenLessProcessRestartStats(this, "heartbeat").recordStart()
            ensureBackendReady()
        } else {
            refreshAsrRoute()
        }
    }

    /**
     * Ready/recording/processing take priority (mirrors the overlay's own
     * state machine) — the heartbeat's own reading (backendLinkHealthy)
     * only shows through while otherwise idle, as a distinct color rather
     * than silently agreeing with "ready". Not gated on an actual
     * connectivity check (that would need a new ACCESS_NETWORK_STATE
     * permission the manifest doesn't declare yet): isBackendReady()
     * false is already the same signal "mictap" reacts to, and is directly
     * what the user described as the link being "disconnected".
     */
    internal fun updateBackendLinkIndicator(): Unit = with(service) {
        val armedAccent = armedAccentColor()
        val color = when {
            // Matches VoiceButton's own waveform/dots color for each armed
            // gesture exactly (armedModeColor()) — the breathing dot and
            // the mic animation should never disagree about which mode a
            // dictation is currently armed for, recording or thinking.
            (dictation.recording || dictation.processing || dictation.cloudNoteSubmitting) && armedAccent != null -> armedAccent
            dictation.recording -> LINK_COLOR_RECORDING
            dictation.processing -> LINK_COLOR_PROCESSING
            !backendLinkHealthy -> LINK_COLOR_ISSUE
            asrRoute == "localRaw" || (asrRoute == "local" && !networkAvailable) -> LINK_COLOR_READY_LOCAL_RAW
            asrRoute == "local" -> LINK_COLOR_READY_LOCAL
            asrRoute == "unavailable" -> LINK_COLOR_ISSUE
            else -> linkReadyColor
        }
        (backendLinkIndicator?.background as? GradientDrawable)?.apply {
            setColor(color)
            // The light-white dot would vanish on the light keyboard without an edge.
            if (color == LINK_COLOR_READY_LOCAL_RAW) setStroke(dp(1), Color.rgb(148, 163, 184)) else setStroke(0, Color.TRANSPARENT)
        }
        val ready = color == linkReadyColor || color == LINK_COLOR_READY_LOCAL || color == LINK_COLOR_READY_LOCAL_RAW
        backendLinkPulseAnimator?.duration =
            if (ready) BACKEND_LINK_READY_PULSE_DURATION_MS else BACKEND_LINK_PULSE_DURATION_MS
    }

    /**
     * Asks the backend whether the next dictation runs locally and repaints
     * the dot. The call reads the credential store, so it runs on its own
     * thread; overlapping requests (heartbeat plus a keyboard show) collapse
     * into one.
     */
    internal fun refreshAsrRoute(): Unit = with(service) {
        if (!asrRouteRefreshing.compareAndSet(false, true)) return
        Thread {
            val route = runCatching { OpenLessNative.nativeAsrRoute() }.getOrNull() ?: "unavailable"
            val online = hasValidatedNetwork()
            backendHeartbeatHandler.post {
                asrRouteRefreshing.set(false)
                if (route != asrRoute || online != networkAvailable) {
                    asrRoute = route
                    networkAvailable = online
                    updateBackendLinkIndicator()
                }
            }
        }.apply { name = "openless-asr-route" }.start()
    }

    /** Whether the active network reaches the internet — polish needs it; local recognition doesn't. */
    private fun hasValidatedNetwork(): Boolean = runCatching {
        val connectivity = service.getSystemService(android.net.ConnectivityManager::class.java) ?: return@runCatching true
        val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return@runCatching false
        capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(true)

    // Guards scheduleBackendReadyRecheck() so a second mic tap while a
    // recheck loop is already running doesn't stack a duplicate one.
    private var awaitingBackendReadyRecheck = false

    // elapsedRealtime() at the moment "not ready" was first detected, so the
    // eventual recovery (or timeout) log can report how long it actually took.
    private var backendRecheckStartedAtMs = 0L

    /**
     * Polls isBackendReady() roughly once a second after showing the
     * "service not ready" warning, since nothing else pushes a "the
     * backend just finished warming up" event into this service — without
     * this, the warning stayed stuck until some unrelated action (another
     * mic tap, switching panels) happened to rebuild/reset it, even though
     * the backend may have become ready seconds earlier in the background.
     * Capped at ~60s of retries rather than polling forever if the backend
     * genuinely never recovers. Raised from an earlier 20s cap after a real
     * device recovery was observed taking ~31s (a double cold-start: the
     * warmup Activity got destroyed once mid-warmup, then succeeded on a
     * second attempt), which exceeded that cap and left the warning stuck.
     */
    internal fun scheduleBackendReadyRecheck(attempt: Int = 0): Unit = with(service) {
        if (attempt == 0) {
            if (awaitingBackendReadyRecheck) return
            awaitingBackendReadyRecheck = true
        }
        if (isBackendReady()) {
            awaitingBackendReadyRecheck = false
            val elapsedMs = android.os.SystemClock.elapsedRealtime() - backendRecheckStartedAtMs
            android.util.Log.i("OpenLessImeService", "backend recovered after ${elapsedMs}ms (attempt=$attempt)")
            dictation.voiceLinkWarningText = null
            setState(VoicePhase.IDLE, ui("点击开始说话", "Tap to speak"))
            return
        }
        if (attempt >= 60) {
            awaitingBackendReadyRecheck = false
            val elapsedMs = android.os.SystemClock.elapsedRealtime() - backendRecheckStartedAtMs
            android.util.Log.w("OpenLessImeService", "backend still not ready after ${elapsedMs}ms; giving up recheck loop")
            return
        }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            scheduleBackendReadyRecheck(attempt + 1)
        }, 1000L)
    }

    internal fun startRuntimeService(): Unit = with(service) {
        try {
            OpenLessRuntimeService.setImeRequested(this, true)
            ensureBackendReady()
        } catch (error: Throwable) {
            android.util.Log.w("OpenLessImeService", "failed to start IME runtime service", error)
        }
    }

    internal fun stopRuntimeService(): Unit = with(service) {
        OpenLessRuntimeService.setImeRequested(this, false)
    }

    companion object {
        private const val BACKEND_HEARTBEAT_INTERVAL_MS = 6000L
        // Same hue family as OpenLessOverlayService's OverlayVisualState
        // (recording/processing), plus a light-green "ready" and an amber
        // "link issue" that overlay doesn't have.
        private val LINK_COLOR_READY = Color.rgb(134, 239, 172)
        // Ready, and the next dictation runs on the local model (asrRoute).
        private val LINK_COLOR_READY_LOCAL = Color.rgb(21, 128, 61)
        // Ready, local model and raw output: no usable polish channel or no network.
        private val LINK_COLOR_READY_LOCAL_RAW = Color.rgb(241, 245, 249)
        private val LINK_COLOR_RECORDING = Color.rgb(244, 63, 94)
        private val LINK_COLOR_PROCESSING = Color.rgb(56, 189, 248)
        private val LINK_COLOR_ISSUE = Color.rgb(250, 204, 21)
        // Ready is the state the indicator sits in almost all the time, so
        // its pulse is slower/gentler ("breathing") than the other, more
        // urgent states — which keep the original brisker cadence.
        private const val BACKEND_LINK_PULSE_DURATION_MS = 900L
        private const val BACKEND_LINK_READY_PULSE_DURATION_MS = 1800L

        @Volatile
        internal var lastHeartbeatElapsedRealtime = 0L
        @Volatile
        internal var lastHeartbeatReady: Boolean? = null

    }
}
