package com.openless.app

import android.Manifest
import android.content.Context
import android.content.res.Configuration
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import kotlin.math.roundToInt
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.icu.text.Transliterator
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/** Minimal system IME surface. Voice transport is intentionally added in a later phase. */
class OpenLessImeService : InputMethodService(), OpenLessOverlayBridge.OverlayStateListener {
    internal enum class InputMode { VOICE, STROKE, CLIPBOARD, ENGLISH }
    internal enum class ShiftState { OFF, SHIFT_ONCE, CAPS_LOCK }
    // Mirrors iOS's own ABC/123/#+= three-layer model exactly (see
    // latinPanel.buildKeyboardView()) instead of the old two-state symbolMode boolean,
    // which only ever had room for one merged symbol page.
    internal enum class EnglishLayer { LETTERS, NUMBERS, SYMBOLS }
    // The English QWERTY panel's letter-input semantics — ENGLISH commits
    // each letter immediately (see commitEnglishChar()), PINYIN instead
    // routes letters into RimePinyinController's own encoding buffer and
    // only ever commits a chosen candidate. Long-press space toggles this
    // (see latinPanel.buildKeyboardView()'s spaceButton); the panel/View tree itself
    // is never rebuilt into a second layout for PINYIN — see
    // docs/pinyin-lite/phase-0-audit.md section 7.
    internal enum class LatinInputMode {
        ENGLISH,
        PINYIN;

        fun toggled(): LatinInputMode = if (this == ENGLISH) PINYIN else ENGLISH
    }

    private var lastCancelledImeRequest = 0L
    private var imeRequestId = 0L
    private var imeSessionId: String? = null
    internal var pendingCloudArm = false
    private var pendingImeStop = false
    private var cloudNoteDestination: Pair<String, String>? = null

    private fun sendImeCommand(action: String, cursorContext: AndroidCursorContext? = null): Boolean = try {
        val request = org.json.JSONObject().apply {
            put("action", action)
            put("requestId", imeRequestId)
            imeSessionId?.let { put("sessionId", it) }
            put("raw", rawModeArmed)
            put("quickNote", quickNoteArmed)
            put("cloud", cloudNoteArmed)
            // Core builds the prompt envelope; only the session's "start" carries the snapshot.
            if (action == "start" && cursorContext != null) {
                cursorContext.packageName?.let { put("frontApp", it) }
                put("cursorBefore", cursorContext.before)
                put("cursorAfter", cursorContext.after)
            }
        }
        val response = org.json.JSONObject(OpenLessNative.nativeImeCommand(request.toString()))
        check(response.optBoolean("ok")) { response.optString("error", "IME command failed") }
        true
    } catch (_: Throwable) {
        setState(VoicePhase.ERROR, ui("语音操作失败，请重试", "Voice operation failed; please retry"))
        false
    }

    /** Snapshot of the text around the caret for this recording; must run when recording starts, never at stop. Logs metadata only. */
    private fun captureCursorContext(): AndroidCursorContext? {
        if (!OpenLessAndroidPreferences.cursorContextEnabled(this)) return null
        val started = android.os.SystemClock.elapsedRealtime()
        val editor = currentInputEditorInfo
        val connection = currentInputConnection
        val captured = if (editor == null || connection == null) null else ImePrivacyPolicy.captureCursorContext(
            enabled = true, inputType = editor.inputType, imeOptions = editor.imeOptions, packageName = editor.packageName,
            readBefore = { connection.getTextBeforeCursor(it, 0) }, readAfter = { connection.getTextAfterCursor(it, 0) })
        android.util.Log.i("OpenLessImeService", "cursor-context android status=${if (captured == null) "none" else "ok"} " +
            "source=input_connection before_chars=${captured?.before?.length ?: 0} after_chars=${captured?.after?.length ?: 0} " +
            "package=${editor?.packageName} elapsed_ms=${android.os.SystemClock.elapsedRealtime() - started}")
        return captured
    }

    private fun cancelImeSession() {
        if (imeRequestId != 0L) { lastCancelledImeRequest = imeRequestId; sendImeCommand("cancel") }
        imeRequestId = 0L
        imeSessionId = null
        pendingImeStop = false
        cloudNoteDestination = null
        pendingCloudArm = false
        cloudNoteSubmitting = false
    }

    private fun stopImeSession() {
        if (imeSessionId == null) pendingImeStop = true
        else if (!sendImeCommand("stop")) { recording = false; processing = false }
    }

    private fun onImeSessionEvent(json: String) {
        val event = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return
        if (event.optLong("requestId") != imeRequestId || imeRequestId == 0L) {
            if (event.optLong("requestId") == lastCancelledImeRequest && event.optString("error") == "Persistence") {
                OpenLessNativeNotice.makeText(this, ui("录音清理失败，重新打开应用后重试", "Recording cleanup failed; reopen the app to retry"), Toast.LENGTH_LONG).show()
            }
            return
        }
        when (event.optString("kind")) {
            "started" -> {
                imeSessionId = event.getString("sessionId")
                if (pendingCloudArm) { pendingCloudArm = false; cloudNoteArmed = true }
                if (cloudNoteArmed && !sendImeCommand("cloud")) { cancelImeSession(); return }
                if (pendingImeStop) { pendingImeStop = false; stopImeSession() }
            }
            "completed" -> {
                if (event.optString("sessionId") != imeSessionId) return
                val destination = cloudNoteDestination
                val reviewCloudNote = cloudNoteReviewArmed
                imeSessionId = null
                recording = false
                processing = false
                cloudNoteArmed = false
                if (event.optBoolean("cloud")) {
                    if (reviewCloudNote) openCloudNoteDraft(event.optString("text"), destination)
                    else submitCloudNoteText(event.optString("text"), destination, imeRequestId)
                }
                else if (event.optBoolean("quickNote")) setState(VoicePhase.DONE, ui("笔记已记录", "Note saved"))
                else commitImeText(event.optString("text"))
            }
            "error" -> {
                recording = false
                processing = false
                imeSessionId = null
                pendingImeStop = false
                pendingCloudArm = false
                setState(VoicePhase.ERROR, ui("听写失败，请重试", "Dictation failed; please retry"))
            }
        }
    }

    /**
     * [LOCAL-ONLY] Editor session token: bumped whenever the target field
     * changes (onStartInput) or goes away (onFinishInput -> invalidateSession).
     * Anything that finishes later than it started checks it, or a finer
     * token of its own, before touching the field or the panel:
     *  - dictation events / cloud-note submit: imeRequestId (the session is
     *    cancelled on every field change, so its result is dropped);
     *  - draft bar callbacks: draftToken;
     *  - English candidate queries: LatinPanel's query epoch (bumped by
     *    resetComposition()); Rime: RimePinyinController's generation;
     *  - delayed UI work: postInSession(), cancelled in onFinishInput;
     *  - key repeat / long press: the press's own session (keyboardKey()).
     */
    private var sessionEpoch = 0L
    private val sessionHandler = Handler(Looper.getMainLooper())

    /** Runs [block] after [delayMs] unless the editor session changed first (see [sessionEpoch]). */
    private fun postInSession(delayMs: Long, block: () -> Unit) {
        val epoch = sessionEpoch
        sessionHandler.postDelayed({ if (epoch == sessionEpoch) block() }, delayMs)
    }
    // Guards the delayed "settle back to Tap to speak" callback — see
    // scheduleRevertToIdle().
    private var statusRevertToken = 0L
    internal var recording = false
    internal var processing = false
    // Armed by the mic button's swipe-up gesture while recording is still
    // in progress (see onCreateInputView()'s voice-panel branch) — recording
    // itself keeps going, this only changes what happens once it eventually
    // stops (skip the LLM polish step). Reset whenever a fresh recording
    // starts or is cancelled, so it never leaks into a later utterance.
    internal var rawModeArmed = false
        set(value) {
            if (value) pendingCloudArm = false
            if (value && cloudNoteArmed) { cloudNoteArmed = false; if (cloudNoteArmed) return }
            field = value
            // The RAW gesture changes the mode while the recording prompt is
            // already visible. Re-render immediately in both directions so
            // yellow cannot leak into the next normal session.
            renderVoice()
        }
    // Armed by the mic button's swipe-left gesture while recording is still
    // in progress, or set directly by its idle-swipe-left start — mirrors
    // rawModeArmed exactly (see that field's own doc comment), except the
    // eventual stop calls nativeStopDictationAsQuickNote() instead of the
    // normal/raw stop: the dictation ends, gets archived as a standalone
    // note, and is never inserted into the input field (see
    // quickNoteDictation()).
    internal var quickNoteArmed = false
        set(value) {
            if (value) pendingCloudArm = false
            if (value && cloudNoteArmed) { cloudNoteArmed = false; if (cloudNoteArmed) return }
            field = value
            renderVoice()
        }
    // The Core session owns retention; this field only displays the accepted destination.
    internal var cloudNoteArmed = false
        set(value) {
            if (!value) {
                pendingCloudArm = false
                cloudNoteReviewArmed = false
            }
            if (value && imeRequestId != 0L && imeSessionId == null) {
                pendingCloudArm = true
                updateStatus(ui("正在准备云笔记", "Preparing cloud note"))
                return
            }
            if (field == value) return
            val previous = field
            field = value
            if (imeSessionId != null && !sendImeCommand("cloud")) { field = previous; return }
            if (value) {
                rawModeArmed = false
                quickNoteArmed = false
                val prefs = getSharedPreferences("openless_ime_ui", MODE_PRIVATE)
                cloudNoteDestination = (prefs.getString("key_cloud_note_webhook_url", "") ?: "").trim() to
                    (prefs.getString("key_cloud_note_webhook_token", "") ?: "").trim()
            }
            renderVoice()
        }
    // Set by a swipe up on the mic while a Cloud notes recording is in
    // progress, which also ends that recording: the recognized text then
    // opens in the draft bar for editing (see openCloudNoteDraft()) instead
    // of going straight to the webhook, as it does after a plain tap.
    // Only ever true alongside cloudNoteArmed, whose setter clears it.
    internal var cloudNoteReviewArmed = false
    // The webhook POST that follows a Cloud notes dictation (see
    // submitCloudNoteText()). cloudNoteArmed is already back to false by
    // then — the Core session it mirrors has completed — so this is what
    // keeps the red accent up until the submit itself finishes. Display
    // only: unlike `processing`, it never blocks a new mic tap.
    private var cloudNoteSubmitting = false

    /** Accent of whichever gesture mode is armed — orange for Raw, green for Quick notes, red for Cloud notes (including its submit step) — or null for an ordinary dictation. Single source of truth for the status line, the hint row and the link indicator, so they can never disagree on which mode currently owns the color. */
    private fun armedAccentColor(): Int? = when {
        rawModeArmed -> LINK_COLOR_RECORDING_RAW
        quickNoteArmed -> LINK_COLOR_QUICK_NOTE
        cloudNoteArmed || cloudNoteSubmitting -> LINK_COLOR_CLOUD_NOTE
        else -> null
    }

    /** True from the start of a recording through the "thinking" step that follows it — the span an armed mode keeps its accent for. */
    private fun dictationInProgress(): Boolean = state.inProgress

    /** Status text color while a recording or thinking prompt is showing — the armed mode's accent, normal otherwise. */
    private fun recordingAccentColor(): Int =
        if (dictationInProgress()) armedAccentColor() ?: statusNormalColor else statusNormalColor
    internal var inputMode = InputMode.VOICE
    internal var traditionalOutput = false
    private var state = VoicePhase.IDLE
    internal var currentMessage = "点击开始说话"
    internal var statusNormalColor = Color.GRAY
    // Single shared top-level preview bubble for every key across the
    // English and stroke keyboards (see wrapWithKeyPreviewOverlay()) — reset
    // on every panel rebuild since it lives inside that panel's own root
    // View tree, same lifecycle as voiceButton/status below. Null in panels
    // that never show a key preview (voice, clipboard, edit); callers use
    // the safe-call operator so that's a no-op rather than a crash.
    internal var keyPreviewOverlay: KeyPreviewOverlay? = null
    // Last height_dp:raise_dp baked into the cached input view — compared in
    // onStartInputView so leaving keyboard settings and refocusing rebuilds
    // when the footprint prefs changed.
    private var appliedKeyboardFootprintKey: String? = null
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
    private var recordingStartedAtMs = 0L
    private var maxObservedLevelThisSession = 0f
    // The exact text this dictation session committed, so the undo/redo
    // toggle can remove/restore precisely that span rather than guessing.
    private var lastDictationText: String? = null
    private var lastDictationEpoch: Long = -1
    private var dictationTextUndone = false
    internal var englishUi = false
    private val simplifiedToTraditional by lazy { Transliterator.getInstance("Hans-Hant") }
    // Packaged as an asset (not a drawable resource) so it survives the
    // gen/android scaffolding copy step the same way the stroke dictionaries do.
    private val brandLogoBitmap: android.graphics.Bitmap? by lazy {
        try {
            assets.open("openless_wordmark.png").use { android.graphics.BitmapFactory.decodeStream(it) }
        } catch (error: Exception) {
            android.util.Log.w("OpenLessIme", "failed to load brand logo asset", error)
            null
        }
    }
    // Owns everything specific to the stroke panel — encode entry, the
    // 字候选/联想候选 pipeline, and the number/symbol sub-panel — split out of
    // this class into its own file; see StrokeInputController's own doc
    // comment for the shared-vs-owned boundary.
    internal val strokeController by lazy { StrokeInputController(this) }
    // [LOCAL-ONLY] Panel builders split out by panel (same pattern as StrokeInputController).
    internal val latinPanel by lazy { LatinPanel(this) }
    internal val clipboardPanel by lazy { ClipboardPanel(this) }
    internal val voicePanel by lazy { VoicePanel(this) }

    // Single source of truth for the encode row's blue text, reused as-is
    // (not a new similar blue) for the selected/first candidate. A property,
    // not a val, since it must track the live system theme, not whatever it
    // resolved to when the service was first created.
    internal val strokeEncodeAccentColor: Int
        get() = palette.encode

    /** [LOCAL-ONLY] The keyboard skin picked in keyboard settings; re-read on every panel build. */
    internal val skin: ImeSkin
        get() = ImeSkin.current(this)

    /** The current skin's colors for the current theme. */
    internal val palette: ImePalette
        get() = skin.palette(isDarkTheme)

    /**
     * True when the keyboard should render its dark palette — follows the
     * OpenLess app's OWN Settings > Appearance choice (mirrored into
     * `openless_ime_ui`'s "theme_mode" by OpenLessApplication's WebView
     * poll), not the raw OS dark-mode setting. Falls back to the OS setting
     * only if the app's WebView has never resolved a theme yet (fresh
     * install before Settings was opened once) — the app's own default
     * preference is itself "system", so this fallback agrees with it.
     * Re-read on every call, never cached, so a change is picked up on the
     * next panel rebuild.
     */
    internal val isDarkTheme: Boolean
        get() {
            val mirrored = getSharedPreferences("openless_ime_ui", MODE_PRIVATE).getString("theme_mode", null)
            return when (mirrored) {
                "light" -> false
                "dark" -> true
                else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_NO
            }
        }

    /**
     * [LOCAL-ONLY] True when the skin's panel is dark. Same as [isDarkTheme]
     * for every skin except a dark-panel palette used in the light theme
     * (Classic Cherry's retro trial), where text on the panel must stay light.
     */
    internal val darkPanel: Boolean
        get() = palette.darkPanel

    /** Picks `dark` or `light` for colors drawn on the panel — the one place every themed color in this file goes through. */
    internal fun tone(dark: Int, light: Int): Int = if (darkPanel) dark else light

    /**
     * [LOCAL-ONLY] Like [tone], but for colors drawn ON a key: follows how dark
     * the skin's keys are, not the theme (Cherry Retro has light keys on a
     * dark panel). Same answer as [tone] for every skin with dark keys in dark theme.
     */
    internal val darkKeys: Boolean
        get() = palette.darkKeys

    internal fun keyTone(dark: Int, light: Int): Int = if (darkKeys) dark else light

    /** Secondary characters on keys (swipe-up symbols, the inactive half of 拼音/EN). */
    internal val hintColor: Int
        get() = palette.hint ?: tone(Color.rgb(150, 150, 150), Color.rgb(140, 140, 145))

    /** Text and icons drawn on the panel itself, not on a key. */
    internal val panelTextColor: Int
        get() = palette.panelText ?: palette.keyText

    /** Flat surfaces off the key grid (popups, the stroke code card, round editor buttons). */
    internal fun surfaceColor(dark: Int, light: Int): Int = palette.surface ?: tone(dark, light)

    /** [LOCAL-ONLY] Function keys (shift, 123, language, symbol, side rails); the ordinary key color unless the palette sets one. */
    internal val functionKeyColor: Int
        get() = palette.functionKey ?: palette.key

    /**
     * One styling for every action key (backspace, Return, clear, panel switches):
     * the accent face with white text, set together so no red key gets dark text.
     */
    internal fun styleActionKey(view: TextView, radius: Int = dp(5)) {
        view.background = roundedButton(actionKeyColor, radius)
        view.setTextColor(actionTextColor)
    }

    /** [LOCAL-ONLY] Action keys' face: the accent unless the palette sets its own. */
    internal val actionKeyColor: Int
        get() = palette.actionKey ?: palette.accent

    /** [LOCAL-ONLY] Text/icons on the accent (action) face; white unless the palette sets it. */
    internal val actionTextColor: Int
        get() = palette.actionText ?: Color.WHITE

    /** [LOCAL-ONLY] The status dot's "ready" green for the current palette. */
    private val linkReadyColor: Int
        get() = palette.statusReady ?: LINK_COLOR_READY

    /** Hairline between parts of one key surface (the stroke punctuation rail). */
    internal fun keySeparatorColor(dark: Int, light: Int): Int =
        palette.keyFace?.let { mixColor(it.bottom, it.edge, 0.5f) } ?: tone(dark, light)
    // Mirrors whatever's currently in strokeCandidates (word/stroke matches
    // or phrase associations) as plain (label, action) pairs, so the "show
    // more" overlay can replay the exact same set without duplicating the
    // stroke-match vs. association branching logic.
    internal var candidateOverlayEntries: List<Pair<String, () -> Unit>> = emptyList()

    internal fun ui(zh: String, en: String) = if (englishUi) en else zh

    internal fun outputScript(text: String): String {
        if (!traditionalOutput) return text
        return runCatching { simplifiedToTraditional.transliterate(text) }.getOrDefault(text)
    }

        // The 5th stroke has no plain-text glyph in the encode preview — it's
    // drawn as the same shape as the "5" key's own icon (an ImageSpan), so
    // the preview and the key read as the same stroke instead of the bare
    // "乙" character.
    internal fun displayStrokeCode(code: String): CharSequence {
        val builder = android.text.SpannableStringBuilder()
        code.forEach { stroke ->
            when (stroke) {
                'h' -> builder.append('一')
                's' -> builder.append('丨')
                'p' -> builder.append('丿')
                'n' -> builder.append('丶')
                'z' -> {
                    val start = builder.length
                    builder.append(' ')
                    builder.setSpan(
                        android.text.style.ImageSpan(strokeFifthGlyphDrawable(), android.text.style.ImageSpan.ALIGN_BASELINE),
                        start,
                        builder.length,
                        android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                }
                '*' -> builder.append('＊')
                else -> builder.append(stroke)
            }
        }
        return builder
    }

    /** Same diagonal-then-horizontal shape as the "5" key's own icon, sized and colored to sit inline in strokePreview's text. */
    private fun strokeFifthGlyphDrawable(): android.graphics.drawable.Drawable {
        val sizePx = (16.5f * resources.displayMetrics.scaledDensity).toInt().coerceAtLeast(dp(14))
        val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = strokeEncodeAccentColor
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = sizePx * 0.09f
        }
        return object : android.graphics.drawable.Drawable() {
            override fun draw(canvas: Canvas) {
                // The path's ink only ever spanned y=[34.67, 68] of its
                // original 100-unit design space (a bare third of the box).
                // Rescaled + repositioned here so the ink fills the box with
                // a small, even margin top and bottom — matching how a
                // plain character glyph (e.g. the "丨" stroke's own) sits
                // within its line — instead of either that ~33%-tall island
                // or (an earlier attempt) flush against the bottom edge with
                // all the blank space pushed to the top.
                val inkTop = 34.67f
                val inkBottom = 68f
                val marginFraction = 0.12f
                val boxHeight = bounds.height().toFloat()
                val unit = (boxHeight * (1f - 2f * marginFraction)) / (inkBottom - inkTop)
                val topPixels = bounds.top + boxHeight * marginFraction
                val cx = bounds.left + bounds.width() / 2f
                val path = Path().apply {
                    moveTo(cx + 1f * unit, topPixels)
                    lineTo(cx - 14f * unit, topPixels + (inkBottom - inkTop) * unit)
                    lineTo(cx + 16f * unit, topPixels + (inkBottom - inkTop) * unit)
                }
                canvas.drawPath(path, glyphPaint)
            }
            override fun setAlpha(alpha: Int) { glyphPaint.alpha = alpha }
            override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { glyphPaint.colorFilter = colorFilter }
            @Deprecated("Deprecated in Java", ReplaceWith("PixelFormat.TRANSLUCENT", "android.graphics.PixelFormat"))
            override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
        }.apply { setBounds(0, 0, sizePx, sizePx) }
    }

    private fun restoreScriptPreference() {
        val preferences = getSharedPreferences("openless_ime_ui", MODE_PRIVATE)
        traditionalOutput = if (preferences.contains("stroke_traditional_output")) {
            preferences.getBoolean("stroke_traditional_output", false)
        } else {
            OpenLessAndroidPreferences.chineseScriptPreference(this) == "traditional"
        }
    }

    internal fun toggleScriptPreference() {
        traditionalOutput = !traditionalOutput
        getSharedPreferences("openless_ime_ui", MODE_PRIVATE).edit()
            .putBoolean("stroke_traditional_output", traditionalOutput)
            .apply()
        refreshInputView()
    }

    private fun restoreInputMode() {
        inputMode = when (getSharedPreferences("openless_ime_ui", MODE_PRIVATE).getString("input_mode", "voice")) {
            "stroke" -> InputMode.STROKE
            "clipboard" -> InputMode.CLIPBOARD
            "english" -> InputMode.ENGLISH
            else -> InputMode.VOICE
        }
    }

    internal fun saveInputMode(mode: InputMode) {
        getSharedPreferences("openless_ime_ui", MODE_PRIVATE).edit()
            .putString("input_mode", mode.name.lowercase())
            .apply()
    }





    internal fun refreshLanguage() {
        val locale = getSharedPreferences("openless_ime_ui", MODE_PRIVATE)
            .getString("locale", null) ?: resources.configuration.locales[0].toLanguageTag()
        englishUi = !locale.startsWith("zh", ignoreCase = true)
    }

    private val clipboardManager by lazy { getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager }
    private val clipboardHistoryListener = android.content.ClipboardManager.OnPrimaryClipChangedListener {
        val text = clipboardManager.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
            ?.coerceToText(this)?.toString()
        if (!text.isNullOrBlank()) {
            OpenLessClipboardHistory.recordCopy(this, text)
        }
    }

    private var learningMigrationComplete = false
    internal fun personalizedLearningAllowed(): Boolean {
        val editor = currentInputEditorInfo ?: return false
        return learningMigrationComplete && ImeLearningPolicy.allowsLearning(editor.inputType, editor.imeOptions)
    }

    override fun onCreate() {
        super.onCreate()
        lastConfiguration = Configuration(resources.configuration)
        learningMigrationComplete = ImeLearningPolicy.migrate(this)
        restoreInputMode()
        restoreScriptPreference()
        latinPanel.restoreLatinInputMode()
        activeInstance = java.lang.ref.WeakReference(this)
        OpenLessOverlayBridge.imeListener = this
        OpenLessOverlayBridge.imeSessionListener = ::onImeSessionEvent
        startRuntimeService()
        // Load the offline stroke dictionary and the (much larger, ~220k-
        // phrase) association dictionary while the IME is idle — the latter
        // used to load lazily on whichever word's commit was the first to
        // ever need an association, which is exactly the moment a user is
        // sitting there waiting for the candidate row to update.
        strokeController.preloadAsync()
        clipboardManager.addPrimaryClipChangedListener(clipboardHistoryListener)
        backendHeartbeatHandler.post(backendHeartbeatRunnable)
    }

    override fun onDestroy() {
        cancelImeSession()
        if (activeInstance?.get() === this) {
            activeInstance = null
        }
        if (OpenLessOverlayBridge.imeListener === this) {
            OpenLessOverlayBridge.imeListener = null
            OpenLessOverlayBridge.imeSessionListener = null
        }
        backendHeartbeatHandler.removeCallbacks(backendHeartbeatRunnable)
        backendLinkPulseAnimator?.cancel()
        clipboardManager.removePrimaryClipChangedListener(clipboardHistoryListener)
        stopRuntimeService()
        strokeController.shutdown()
        if (latinPanel.englishCandidateProviderLazy.isInitialized()) latinPanel.englishCandidateProviderLazy.value.shutdown()
        latinPanel.rimePinyinController.shutdown()
        // Marks this as a clean end-of-session for
        // OpenLessApplication.recordUncleanShutdownIfAny() — an abrupt
        // process kill (native crash, OOM) never reaches this line, which
        // is exactly the "unclean" case that helper is trying to detect.
        getSharedPreferences("openless_runtime", MODE_PRIVATE).edit().putBoolean("session_alive", false).apply()
        super.onDestroy()
    }

    // Panel content height comes from keyboard settings (stretch); optional
    // raise adds empty space below so the whole keyboard sits higher without
    // stretching keys. Keep Android's fullscreen-extract heuristic off.
    override fun onEvaluateFullscreenMode(): Boolean = false

    // [LOCAL-ONLY] Last configuration seen, to tell a light/dark-only change apart.
    private var lastConfiguration: Configuration? = null

    /**
     * [LOCAL-ONLY] A system light/dark switch alone is handled here instead of
     * by InputMethodService's resetStateForNewConfiguration(), which finishes
     * the input session (onFinishInput: composing pinyin/stroke code,
     * candidates and the dictation draft would be lost) and rebuilds
     * everything. Instead the same panel is rebuilt in place with the new
     * palette: all input state lives in the service and its panel
     * controllers, not in the views, and the geometry is identical in both
     * modes, so nothing moves. Any other change (rotation, font scale,
     * locale…) still goes through the framework.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        val previous = lastConfiguration
        lastConfiguration = Configuration(newConfig)
        val nightChanged = previous != null &&
            ((previous.uiMode xor newConfig.uiMode) and Configuration.UI_MODE_NIGHT_MASK) != 0
        if (nightChanged && previous!!.diff(newConfig) == ActivityInfo.CONFIG_UI_MODE) {
            // Hidden: the footprint key (which includes the theme) rebuilds on next show.
            if (isInputViewShown) refreshInputView()
            return
        }
        super.onConfigurationChanged(newConfig)
    }

    /** Key-panel height in px (prefs `keyboard_height_dp`, default 300). */
    internal fun keyboardPanelHeightPx(): Int = panelHeightPx(this)

    internal fun keyboardPanelHeightDp(): Int = panelHeightDp(this)

    /** Empty space below the key panel that lifts keys (prefs `keyboard_raise_dp`). */
    internal fun keyboardRaiseHeightPx(): Int = raiseHeightPx(this)

    /**
     * Appends a bottom spacer so the key panel sits higher on screen.
     * Always wraps (raise may be 0) so later pref changes can grow the
     * spacer without rebuilding the whole IME view tree.
     */
    private fun applyKeyboardRaise(content: View): View {
        val panelPx = keyboardPanelHeightPx()
        val raisePx = keyboardRaiseHeightPx()
        return RaisedKeyboardHost(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                panelPx + raisePx,
            )
            addView(
                content,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, panelPx),
            )
            addView(
                View(this@OpenLessImeService).apply {
                    setBackgroundColor(palette.panel)
                    visibility = if (raisePx > 0) View.VISIBLE else View.GONE
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, raisePx),
            )
        }
    }

    override fun onCreateInputView(): View {
        refreshLanguage()
        startRuntimeService()
        val content = when {
            inputMode == InputMode.ENGLISH -> wrapWithKeyPreviewOverlay(latinPanel.buildKeyboardView())
            inputMode == InputMode.STROKE -> wrapWithKeyPreviewOverlay(
                if (strokeController.strokeNumberMode) strokeController.buildStrokeNumberView()
                else strokeController.buildStrokeView(),
            )
            inputMode == InputMode.CLIPBOARD ->
                if (clipboardPanel.clipboardHistoryMode) clipboardPanel.buildClipboardHistoryView() else clipboardPanel.buildClipboardView()
            else -> voicePanel.buildVoiceInputView()
        }
        val view = applyKeyboardRaise(content)
        appliedKeyboardFootprintKey = keyboardFootprintKey()
        return wrapWithDraftBar(view)
    }

    internal fun buildVoiceHeader(): LinearLayout {
        val header = LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        header.addView(buildBrandView(), LinearLayout.LayoutParams(0, dp(38), 1f))
        header.addView(buildModeToggle(), LinearLayout.LayoutParams(dp(240), dp(38)))
        return header
    }

    internal fun refreshInputView() {
        setInputView(onCreateInputView())
    }

    /**
     * Same as refreshInputView(), but slides the freshly built panel's
     * content in from the side matching [slideDirection] (+1 = from the
     * right, -1 = from the left) — used for swipe-triggered mode switches
     * and toggle-segment taps so the transition reads as a continuation of
     * the gesture, not an instant swap. Only the content BELOW the header
     * slides; the header itself (every panel builder addView()'s it first,
     * so it's always childAt(0) — Logo, mode toggle, backend-link
     * indicator) stays anchored in place across the transition instead of
     * sliding off and back with the rest, which previously read as the
     * Logo "jumping" on every switch. The starting offset uses the screen
     * width rather than each child's own (not yet measured at this point)
     * width.
     */
    private fun refreshInputView(slideDirection: Int) {
        val newView = onCreateInputView()
        setInputView(newView)
        val offset = resources.displayMetrics.widthPixels.toFloat() * slideDirection
        // RaisedKeyboardHost wraps [panel, raiseSpacer] — slide the panel's
        // own children (skip header at 0), not the raise spacer. The draft
        // bar sits above that host and stays put as well.
        val keyboard = (newView as? DraftHost)?.keyboard ?: newView
        val container = when (keyboard) {
            is RaisedKeyboardHost -> keyboard.getChildAt(0) as? ViewGroup
            is ViewGroup -> keyboard
            else -> null
        } ?: return
        for (index in 1 until container.childCount) {
            val child = container.getChildAt(index)
            child.translationX = offset
            child.animate()
                .translationX(0f)
                .setDuration(180L)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()
        }
    }

    internal fun buildDivider(): View = View(this).apply { setBackgroundColor(palette.divider) }

    // Tapping a toggle segment now slides the panel the same way a
    // left/right swipe does (same refreshInputView(slideDirection)
    // mechanics) — direction follows the segments' own left-to-right
    // InputMode.entries order (see ModeToggle.onDraw()), so tapping a
    // segment to the right slides in from the right, matching what a
    // swipe in that direction would already do. Tapping the
    // already-selected segment has no direction to slide from.
    internal fun buildModeToggle(): View = ModeToggle(this, inputMode, darkPanel, palette) { selected ->
        val direction = when {
            selected.ordinal > inputMode.ordinal -> 1
            selected.ordinal < inputMode.ordinal -> -1
            else -> null
        }
        selectInputMode(selected, slideDirection = direction)
    }

    /**
     * White-on-transparent wordmark used in every panel header, replacing
     * the old text label, plus the backend-link status dot right after it.
     * A plain horizontal LinearLayout (not a FrameLayout) so the dot just
     * lands after the logo/text in sequence with a fixed gap, regardless of
     * which of the two logo/text branches below actually renders — the
     * existing call sites all pass their own LinearLayout.LayoutParams for
     * this whole row.
     */
    internal fun buildBrandView(): View {
        val bitmap = brandLogoBitmap
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            isClickable = true
            contentDescription = ui("打开 OpenLess 设置", "Open OpenLess settings")
            setOnClickListener { openSettings() }
            // Long-press opens a full-screen native settings window for
            // keyboard-only preferences (starting with vibration) that don't
            // need the full OpenLess app — separate from the short-tap,
            // which still opens the main app's own settings.
            setOnLongClickListener {
                openKeyboardSettings()
                true
            }
        }
        if (bitmap != null) {
            // Half the wordmark's previous rendered size — at full size it
            // crowded the header row next to the mode toggle/close button.
            val heightPx = dp(19)
            val widthPx = (heightPx.toFloat() * bitmap.width / bitmap.height).toInt()
            wrapper.addView(android.widget.ImageView(this).apply {
                setImageBitmap(bitmap)
                scaleType = android.widget.ImageView.ScaleType.FIT_XY
                // The wordmark asset is white-on-transparent; on the light
                // theme's light panel that would be invisible, so it's
                // recolored dark via a tint rather than shipping a second
                // asset.
                // [LOCAL-ONLY] A palette may set the tint itself (dark on light, light on dark).
                val logoTint = palette.logoTint ?: if (!darkPanel) Color.rgb(30, 30, 34) else null
                if (logoTint != null) {
                    colorFilter = android.graphics.PorterDuffColorFilter(logoTint, android.graphics.PorterDuff.Mode.SRC_IN)
                }
            }, LinearLayout.LayoutParams(widthPx, heightPx))
        } else {
            wrapper.addView(TextView(this).apply {
                text = "OpenLess"
                textSize = 18f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(tone(Color.WHITE, Color.rgb(30, 30, 34)))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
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
        wrapper.addView(
            backendLinkIndicator,
            LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginStart = dp(5) },
        )
        updateBackendLinkIndicator()
        return wrapper
    }

    private fun selectInputMode(selected: InputMode, slideDirection: Int? = null) {
        if (recording || processing) cancelDictation()
        inputMode = selected
        saveInputMode(selected)
        latinPanel.resetForModeSwitch()
        strokeController.resetForModeSwitch()
        clipboardPanel.resetForModeSwitch()
        if (slideDirection != null) refreshInputView(slideDirection) else refreshInputView()
    }

    /**
     * Left/right swipe on any panel steps through the same Voice-Stroke-English
     * order as the toggle switch, clamped at both ends (no wraparound) —
     * swiping left keeps landing on Voice, right keeps landing on English.
     * The new panel slides in from the side matching the ordinal direction
     * (not necessarily the raw finger direction — see SwipeModeContainer).
     */
    internal fun swipeInputMode(direction: Int) {
        val modes = InputMode.entries
        val next = modes[(inputMode.ordinal + direction).coerceIn(0, modes.lastIndex)]
        if (next != inputMode) selectInputMode(next, slideDirection = direction)
    }

    /**
     * English ABC/123/#+= keyboard — key relationships (rows, per-row key
     * count, relative widths, and the 123/ABC/#+= switching logic) follow
     * iOS 17's own English keyboard; colors, key surface, and every other
     * visual detail are OpenLess's existing key styling (roundedButton()/
     * tone()), matching the stroke panel. See EnglishLayer for the ABC/123/
     * #+= state and README's "英文键盘 iOS 17 布局" entry for the full
     * rationale.
     */
    /**
     * Wraps a panel root in a plain FrameLayout with a KeyPreviewOverlay as
     * its second (top-drawn) child, so every key preview bubble in that
     * panel renders above the whole keyboard — unclipped by the panel's own
     * clipChildren/candidate-row/mode-toggle bounds — without taking part in
     * its layout at all. The wrapper takes on the panel's own layoutParams
     * (every panel already sets its own fixed MATCH_PARENT x keyboardPanelHeightPx()) so
     * this changes nothing about the panel's measured size; the panel then
     * fills the wrapper exactly as it used to fill the IME window directly.
     */
    private fun wrapWithKeyPreviewOverlay(content: View): View {
        val host = FrameLayout(this).apply {
            layoutParams = content.layoutParams ?: ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, keyboardPanelHeightPx())
            clipChildren = false
            clipToPadding = false
        }
        host.addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val overlay = KeyPreviewOverlay(this, darkPanel, palette)
        keyPreviewOverlay = overlay
        host.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        return host
    }








    /**
     * The selected/first candidate is marked by color+weight only (the same
     * red as the right-hand action rail's ←/↵/清除/123 keys, bold) — no
     * size, background, border or shadow change, so it can't shift
     * candidate width/spacing or row height. A real else branch (not just
     * skipping the isFirst==false case) matters once populateCandidateRow()
     * can reuse a view that used to be first-candidate for one that isn't.
     */
    internal fun styleCandidateFirstState(view: TextView, isFirst: Boolean) {
        if (isFirst) {
            // Same red as the action rail's own background
            // (Color.rgb(153, 26, 40)), brightened a touch for dark
            // theme only — same hue, just a bit lighter so it reads
            // more clearly against a dark panel; light theme keeps the
            // exact action-rail red.
            view.setTextColor(palette.accentText)
            view.setTypeface(view.typeface, android.graphics.Typeface.BOLD)
        } else {
            view.setTextColor(panelTextColor)
            view.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.NORMAL)
        }
    }

    /**
     * Plain-text candidate item — no independent keycap background, just the
     * label, matching a stroke candidate bar rather than a row of separate
     * buttons. Height always comes from the parent row (MATCH_PARENT) so it
     * can never itself grow the fixed 36dp candidate row.
     */
    internal fun candidateItemView(
        label: String,
        isFirst: Boolean,
        onLongPress: (() -> Unit)? = null,
        action: () -> Unit,
    ): TextView {
        return keyboardKey(label, 1f, action = action, longPressAction = onLongPress).apply {
            // Was 20f/dp(9); briefly tried 17f/dp(12) to fix a clipped-glyph
            // report on a Xiaomi MIUI device (that OEM's default system
            // font renders visibly wider per character than stock Android
            // at the same sp), but 20sp reads noticeably better across
            // devices — settled on keeping the original text size and
            // widening padding a bit instead (dp(9) -> dp(11)), which still
            // gives MIUI's wider glyphs a bit more breathing room without
            // shrinking the text everyone else sees.
            textSize = 20f
            setSingleLine(true)
            maxLines = 1
            background = null
            elevation = 0f
            translationZ = 0f
            // [LOCAL-ONLY] dp(7) (was dp(11)): ~14dp between candidates instead of ~22dp,
            // which spread English words and single characters too far apart.
            setPadding(dp(7), 0, dp(7), 0)
            styleCandidateFirstState(this, isFirst)
        }
    }




    /**
     * "Show more candidates" overlay — a PopupWindow anchored below the
     * candidate row, wrapping the current full candidate/association list
     * (whichever is showing) into a flow of rows. A PopupWindow floats over
     * the existing panel without resizing or displacing it, matching the
     * "must not push the keys below or change the keyboard height" rule.
     */
    internal fun showCandidateOverlay(anchor: View) {
        if (candidateOverlayEntries.isEmpty()) return
        var activePopup: android.widget.PopupWindow? = null
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        var currentRow: LinearLayout? = null
        var usedWidth = 0
        val maxRowWidth = resources.displayMetrics.widthPixels - dp(32)
        candidateOverlayEntries.forEach { (label, action) ->
            val itemWidth = dp((label.codePointCount(0, label.length) * 24 + 20).coerceAtLeast(52))
            if (currentRow == null || usedWidth + itemWidth > maxRowWidth) {
                currentRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                content.addView(currentRow)
                usedWidth = 0
            }
            currentRow?.addView(
                TextView(this).apply {
                    text = label
                    textSize = 21f
                    setSingleLine(true)
                    gravity = android.view.Gravity.CENTER
                    setTextColor(panelTextColor)
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    setOnClickListener {
                        action()
                        activePopup?.dismiss()
                    }
                },
                LinearLayout.LayoutParams(itemWidth, dp(46)),
            )
            usedWidth += itemWidth
        }
        val scroll = android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val card = LinearLayout(this).apply {
            addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            background = roundedButton(surfaceColor(Color.rgb(45, 45, 45), Color.rgb(238, 238, 241)), dp(8))
        }
        val popup = android.widget.PopupWindow(
            card,
            resources.displayMetrics.widthPixels,
            dp(150),
            true,
        )
        activePopup = popup
        popup.isOutsideTouchable = true
        popup.elevation = dp(8).toFloat()
        popup.showAsDropDown(anchor, -anchor.left, dp(2))
    }

    internal fun keyboardKey(
        label: String,
        weight: Float,
        action: () -> Unit = {},
        repeatOnLongPress: Boolean = false,
        repeatAction: (() -> Unit)? = null,
        swipeUpAction: (() -> Unit)? = null,
        swipePreview: String? = null,
        // A single-shot delayed action, separate from
        // repeatOnLongPress/repeatAction — used by the voice/mic key, whose
        // long-press (switch to Voice mode) needs a longer fuse than the
        // system's fixed ~500ms long-click timeout so a swipe-up gesture
        // that pauses briefly before moving isn't preempted by it (see
        // ACTION_MOVE below, which cancels this the moment the swipe-up
        // threshold is crossed). setOnLongClickListener's timeout isn't
        // adjustable per-view, so this schedules/cancels its own Handler
        // callback instead of relying on it.
        longPressAction: (() -> Unit)? = null,
        longPressDelayMs: Long = 500L,
        microphoneIcon: Boolean = false,
        strokeIconCode: String? = null,
        graphicCode: String? = null,
        graphicActionCode: String? = null,
        // Rotates only the icon drawn inside StrokeActionView's canvas, not
        // the whole button (which would also rotate — and for a non-square
        // cell, distort — its background).
        graphicRotation: Float = 0f,
        // Only meaningful with graphicActionCode: StrokeActionView's icon
        // color. Left null for the always-dark-red action keys (white in
        // both themes, StrokeActionView's own default); the clipboard
        // panel's direction/undo icons — which sit on a normal or rose key,
        // not red — pass the theme-appropriate color explicitly.
        graphicIconColor: Int? = null,
        // [LOCAL-ONLY] Clipboard panel icon (ClipIconKeyView); a non-empty
        // label is drawn as small text under the icon.
        clipIconCode: String? = null,
        // Draws a thin horizontal divider between the two lines of a
        // two-line label (e.g. the clipboard panel's "History"/"Dict"
        // key, which does two unrelated things depending on tap vs.
        // long-press) — a plain '\n' alone read as one cramped label.
        midDivider: Boolean = false,
    ): TextView {
        val keyView = when {
            microphoneIcon -> MicrophoneKeyView(this, darkKeys, palette.iconMuted)
            strokeIconCode != null -> StrokeKeyView(this, strokeIconCode, darkKeys, palette.hint, regularNumber = palette.polish != null, onKeyColor = palette.iconOnKey)
            // [LOCAL-ONLY] Polish: 6–9 in the hint color, 通配/分词/繁/符号 at the 清除 size (17sp).
            graphicCode != null -> if (palette.polish != null) {
                StrokeGlyphView(this, graphicCode, darkKeys, palette.hint, 17f * resources.displayMetrics.scaledDensity)
            } else StrokeGlyphView(this, graphicCode, darkKeys, palette.iconOnKey?.let { palette.hint }, onKeyColor = palette.iconOnKey)
            clipIconCode != null -> ClipIconKeyView(this, clipIconCode, label.takeIf { it.isNotEmpty() }, graphicIconColor ?: palette.keyText, graphicRotation)
            graphicActionCode != null -> if (graphicIconColor != null) {
                StrokeActionView(this, graphicActionCode, graphicRotation, graphicIconColor)
            } else {
                StrokeActionView(this, graphicActionCode, graphicRotation, actionTextColor)
            }
            label == "←" || label == "↵" || label == "⌫" -> ActionSymbolView(this, label, darkKeys)
            label == "⇧" -> ShiftKeyView(this, latinPanel.shiftState, darkKeys, palette.iconOnKey, palette.iconMuted, actionTextColor).also { latinPanel.englishShiftKey = it }
            midDivider -> MidDividerTextView(this, keyTone(Color.rgb(100, 100, 100), Color.rgb(205, 205, 209)))
            else -> TextView(this)
        }
        return keyView.apply {
            text = if (strokeIconCode != null || graphicCode != null || graphicActionCode != null || clipIconCode != null || label == "⇧") {
                ""
            } else if ('\n' in label) {
                android.text.SpannableString(label).apply {
                    setSpan(android.text.style.RelativeSizeSpan(0.55f), 0, 1, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    // [LOCAL-ONLY] Polish: a leading digit (stroke 7–9) in the hint color like 1–6.
                    if (palette.polish != null && label[0].isDigit()) {
                        setSpan(android.text.style.ForegroundColorSpan(hintColor), 0, 1, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
            } else label
            textSize = if (microphoneIcon) 10f else if (strokeIconCode != null) 1f else if (label == "Return") 17f else 22f
            gravity = if (microphoneIcon) android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL else android.view.Gravity.CENTER
            if (microphoneIcon) setPadding(0, dp(2), 0, 0)
            setTextColor(palette.keyText)
            background = roundedButton(palette.key, dp(5))
            // Keep the existing palette and geometry, but give each key a subtle raised surface.
            elevation = dp(skin.keyElevationDp).toFloat()
            translationZ = dp(skin.keyRestZDp).toFloat()
            if (polishPress) attachPolishPress(this)
            contentDescription = label.ifBlank { ui("空格", "Space") }
            // The key's swipe-up action and preview, read back by swipeSpecOf().
            tag = if (swipeUpAction != null && swipePreview != null) Pair(swipeUpAction, swipePreview) else null
            var suppressNextClick = false
            var downY = 0f
            var swipePreviewShown = false
            var swipeCancelled = false
            var trackedView: View = this
            @Suppress("UNCHECKED_CAST")
            fun swipeSpecOf(view: View): Pair<() -> Unit, String>? = view.tag as? Pair<() -> Unit, String>
            setOnClickListener {
                if (suppressNextClick) {
                    suppressNextClick = false
                } else {
                    action()
                }
            }
            // [LOCAL-ONLY] The editor session this press started in: a repeat or
            // long press that fires after the field changed, or after the panel
            // was rebuilt under the finger (no ACTION_CANCEL reaches a detached
            // view), stops instead of acting on the new field.
            var pressEpoch = sessionEpoch
            fun pressStillValid() = keyView.isAttachedToWindow && pressEpoch == sessionEpoch
            val repeatHandler = if (repeatOnLongPress && repeatAction != null) {
                Handler(Looper.getMainLooper())
            } else null
            val repeatRunnable = if (repeatHandler != null && repeatAction != null) {
                object : Runnable {
                    override fun run() {
                        if (!pressStillValid()) return
                        repeatAction.invoke()
                        repeatHandler.postDelayed(this, keyRepeatIntervalMs())
                    }
                }
            } else null
            if (repeatHandler != null && repeatRunnable != null && repeatAction != null) {
                setOnLongClickListener {
                    repeatAction.invoke()
                    repeatHandler.postDelayed(repeatRunnable, keyRepeatIntervalMs())
                    true
                }
            }
            val longPressHandler = if (longPressAction != null) Handler(Looper.getMainLooper()) else null
            var longPressRunnable: Runnable? = null

            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        // An out-of-bounds swipe may not dispatch a click to clear this flag.
                        suppressNextClick = false
                        swipeCancelled = false
                        pressEpoch = sessionEpoch
                        downY = event.y
                        trackedView = view
                        // [LOCAL-ONLY] Polish keys sink at once (pressed state) instead of scaling.
                        if (polishPress) view.isPressed = true else view.animate()
                            .scaleX(0.97f)
                            .scaleY(0.97f)
                            .translationZ(dp(skin.keyPressZDp).toFloat())
                            .alpha(0.90f)
                            .setDuration(65L)
                            .start()
                        performKeyHaptic()
                        if (longPressHandler != null && longPressAction != null) {
                            val runnable = Runnable {
                                if (!pressStillValid()) return@Runnable
                                longPressAction.invoke()
                                suppressNextClick = true
                            }
                            longPressRunnable = runnable
                            longPressHandler.postDelayed(runnable, longPressDelayMs)
                        }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (swipeUpAction != null && swipePreview != null) {
                            if (!swipePreviewShown && downY - event.y >= dp(SWIPE_UP_THRESHOLD_DP)) {
                                // Armed only once the initial swipe-up
                                // actually clears the threshold, not on
                                // every key's plain DOWN (that would also
                                // swallow the panel-switch swipe that
                                // legitimately starts on top of a
                                // non-swiping key) — so dragging across the
                                // grid to retarget isn't stolen by
                                // SwipeModeContainer's own swipe intercept
                                // mid-gesture.
                                view.parent?.requestDisallowInterceptTouchEvent(true)
                                // Cancels the voice/mic key's own delayed
                                // longPressAction (switch to Voice mode) the
                                // moment a swipe-up is recognized — a no-op
                                // for every other key (longPressRunnable is
                                // only ever set when longPressAction != null).
                                longPressRunnable?.let { longPressHandler?.removeCallbacks(it) }
                                swipePreviewShown = true
                                swipeCancelled = false
                            } else if (swipePreviewShown && downY - event.y < dp(SWIPE_UP_THRESHOLD_DP) / 2) {
                                // [LOCAL-ONLY] Sliding back down cancels the swipe:
                                // the bubble goes, and lifting the finger types
                                // the key's own character instead.
                                swipePreviewShown = false
                                swipeCancelled = true
                                keyPreviewOverlay?.hide()
                            }
                            if (swipePreviewShown) {
                                // [LOCAL-ONLY] No sideways retarget: a swipe-up
                                // always commits the pressed key's own symbol.
                                val spec = swipeSpecOf(trackedView)
                                if (spec != null) {
                                    // Pinned to the tracked key's own actual
                                    // on-screen position, a fixed gap above
                                    // it (see KeyPreviewOverlay.showSwipePreview()) —
                                    // not to the finger's current height.
                                    keyPreviewOverlay?.showSwipePreview(spec.second, trackedView)
                                }
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (event.actionMasked == MotionEvent.ACTION_UP && swipePreviewShown) {
                            swipeSpecOf(trackedView)?.first?.invoke()
                            suppressNextClick = true
                        } else if (event.actionMasked == MotionEvent.ACTION_UP && swipeCancelled && !view.isPressed) {
                            // The swipe took the finger off the key, so the
                            // view itself won't click on this UP; still pressed,
                            // it will, and must not click twice.
                            view.performClick()
                        }
                        longPressRunnable?.let { longPressHandler?.removeCallbacks(it) }
                        repeatHandler?.let { handler ->
                            repeatRunnable?.let { handler.removeCallbacks(it) }
                        }
                        if (swipePreviewShown) {
                            keyPreviewOverlay?.hide()
                            swipePreviewShown = false
                        }
                        if (!polishPress) view.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .translationZ(0f)
                            .alpha(1f)
                            .setDuration(90L)
                            .start()
                    }
                }
                false
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(dp(3), dp(3), dp(3), dp(3))
            }
        }
    }

    private fun keyRepeatIntervalMs(): Long {
        return getSharedPreferences("openless_ime_ui", MODE_PRIVATE)
            .getLong("key_haptic_repeat_interval_ms", 60L)
            .coerceIn(30L, 200L)
    }

    internal fun performKeyHaptic() {
        val preferences = getSharedPreferences("openless_ime_ui", MODE_PRIVATE)
        if (!preferences.getBoolean("key_haptic_enabled", true)) return
        val durationMs = preferences.getLong("key_haptic_duration_ms", 12L).coerceIn(1L, 500L)
        val amplitude = preferences.getInt("key_haptic_amplitude", 55).coerceIn(1, 255)
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(durationMs, amplitude))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(durationMs)
            }
        }.onFailure { error ->
            android.util.Log.w("OpenLessImeService", "key haptic failed durationMs=$durationMs amplitude=$amplitude", error)
        }
    }

    // Two short ticks instead of one — used for the mic button's swipe
    // gestures (cancel-recording, arm raw mode) so they read as distinctly
    // different from a plain key press's single tick. The gap between them
    // reuses the same user-configurable repeat interval as key-repeat
    // haptics, since that's already tuned to feel like separate pulses
    // rather than one long buzz.
    internal fun performDoubleKeyHaptic() {
        performKeyHaptic()
        android.os.Handler(Looper.getMainLooper()).postDelayed({ performKeyHaptic() }, keyRepeatIntervalMs())
    }
















    /**
     * Backspace, everywhere it's wired up in this service. deleteSurroundingText()
     * alone only ever removes characters relative to the cursor position — it does
     * not reliably consume an active selection (behavior varies by target app), so
     * when there's a real OS-level selection this commits an empty string instead,
     * which every InputConnection implementation replaces the selection with.
     */
    internal fun deleteBackward() {
        val connection = currentInputConnection ?: return
        val selected = connection.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            connection.commitText("", 1)
        } else {
            connection.deleteSurroundingText(1, 0)
        }
    }

    internal fun sendEnterKey() {
        latinPanel.clearEnglishAutoText()
        if (inputMode == InputMode.ENGLISH && latinPanel.latinInputMode == LatinInputMode.PINYIN &&
            !ImeLearningPolicy.isPassword(currentInputEditorInfo?.inputType ?: 0)) {
            // [LOCAL-ONLY] Enter commits the typed letters, not the first candidate.
            latinPanel.rimePinyinController.commitRawInput({ latinPanel.renderPinyinCandidates(it) }, { sendEditorEnterKey() })
            return
        }
        sendEditorEnterKey()
    }

    private fun sendEditorEnterKey() {
        currentInputConnection?.sendKeyEvent(android.view.KeyEvent(
            android.view.KeyEvent.ACTION_DOWN,
            android.view.KeyEvent.KEYCODE_ENTER,
        ))
        currentInputConnection?.sendKeyEvent(android.view.KeyEvent(
            android.view.KeyEvent.ACTION_UP,
            android.view.KeyEvent.KEYCODE_ENTER,
        ))
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        cancelImeSession()
        closeDraft()
        super.onStartInput(attribute, restarting)
        restoreInputMode()
        restoreScriptPreference()
        latinPanel.restoreLatinInputMode()
        refreshLanguage()
        strokeController.resetForNewInputSession()
        latinPanel.resetForNewInputSession()
        latinPanel.rimePinyinController.setLearningAllowed(personalizedLearningAllowed())
        latinPanel.rimePinyinController.bindCommit { text ->
            if (ImeLearningPolicy.isPassword(currentInputEditorInfo?.inputType ?: 0)) false
            else if (currentInputConnection?.commitText(text, 1) == true) {
                // Typing an offered association out by hand counts as picking it.
                if (personalizedLearningAllowed() && OpenLessAndroidPreferences.strokeUsageEnabled(this)) {
                    strokeController.phraseRepository.recordTypedContinuation(
                        latinPanel.rimePinyinController.associationLearning.advance(latinPanel.rimePinyinController.associationContext(), text),
                    )
                } else {
                    latinPanel.rimePinyinController.associationLearning.reset()
                }
                latinPanel.rimePinyinController.recordCommittedText(text)
                performKeyHaptic()
                true
            } else false
        }
        if (ImeLearningPolicy.isPassword(attribute?.inputType ?: 0)) {
            inputMode = InputMode.ENGLISH
            latinPanel.latinInputMode = LatinInputMode.ENGLISH
        }
        latinPanel.renderEnglishCandidates(emptyList())
        startRuntimeService()
        sessionEpoch++
        recording = false
        processing = false
        // A dictation result belongs to the editor it was typed into; carrying
        // it over to whatever field the user taps next risks an undo/edit
        // silently mangling unrelated text.
        lastDictationText = null
        dictationTextUndone = false
        if (isSensitiveField(attribute)) {
            updateStatus("敏感字段，已禁用听写")
        } else {
            setState(VoicePhase.IDLE, "点击开始说话")
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        // InputMethodService caches onCreateInputView()'s result across hide/
        // show. Keyboard settings write height/raise prefs while that cached
        // view is still the old footprint — rebuild when they diverge so the
        // next focus actually shows what the settings preview promised.
        // A channel may have been turned off in settings since the last show.
        if (isBackendReady()) refreshAsrRoute()
        val key = keyboardFootprintKey()
        val rebuild = appliedKeyboardFootprintKey != key
        latinPanel.updateAutoShift(refresh = false)
        if (rebuild) {
            appliedKeyboardFootprintKey = key
            refreshInputView()
        } else if (inputMode == InputMode.ENGLISH && latinPanel.englishLayer == EnglishLayer.LETTERS) {
            latinPanel.applyShiftState()
        }
    }

    private fun keyboardFootprintKey(): String =
        "${keyboardPanelHeightDp()}:${raiseHeightDp(this)}:$inputMode:${latinPanel.latinInputMode}:${personalizedLearningAllowed()}:${skin.id}:$isDarkTheme"

    override fun onFinishInputView(finishingInput: Boolean) {
        latinPanel.clearEnglishAutoText()
        if (draftEdit != null && (recording || processing)) cancelDictation()
        closeDraft()
        super.onFinishInputView(finishingInput)
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK && draftEdit != null && isInputViewShown) {
            event.startTracking()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK && draftEdit != null && event.isTracking && !event.isCanceled) {
            discardDraft()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onFinishInput() {
        // Delayed work for the field that is going away (see postInSession()).
        sessionHandler.removeCallbacksAndMessages(null)
        latinPanel.resetComposition()
        if (draftEdit != null && (recording || processing)) cancelDictation()
        closeDraft()
        cancelImeSession()
        strokeController.resetForNewInputSession()
        if (recording) {
            cancelImeSession()
        }
        recording = false
        processing = false
        lastDictationText = null
        dictationTextUndone = false
        invalidateSession("输入目标已失效")
        super.onFinishInput()
    }

    /**
     * Hides undo/redo/edit once none of the dictated span is still immediately
     * before the cursor — the host cleared the field, or backspace removed the
     * utterance. A shorter matching prefix keeps the controls (one backspace
     * must not hide them). The undo action itself still refuses to delete
     * unless the full utterance is exactly before the cursor.
     */
    private fun invalidateDictationResultIfTextChanged() {
        val text = lastDictationText ?: return
        if (dictationTextUndone) return
        val connection = currentInputConnection ?: return
        val beforeCursor = connection.getTextBeforeCursor(text.length, 0) ?: return
        if (DictationSpan.hasRemainingPrefix(beforeCursor, text)) return
        lastDictationText = null
        updateDictationResultControls()
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        if (draftEdit == null) latinPanel.invalidateEnglishAutoTextSelection(newSelStart, newSelEnd)
        // Selecting another span must not discard the user's pending undo/redo.
        if (newSelStart < 0 || newSelStart != newSelEnd) return
        invalidateDictationResultIfTextChanged()
        if (newSelStart == 0) clearCandidatesIfFieldEmptied()
        latinPanel.updateAutoShift()
    }

    /**
     * The host cleared the whole field without restarting input — a chat
     * app's send button does exactly this. Associations (and an English word
     * being typed) refer to text that is gone, so they must not linger in the
     * candidate row; the stroke panel also drops a half-typed code and its
     * code row. A pinyin encoding still being composed is left alone.
     */
    private fun clearCandidatesIfFieldEmptied() {
        // Typing goes to the draft box while it is open; the host field being
        // empty says nothing about what the candidate row refers to.
        if (draftEdit != null) return
        val connection = currentInputConnection ?: return
        val before = connection.getTextBeforeCursor(1, 0) ?: return
        val after = connection.getTextAfterCursor(1, 0) ?: return
        if (before.isNotEmpty() || after.isNotEmpty()) return
        strokeController.clearAfterFieldEmptied()
        latinPanel.rimePinyinController.resetAssociationContext()
        if (inputMode != InputMode.ENGLISH) return
        if (latinPanel.latinInputMode == LatinInputMode.PINYIN) {
            if (latinPanel.rimePinyinController.isEmpty()) latinPanel.renderPinyinAssociations(emptyList())
        } else if (latinPanel.englishComposingWord.isNotEmpty()) {
            latinPanel.englishComposingWord.clear()
            latinPanel.updateEnglishCandidates()
        }
    }

    internal fun toggleDictation(initialCloud: Boolean = false) {
        if (processing) return
        if (isSensitiveField(currentInputEditorInfo)) {
            updateStatus("敏感字段，禁止听写")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            updateStatus("请先授予麦克风权限")
            return
        }
        if (recording && quickNoteArmed) {
            quickNoteDictation()
            return
        }
        if (recording) {
            recording = false
            processing = true
            setState(VoicePhase.THINKING, "正在思考")
            stopImeSession()
        } else {
            if (!isBackendReady()) {
                if (!awaitingBackendReadyRecheck) {
                    backendRecheckStartedAtMs = android.os.SystemClock.elapsedRealtime()
                    android.util.Log.w("OpenLessImeService", "backend not ready at mic tap; starting recovery watch")
                    OpenLessProcessRestartStats(this, "mictap").recordStart()
                }
                setState(VoicePhase.ERROR, ui("服务尚未就绪", "Service not ready yet"))
                voiceLinkWarningText = ui("服务尚未就绪，点击重启应用", "Service not ready — tap to restart the app")
                renderVoice()
                ensureBackendReady()
                scheduleBackendReadyRecheck()
                return
            }
            if (draftSubmitting) {
                // A new recording can write into the open draft while the
                // previous Cloud Notes request is still in flight. Its
                // completion must not disable or close this newer draft.
                draftSubmitting = false
                showDraftMessage(ui("新的听写已开始", "New dictation started"), isError = false)
            }
            recording = true
            processing = false
            rawModeArmed = false
            quickNoteArmed = false
            cloudNoteArmed = false
            // The actual start of a new recording attempt — reset the
            // silence watch and fire the start haptic here, not in
            // onCapsuleStateChanged's "recording" branch: that branch only
            // acted when `recording` was still false at the time, but this
            // line already flips it true before the native "recording"
            // callback ever arrives, so both were structurally unreachable
            // on every normal tap-to-start (silently never firing).
            recordingStartedAtMs = android.os.SystemClock.elapsedRealtime()
            maxObservedLevelThisSession = 0f
            voiceLinkWarningText = null
            renderVoice()
            performKeyHaptic()
            // A new utterance makes the previous result's undo/redo/edit
            // controls stale the moment recording starts, not just once the
            // new result replaces them — leaving them up mid-recording risked
            // an undo tap acting on the wrong utterance.
            lastDictationText = null
            setState(VoicePhase.SPEAKING, "再次点击结束 · 下划取消")
            imeRequestId = 0L
            imeSessionId = null
            cloudNoteArmed = initialCloud
            imeRequestId = nextImeRequest.incrementAndGet()
            pendingImeStop = false
            if (!sendImeCommand("start", captureCursorContext())) { recording = false; processing = false }
        }
    }

    internal fun cancelDictation() {
        recording = false
        processing = false
        rawModeArmed = false
        quickNoteArmed = false
        cloudNoteArmed = false
        cloudNoteSubmitting = false
        invalidateSession("已取消")
        cancelImeSession()
    }

    private fun quickNoteDictation() {
        recording = false
        processing = true
        setState(VoicePhase.THINKING, ui("正在保存笔记", "Saving note"))
        stopImeSession()
    }

    // Also requires a registered Activity Context (see
    // OpenLessNative.nativeHasRegisteredActivityContext()'s doc comment),
    // not just a running backend: the Rust backend can stay healthy long
    // after its last Activity is destroyed, but every dictation/waveform
    // status notification silently fails without one — recording would
    // otherwise start with zero visible feedback (no waveform, no red
    // warning, nothing), looking exactly like the mic tap did nothing.
    private fun isBackendReady(): Boolean = try {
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
    private fun runBackendHeartbeatCheck() {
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
    private fun updateBackendLinkIndicator() {
        val armedAccent = armedAccentColor()
        val color = when {
            // Matches VoiceButton's own waveform/dots color for each armed
            // gesture exactly (armedModeColor()) — the breathing dot and
            // the mic animation should never disagree about which mode a
            // dictation is currently armed for, recording or thinking.
            (recording || processing || cloudNoteSubmitting) && armedAccent != null -> armedAccent
            recording -> LINK_COLOR_RECORDING
            processing -> LINK_COLOR_PROCESSING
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
    private fun refreshAsrRoute() {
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
        val connectivity = getSystemService(android.net.ConnectivityManager::class.java) ?: return@runCatching true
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
    private fun scheduleBackendReadyRecheck(attempt: Int = 0) {
        if (attempt == 0) {
            if (awaitingBackendReadyRecheck) return
            awaitingBackendReadyRecheck = true
        }
        if (isBackendReady()) {
            awaitingBackendReadyRecheck = false
            val elapsedMs = android.os.SystemClock.elapsedRealtime() - backendRecheckStartedAtMs
            android.util.Log.i("OpenLessImeService", "backend recovered after ${elapsedMs}ms (attempt=$attempt)")
            voiceLinkWarningText = null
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

    internal fun runNativeAction(action: String, call: () -> Unit) {
        try {
            call()
        } catch (error: Throwable) {
            recording = false
            processing = false
            updateStatus("${action}失败，请打开 OpenLess 后重试")
            android.util.Log.w("OpenLessImeService", "$action native bridge unavailable", error)
        }
    }

    /**
     * `message ?: fallback` only substitutes for a literal null — a native
     * capsule-state event carrying a blank-but-non-null message (empty
     * string, or whitespace) would slip through that check unchanged and
     * land the status line on invisible/blank text, with nothing left to
     * ever correct it (see onCapsuleStateChanged()'s "idle" case, which
     * this guards against overwriting setState()'s own delayed "done" ->
     * "idle" revert with a blank message that then never gets fixed, since
     * state has already moved off "done" by the time that revert's own
     * guard checks it).
     */
    private fun String?.orDefault(fallback: String): String = this?.takeIf { it.isNotBlank() } ?: fallback

    override fun onCapsuleStateChanged(state: String, message: String?, level: Float) {
        voicePanel.showAudioLevel(level.coerceIn(0f, 1f))
        when (state) {
            "recording" -> {
                if (!recording) {
                    // Fresh recording attempt — give it a clean silence watch.
                    recordingStartedAtMs = android.os.SystemClock.elapsedRealtime()
                    maxObservedLevelThisSession = 0f
                    voiceLinkWarningText = null
                    performKeyHaptic()
                }
                recording = true
                processing = false
                maxObservedLevelThisSession = maxOf(maxObservedLevelThisSession, level)
                val elapsedMs = android.os.SystemClock.elapsedRealtime() - recordingStartedAtMs
                if (maxObservedLevelThisSession >= SILENCE_LEVEL_THRESHOLD) {
                    voiceLinkWarningText = null
                } else if (elapsedMs > SILENCE_CHECK_DELAY_MS) {
                    // This only runs once an actual recording session is
                    // underway, so it can't overlap with the "backend not
                    // ready" case in toggleDictation() (that one returns
                    // before a session ever starts) — but set this widget's
                    // own text explicitly anyway rather than trusting
                    // whatever the other case last left it as.
                    voiceLinkWarningText = ui("检测到麦克风无声音，点击重启应用", "No mic audio detected — tap to restart the app")
                }
                setState(VoicePhase.SPEAKING, "再次点击结束 · 下划取消")
            }
            "transcribing" -> {
                // Guarded by the same "was still recording" check as
                // "polishing" below, since either one can be the first to
                // fire after recording actually stops — only whichever
                // gets there first should vibrate.
                if (recording) performKeyHaptic()
                recording = false
                processing = true
                setState(VoicePhase.THINKING, "正在思考")
            }
            "polishing" -> {
                if (recording) performKeyHaptic()
                recording = false
                processing = true
                setState(VoicePhase.THINKING, "正在思考")
            }
            "done" -> {
                recording = false
                processing = false
                setState(VoicePhase.DONE, message.orDefault("已完成"))
                performKeyHaptic()
            }
            "cancelled" -> {
                recording = false
                processing = false
                setState(VoicePhase.IDLE, message.orDefault("已取消"))
            }
            "error" -> {
                recording = false
                processing = false
                setState(VoicePhase.ERROR, message.orDefault("识别失败"))
            }
            "idle" -> if (!recording) {
                setState(VoicePhase.IDLE, message.orDefault("点击开始说话"))
            }
        }
    }

    private fun invalidateSession(message: String) {
        sessionEpoch++
        updateStatus(message)
    }

    internal fun isSensitiveField(attribute: EditorInfo?): Boolean {
        val inputType = attribute?.inputType ?: return false
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return (inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_NUMBER ||
            variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
    }

    /**
     * [LOCAL-ONLY] Mic warning under the voice button (service not ready / no
     * mic audio), null when hidden. Cleared when the voice panel is rebuilt,
     * as the old view-only warning was.
     */
    internal var voiceLinkWarningText: String? = null

    /**
     * [LOCAL-ONLY] Snapshot of everything the voice panel shows, built only
     * from service state. VoicePanel.render() is the one place that writes it
     * into views, so the status line, hint, mic button and result controls can
     * never disagree.
     */
    internal fun voiceUiState(): VoiceUiState = VoiceUiState(
        statusText = displayStatus(currentMessage),
        statusColor = recordingAccentColor(),
        hintText = rawModeHintText(),
        hintColor = rawModeHintColor(),
        hintVisible = rawModeHintVisible(),
        recording = recording,
        // The Cloud notes submit shows the same thinking dots as the step
        // before it, even though `processing` itself is already false.
        processing = processing || cloudNoteSubmitting,
        rawModeActive = rawModeArmed,
        quickNoteActive = quickNoteArmed,
        cloudNoteActive = cloudNoteArmed || cloudNoteSubmitting,
        linkWarning = voiceLinkWarningText,
        // Not gated on DONE: the next utterance flips the phase almost at once,
        // and the controls must stay while a previous result can still be
        // undone/redone/edited.
        resultControlsVisible = inputMode == InputMode.VOICE && lastDictationText != null,
        // A dictation made into an open draft can still be undone there, but
        // not edited in a second draft on top of the first.
        editVisible = draftEdit == null,
        resultUndone = dictationTextUndone,
    )

    /** Re-renders the voice panel from [voiceUiState] (a no-op while it is not built). */
    internal fun renderVoice() = voicePanel.render(voiceUiState())

    internal fun updateStatus(message: String) {
        currentMessage = message
        renderVoice()
        updateBackendLinkIndicator()
    }

    /**
     * Swipe-up-for-Raw / swipe-left-for-Quick-notes / swipe-right-for-
     * Cloud-notes discoverability hint while idle; once a recording is
     * actually armed into one of those three modes (live through both
     * recording and the following "thinking" step — 整理 for Raw and Cloud
     * notes, plus Cloud notes' own submit; saving for Quick notes), the
     * row repurposes itself to confirm whichever one is armed instead.
     * Recording-or-thinking with none armed (an ordinary dictation) never
     * reaches this text at all — see rawModeHintVisible(), which hides the
     * row entirely for that case.
     */
    internal fun rawModeHintText(): String {
        return when {
            dictationInProgress() && rawModeArmed -> ui("原样转写", "Raw Mode")
            dictationInProgress() && quickNoteArmed -> ui("速记模式", "Quick notes")
            dictationInProgress() && cloudNoteArmed && cloudNoteReviewArmed -> ui("云笔记 · 发送前编辑", "Cloud notes · edit before sending")
            state == VoicePhase.SPEAKING && cloudNoteArmed -> ui("云笔记 · 上划编辑后发送", "Cloud notes · swipe up to edit first")
            dictationInProgress() && (cloudNoteArmed || cloudNoteSubmitting) -> ui("云笔记", "Cloud notes")
            else -> ui("上划RAW · 左划速记 · 右划云笔记", "Up: Raw · Left: Quick notes · Right: Cloud notes")
        }
    }

    /** Same orange/green/red as the status line's own Raw/Quick-notes/Cloud-notes coloring and every other indicator for each mode (VoiceButton's armed pill/waveform/dots) — muted gray otherwise. */
    internal fun rawModeHintColor(): Int {
        val armedAccent = if (dictationInProgress()) armedAccentColor() else null
        return armedAccent ?: palette.hint ?: Color.argb((0.8f * 255).toInt(), 0xB0, 0xB0, 0xB0)
    }

    /**
     * Hidden while actively recording or thinking in an ordinary dictation
     * (none of Raw/Quick-notes/Cloud-notes armed) — at that point it's neither teaching
     * a still-relevant gesture (idle) nor confirming an active one, just a
     * stray label under the mic. Visible the rest of the time: idle
     * (teaches all three gestures) and recording/thinking once one of them
     * is actually armed (confirms it).
     */
    internal fun rawModeHintVisible(): Boolean {
        return !(dictationInProgress() && armedAccentColor() == null)
    }

    /** The request owns its destination; delayed network callbacks cannot affect a later recording. */
    private fun submitCloudNoteText(
        text: String,
        destination: Pair<String, String>?,
        requestId: Long,
        onFinished: ((success: Boolean, message: String) -> Unit)? = null,
    ) {
        if (text.isBlank()) {
            recording = false
            processing = false
            setState(VoicePhase.ERROR, "没有识别到文字")
            onFinished?.invoke(false, "没有识别到文字")
            return
        }
        val (url, token) = destination ?: ("" to "")
        recording = false
        processing = false
        if (url.isEmpty() || token.isEmpty()) {
            val message = reportCloudNoteFailure(requestId, text, CloudNoteFailure.MissingDestination)
            onFinished?.invoke(false, message)
            return
        }
        cloudNoteSubmitting = true
        setState(VoicePhase.THINKING, "正在提交云笔记")
        Thread {
            val mainHandler = android.os.Handler(Looper.getMainLooper())
            var connection: java.net.HttpURLConnection? = null
            try {
                val body = org.json.JSONObject().apply {
                    put("token", token)
                    put("content", text)
                    put("client", "input_method")
                }.toString()
                connection = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    doOutput = true
                    connectTimeout = 8000
                    readTimeout = 8000
                }
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = connection.responseCode
                mainHandler.post {
                    val success = code in 200..299
                    val message = if (success) {
                        if (requestId == imeRequestId) {
                            setState(VoicePhase.DONE, "已提交云笔记", QUICK_NOTE_CONFIRMATION_DELAY_MS)
                        }
                        "已提交云笔记"
                    } else {
                        reportCloudNoteFailure(requestId, text, CloudNoteFailure.Http, code)
                    }
                    onFinished?.invoke(success, message)
                }
            } catch (error: Throwable) {
                android.util.Log.w("OpenLessImeService", "cloud note webhook submit failed: ${error.javaClass.simpleName}")
                mainHandler.post {
                    val message = reportCloudNoteFailure(requestId, text, CloudNoteFailure.Network)
                    onFinished?.invoke(false, message)
                }
            } finally { connection?.disconnect() }
        }.start()
    }

    /**
     * Keeps a transcript the webhook did not accept. Core already removed the
     * recording and history, so the completion text is the only remaining copy.
     * A newer recording may own the status line; the clipboard entry still has
     * to be written, and a toast reports it without touching that session.
     */
    private fun reportCloudNoteFailure(
        requestId: Long,
        text: String,
        failure: CloudNoteFailure,
        httpCode: Int = 0,
    ): String {
        val retained = cloudNoteShouldRetain(text)
        val persisted = retained && OpenLessClipboardHistory.recordCopy(this, text)
        val (messageZh, messageEn) = cloudNoteFailureMessage(
            cloudNoteFailureDetail(failure, httpCode),
            retained,
            persisted,
        )
        val message = ui(messageZh, messageEn)
        if (requestId == imeRequestId) {
            setState(VoicePhase.ERROR, message)
        } else {
            OpenLessNativeNotice.makeText(this, message, Toast.LENGTH_LONG).show()
        }
        return message
    }

    /** What Confirm does with the text in the draft bar. */
    private enum class DraftPurpose {
        /** Post it to the Cloud notes webhook. */
        CLOUD_NOTE,
        /** Write it back into the host field, over the text it was opened with. */
        DICTATION_EDIT,
    }

    /**
     * Draft box of the draft bar; non-null exactly while the bar is up. The
     * same instance is re-parented into every rebuilt input view (a mode
     * switch rebuilds the whole panel), so the text, caret, selection and
     * scroll position survive without being copied around.
     */
    private var draftEdit: android.widget.EditText? = null
    private var draftConnection: android.view.inputmethod.InputConnection? = null
    private var draftPurpose = DraftPurpose.CLOUD_NOTE
    private var draftCloudDestination: Pair<String, String>? = null
    // DICTATION_EDIT: the host-field text being replaced, whether it is the
    // whole last dictation result or the host field's selection, and where it
    // started in the host field when the draft opened (null if the host
    // doesn't report absolute offsets).
    private var draftOriginalText: String? = null
    private var draftReplacesWholeResult = false
    private var draftOriginalHostStart: Int? = null
    private var draftRestoreDictationText: String? = null
    private var draftRestoreDictationUndone = false
    private var draftSubmitting = false
    private var draftMessage: String? = null
    private var draftMessageIsError = false
    // Bumped whenever a draft opens or closes; a submit result only applies to the draft that sent it.
    private var draftToken = 0L
    private var draftStatusView: TextView? = null
    private var draftCancelButton: TextView? = null
    private var draftConfirmButton: TextView? = null

    /**
     * Every key, candidate, backspace and dictation commit in this service
     * writes through currentInputConnection. While a draft is up that is the
     * draft box, never the host app's field — and never a fallback to the
     * host connection, even if the draft's own one is unavailable.
     */
    override fun getCurrentInputConnection(): android.view.inputmethod.InputConnection? {
        val edit = draftEdit ?: return super.getCurrentInputConnection()
        draftConnection?.let { return it }
        val base = edit.onCreateInputConnection(EditorInfo()) ?: return null
        return DraftConnection(base, edit).also { draftConnection = it }
    }

    /** The host app's field, also while a draft has taken over currentInputConnection. */
    private fun hostInputConnection(): android.view.inputmethod.InputConnection? = super.getCurrentInputConnection()

    /** Composition and dictation-result state belongs to one text target; drop it when the target flips between the host field and the draft. */
    private fun resetEditingStateForTargetChange() {
        latinPanel.resetComposition()
        strokeController.resetForModeSwitch()
        clipboardPanel.resetSelection()
        lastDictationText = null
        dictationTextUndone = false
    }

    /** Puts the draft bar up with [text] in the box, caret at the end. */
    private fun openDraft(purpose: DraftPurpose, text: String) {
        resetEditingStateForTargetChange()
        draftToken++
        draftPurpose = purpose
        draftSubmitting = false
        draftMessage = null
        draftMessageIsError = false
        draftConnection = null
        draftEdit = object : android.widget.EditText(this) {
            override fun onSelectionChanged(selStart: Int, selEnd: Int) {
                super.onSelectionChanged(selStart, selEnd)
                latinPanel.invalidateEnglishAutoTextSelection(selStart, selEnd)
            }
        }.apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setSingleLine(false)
            minLines = 2
            maxLines = 4
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            textSize = 16f
            isVerticalScrollBarEnabled = true
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            // This window never takes input focus; the keys below are the only keyboard.
            showSoftInputOnFocus = false
            // No floating selection/insertion toolbar from the IME window.
            // A tap still places the caret, and the clipboard panel still
            // selects, copies and pastes through the draft connection.
            isLongClickable = false
            setOnLongClickListener { true }
            val noActionMode = object : android.view.ActionMode.Callback {
                override fun onCreateActionMode(mode: android.view.ActionMode?, menu: android.view.Menu?) = false
                override fun onPrepareActionMode(mode: android.view.ActionMode?, menu: android.view.Menu?) = false
                override fun onActionItemClicked(mode: android.view.ActionMode?, item: android.view.MenuItem?) = false
                override fun onDestroyActionMode(mode: android.view.ActionMode?) = Unit
            }
            customSelectionActionModeCallback = noActionMode
            customInsertionActionModeCallback = noActionMode
            setText(text)
            setSelection(this.text.length)
        }
        refreshInputView()
    }

    /** A Cloud notes dictation ended by a swipe up lands here instead of being sent: the text goes into the draft box and waits for Confirm. */
    private fun openCloudNoteDraft(text: String, destination: Pair<String, String>?) {
        recording = false
        processing = false
        if (text.isBlank()) {
            setState(VoicePhase.ERROR, "没有识别到文字")
            return
        }
        val existing = draftEdit
        if (existing != null) {
            // Dictated while a draft is still open: the text joins that draft at the caret.
            val editable = existing.text
            val start = existing.selectionStart.coerceAtLeast(0)
            val end = existing.selectionEnd.coerceAtLeast(0)
            editable.replace(minOf(start, end), maxOf(start, end), text)
            if (draftPurpose == DraftPurpose.CLOUD_NOTE) draftCloudDestination = destination
            showDraftMessage(null, isError = false)
        } else {
            openDraft(DraftPurpose.CLOUD_NOTE, text)
            draftCloudDestination = destination
        }
        if (draftPurpose == DraftPurpose.CLOUD_NOTE) {
            setState(VoicePhase.DONE, ui("请确认云笔记草稿", "Review the cloud note draft"))
        } else {
            setState(VoicePhase.DONE, "已上屏")
        }
    }

    /** Confirm button: hands the edited draft to whatever it was opened for, once. */
    private fun confirmDraft() {
        val edit = draftEdit ?: return
        if (draftSubmitting) return
        if (recording || processing) {
            showDraftMessage(ui("请先结束当前听写", "Finish the current dictation first"), isError = true)
            return
        }
        currentInputConnection?.finishComposingText()
        val text = edit.text.toString()
        if (text.isBlank()) {
            showDraftMessage(ui("内容为空，无法确认", "Nothing to confirm"), isError = true)
            return
        }
        when (draftPurpose) {
            DraftPurpose.CLOUD_NOTE -> submitCloudNoteDraft(text)
            DraftPurpose.DICTATION_EDIT -> applyDictationEditDraft(text)
        }
    }

    /** The bar stays up until the request finishes, so a failed submit keeps the text. */
    private fun submitCloudNoteDraft(text: String) {
        draftSubmitting = true
        showDraftMessage(displayStatus("正在提交云笔记"), isError = false)
        val token = draftToken
        val submissionRequestId = imeRequestId
        submitCloudNoteText(text, draftCloudDestination, submissionRequestId) { success, message ->
            if (token != draftToken || submissionRequestId != imeRequestId) return@submitCloudNoteText
            draftSubmitting = false
            if (success) {
                val unchanged = draftEdit?.text?.toString() == text
                if (recording || processing || !unchanged) {
                    showDraftMessage(displayStatus(message), isError = false)
                } else {
                    closeDraft()
                    // The status line only exists on the voice panel.
                    if (inputMode != InputMode.VOICE) OpenLessNativeNotice.makeText(this, displayStatus(message), Toast.LENGTH_SHORT).show()
                }
            } else {
                showDraftMessage(
                    if (englishUi && message.startsWith("云笔记提交失败")) "Cloud notes submit failed" else displayStatus(message),
                    isError = true,
                )
            }
        }
    }

    /** Absolute offset of the host field's caret (selection start), or null if the host doesn't report one. */
    private fun hostCaretOffset(host: android.view.inputmethod.InputConnection): Int? {
        val extracted = host.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0) ?: return null
        if (extracted.selectionStart < 0 || extracted.selectionEnd < 0) return null
        return extracted.startOffset + minOf(extracted.selectionStart, extracted.selectionEnd)
    }

    /**
     * Swaps [original] for [text] in the host field, wherever the host's
     * caret is by now; see [ImeDraftReplacement] for how the original is
     * found. False — with the host field untouched — if it is no longer there.
     */
    private fun replaceInHost(
        host: android.view.inputmethod.InputConnection,
        original: String,
        text: String,
        hintStart: Int?,
    ): Boolean {
        val selected = host.getSelectedText(0)?.toString().orEmpty()
        val reach = HOST_SEARCH_REACH + original.length
        val before = host.getTextBeforeCursor(reach, 0)?.toString() ?: return false
        val after = host.getTextAfterCursor(reach, 0)?.toString().orEmpty()
        val plan = ImeDraftReplacement.plan(original, before, selected, after, hostCaretOffset(host), hintStart)
            ?: return false
        host.beginBatchEdit()
        // commitText() replaces the selection it is given.
        val replaced = when (plan) {
            ImeDraftReplacement.ReplaceSelection -> host.commitText(text, 1)
            is ImeDraftReplacement.SelectRange -> host.setSelection(plan.start, plan.end) && host.commitText(text, 1)
            is ImeDraftReplacement.DeleteAroundCaret ->
                host.deleteSurroundingText(plan.before, plan.after) && host.commitText(text, 1)
        }
        host.endBatchEdit()
        return replaced
    }

    /** Replaces the original text in the host field with the edited draft; if the original is gone from the host field, nothing is touched. */
    private fun applyDictationEditDraft(text: String) {
        val original = draftOriginalText
        val host = hostInputConnection()
        if (original == null || host == null) {
            showDraftMessage(displayStatus("输入连接已失效"), isError = true)
            return
        }
        val replacesWhole = draftReplacesWholeResult
        if (!replaceInHost(host, original, text, draftOriginalHostStart)) {
            showDraftMessage(ui("找不到原文，无法替换", "The original text is gone"), isError = true)
            return
        }
        closeDraft()
        // A sub-span correction leaves the surrounding text's exact new
        // length untracked, so the coarse "undo the whole utterance" no
        // longer has a clean span to act on; a whole-result replacement is
        // still one contiguous span, so undo/redo keeps working against it.
        lastDictationText = if (replacesWhole) text else null
        lastDictationEpoch = sessionEpoch
        dictationTextUndone = false
        setState(VoicePhase.DONE, "已上屏")
        updateDictationResultControls()
    }

    /** Cancel button / Back: drops the draft; nothing is sent and the host field stays as it was. */
    private fun discardDraft() {
        if (draftEdit == null || draftSubmitting) return
        val purpose = draftPurpose
        val restoreText = draftRestoreDictationText
        val restoreUndone = draftRestoreDictationUndone
        if (recording || processing) cancelDictation()
        closeDraft()
        if (purpose == DraftPurpose.CLOUD_NOTE) {
            setState(VoicePhase.DONE, ui("已丢弃云笔记草稿", "Cloud note draft discarded"))
            return
        }
        lastDictationText = restoreText
        // Cancelling draft dictation advances the epoch, not the host text target.
        lastDictationEpoch = sessionEpoch
        dictationTextUndone = restoreUndone
        setState(VoicePhase.IDLE, "点击开始说话")
        updateDictationResultControls()
    }

    /** Takes the bar down and hands the keys back to the host field. Never submits or writes anything. */
    private fun closeDraft() {
        if (draftEdit == null) return
        draftToken++
        draftEdit = null
        draftConnection = null
        draftPurpose = DraftPurpose.CLOUD_NOTE
        draftCloudDestination = null
        draftOriginalText = null
        draftReplacesWholeResult = false
        draftOriginalHostStart = null
        draftRestoreDictationText = null
        draftRestoreDictationUndone = false
        draftSubmitting = false
        draftMessage = null
        draftMessageIsError = false
        draftStatusView = null
        draftCancelButton = null
        draftConfirmButton = null
        resetEditingStateForTargetChange()
        refreshInputView()
    }

    private fun showDraftMessage(message: String?, isError: Boolean) {
        draftMessage = message
        draftMessageIsError = isError
        updateDraftControls()
    }

    private fun updateDraftControls() {
        draftStatusView?.apply {
            text = draftMessage ?: when (draftPurpose) {
                DraftPurpose.CLOUD_NOTE -> ui("云笔记草稿", "Cloud note draft")
                DraftPurpose.DICTATION_EDIT -> ui("编辑后替换原文", "Edit, then replace")
            }
            setTextColor(
                if (draftMessage != null && draftMessageIsError) LINK_COLOR_CLOUD_NOTE
                else tone(Color.rgb(190, 190, 190), Color.rgb(110, 110, 115)),
            )
        }
        val enabled = !draftSubmitting
        listOf(draftCancelButton, draftConfirmButton).forEach { button ->
            button?.isEnabled = enabled
            button?.alpha = if (enabled) 1f else 0.45f
        }
    }

    /**
     * Stacks the draft bar (draft box, then Cancel / status / Confirm) on top
     * of the regular input view while a draft is open. The keyboard panel
     * below keeps its own height, header and mode toggle, so every input
     * mode stays fully usable for editing the draft; the IME just grows
     * taller by the height of the bar.
     */
    private fun wrapWithDraftBar(keyboard: View): View {
        val edit = draftEdit ?: return keyboard
        (edit.parent as? ViewGroup)?.removeView(edit)
        val panelColor = palette.panel
        edit.setTextColor(tone(Color.WHITE, Color.rgb(28, 28, 30)))
        edit.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            setColor(tone(Color.rgb(34, 34, 34), Color.WHITE))
            setStroke(dp(1), palette.divider)
        }
        edit.setPadding(dp(12), dp(8), dp(12), dp(8))

        fun barButton(label: String, fill: Int, textColor: Int, action: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 15f
            gravity = android.view.Gravity.CENTER
            setTextColor(textColor)
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(fill)
            }
            isClickable = true
            setOnClickListener {
                performKeyHaptic()
                action()
            }
        }
        val cancel = barButton(
            ui("取消", "Cancel"),
            surfaceColor(Color.rgb(60, 60, 60), Color.rgb(225, 225, 228)),
            tone(Color.WHITE, Color.rgb(40, 40, 44)),
        ) { discardDraft() }
        val confirmFill = if (draftPurpose == DraftPurpose.CLOUD_NOTE) LINK_COLOR_CLOUD_NOTE else strokeEncodeAccentColor
        val confirm = barButton(ui("确认", "Confirm"), confirmFill, Color.WHITE) { confirmDraft() }
        val statusView = TextView(this).apply {
            textSize = 13f
            gravity = android.view.Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        draftCancelButton = cancel
        draftConfirmButton = confirm
        draftStatusView = statusView
        updateDraftControls()

        val buttons = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        buttons.addView(cancel, LinearLayout.LayoutParams(dp(84), dp(36)))
        buttons.addView(statusView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
        })
        buttons.addView(confirm, LinearLayout.LayoutParams(dp(84), dp(36)))

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(8))
            setBackgroundColor(panelColor)
            // Swallow stray touches in the bar's padding so they can't reach the app underneath.
            isClickable = true
        }
        bar.addView(edit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        bar.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        val host = DraftHost(this, keyboard).apply { orientation = LinearLayout.VERTICAL }
        host.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        host.addView(buildDivider(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        host.addView(keyboard)
        // View focus (not window focus) is what makes the caret draw and follow the text.
        edit.post { edit.requestFocus() }
        return host
    }

    private fun commitImeText(text: String) {
        if (text.isBlank()) {
            recording = false
            processing = false
            setState(VoicePhase.ERROR, "没有识别到文字")
            return
        }
        val connection = currentInputConnection
        if (connection == null || !connection.commitText(text, 1)) {
            recording = false
            processing = false
            setState(VoicePhase.ERROR, "输入连接已失效")
            return
        }
        recording = false
        processing = false
        lastDictationText = text
        lastDictationEpoch = sessionEpoch
        dictationTextUndone = false
        setState(VoicePhase.DONE, "已上屏")
    }

    internal fun flatCircleButton(icon: String, sizeDp: Int, description: String, action: () -> Unit): TextView {
        return TextView(this).apply {
            text = icon
            textSize = sizeDp * 0.45f
            gravity = android.view.Gravity.CENTER
            setTextColor(tone(Color.WHITE, Color.rgb(40, 40, 44)))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(surfaceColor(Color.rgb(60, 60, 60), Color.rgb(225, 225, 228)))
            }
            contentDescription = description
            setOnClickListener { action() }
        }
    }

    /** Shows/hides and relabels the undo↔redo toggle and edit button for the last dictation result. */
    internal fun updateDictationResultControls() {
        renderVoice()
    }

    private fun requireCollapsedDictationCursor(
        connection: android.view.inputmethod.InputConnection,
        selectionMessage: String,
    ): Boolean {
        val extracted = connection.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)
        val length = extracted?.text?.length ?: -1
        if (extracted == null || extracted.selectionStart !in 0..length || extracted.selectionEnd !in 0..length) {
            setState(VoicePhase.ERROR, ui("无法确认光标位置，未修改文字", "Cannot verify cursor position; text unchanged"))
            return false
        }
        if (extracted.selectionStart != extracted.selectionEnd) {
            setState(VoicePhase.ERROR, selectionMessage)
            return false
        }
        return true
    }

    /** Toggles between removing this dictation's committed text and restoring it. */
    internal fun toggleUndoRedoDictation() {
        val text = lastDictationText ?: return
        if (sessionEpoch != lastDictationEpoch) return
        val connection = currentInputConnection ?: return
        if (!requireCollapsedDictationCursor(connection, ui("请先取消选区，再撤销/重做", "Clear the selection before undo/redo"))) return
        if (!dictationTextUndone) {
            // deleteSurroundingText is length-based. If the utterance is no
            // longer exactly before the cursor (backspaced away, or the caret
            // sits inside it), deleting would erase neighboring text.
            val beforeCursor = connection.getTextBeforeCursor(text.length, 0)
            if (beforeCursor == null) {
                setState(VoicePhase.ERROR, ui("无法读取原文，未撤销", "Cannot read original text; undo cancelled"))
                return
            }
            if (!DictationSpan.matchesBeforeCursor(beforeCursor, text)) {
                lastDictationText = null
                updateDictationResultControls()
                return
            }
            // Flip the flag before deleting: onUpdateSelection() may run
            // synchronously inside deleteSurroundingText() and would
            // otherwise see dictationTextUndone still false, mistake this
            // for the user manually erasing the text some other way, and
            // wipe lastDictationText — breaking redo.
            dictationTextUndone = true
            if (!connection.deleteSurroundingText(text.length, 0)) {
                dictationTextUndone = false
                return
            }
            updateStatus("已撤销")
            scheduleRevertToIdle()
        } else {
            if (!connection.commitText(text, 1)) return
            dictationTextUndone = false
            updateStatus("已上屏")
            scheduleRevertToIdle()
        }
    }

    /**
     * ✎ on the voice panel, and the long-press on the clipboard panel's
     * History key: puts the text to fix into the draft bar, where every
     * input mode can edit it; Confirm writes it back over the original.
     * The text is whatever is selected in the host field, or — unless
     * [requireSelection] — the whole last dictation result.
     */
    internal fun openDictationEditDraft(requireSelection: Boolean) {
        if (draftEdit != null || recording || processing) return
        val connection = currentInputConnection ?: return
        val selected = connection.getSelectedText(0)?.toString()?.takeIf { it.isNotEmpty() }
        val resultIntact = sessionEpoch == lastDictationEpoch && !dictationTextUndone
        val original = when {
            selected != null -> selected
            requireSelection -> {
                OpenLessNativeNotice.makeText(this, ui("请先选中字词", "Please select word"), Toast.LENGTH_SHORT).show()
                return
            }
            else -> lastDictationText?.takeIf { resultIntact } ?: return
        }
        // Cancel puts the undo/redo/edit controls back exactly as they were.
        val restoreText = lastDictationText?.takeIf { sessionEpoch == lastDictationEpoch }
        val restoreUndone = restoreText != null && dictationTextUndone
        val caret = hostCaretOffset(connection)
        val originalStart = when {
            caret == null -> null
            selected != null -> caret
            connection.getTextBeforeCursor(original.length, 0)?.toString() == original -> caret - original.length
            else -> null
        }
        openDraft(DraftPurpose.DICTATION_EDIT, original)
        draftOriginalText = original
        draftReplacesWholeResult = selected == null
        draftOriginalHostStart = originalStart
        draftRestoreDictationText = restoreText
        draftRestoreDictationUndone = restoreUndone
    }

    private fun setState(nextState: VoicePhase, message: String, revertDelayMs: Long = DONE_TO_IDLE_DELAY_MS) {
        state = nextState
        // The submit only ever shows as "thinking"; any other state means
        // it finished, failed, or a new dictation took over.
        if (nextState != VoicePhase.THINKING) cloudNoteSubmitting = false
        updateStatus(message)
        // A completed commit/edit (see the various setState(VoicePhase.DONE, "已
        // 上屏") call sites) used to just sit there until the next recording
        // started; the status line and the Raw hint below it should instead
        // settle back to the same ready state as a fresh session shortly
        // after, so it's visibly clear another dictation can start right
        // away — see scheduleRevertToIdle(). revertDelayMs only ever
        // differs from the default for quickNoteDictation()'s own shorter
        // "笔记已记录" confirmation (QUICK_NOTE_CONFIRMATION_DELAY_MS).
        if (nextState == VoicePhase.DONE) scheduleRevertToIdle(revertDelayMs)
    }

    /**
     * Shows "点击开始说话"/"Tap to speak" again DONE_TO_IDLE_DELAY_MS after
     * whatever transient confirmation is currently up (已上屏/已完成 via
     * setState()'s "done" branch, or 已撤销/已上屏 from
     * toggleUndoRedoDictation()'s direct updateStatus() calls, which don't
     * go through setState() at all since undo/redo doesn't change `state`).
     * A monotonic token, not a state-string comparison, guards the delayed
     * callback: every call here bumps it, so only the most recently
     * scheduled revert actually fires — tapping undo right after a commit
     * (before the commit's own revert would have fired) correctly restarts
     * the 2-second countdown from the undo instead of the two racing and
     * the earlier one winning. sessionEpoch is still checked too, for a
     * genuinely new input session in the meantime.
     */
    private fun scheduleRevertToIdle(delayMs: Long = DONE_TO_IDLE_DELAY_MS) {
        val token = ++statusRevertToken
        postInSession(delayMs) {
            if (statusRevertToken == token) {
                setState(VoicePhase.IDLE, ui("点击开始说话", "Tap to speak"))
            }
        }
    }

    internal fun displayStatus(message: String): String {
        if (!englishUi) return message
        return when (message) {
            "点击开始说话" -> "Tap to speak"
            "再次点击结束 · 下划取消" -> "Tap again to finish · Swipe down to cancel"
            "正在思考" -> "Thinking"
            "已完成", "已上屏" -> "Done"
            "笔记已记录" -> "Note saved"
            "正在提交云笔记" -> "Submitting"
            "已提交云笔记" -> "Cloud notes submitted"
            "请先在设置中填写云笔记的地址/Token" -> "Fill in the Cloud notes URL/token in settings first"
            "已取消" -> "Cancelled"
            "敏感字段，已禁用听写", "敏感字段，禁止听写", "敏感字段，禁止上屏" -> "Dictation disabled in this field"
            "请先授予麦克风权限" -> "Microphone permission required"
            "输入目标已失效", "输入连接已失效", "没有有效输入连接" -> "Tap a text field to continue"
            "没有识别到文字" -> "No speech recognized"
            "识别失败" -> "Recognition failed. Please try again."
            else -> if (message.any { it in '\u4e00'..'\u9fff' }) {
                // Provider details remain in logs; the IME always uses its UI language.
                when {
                    message.contains("失败") || state == VoicePhase.ERROR -> "Dictation failed. Please try again."
                    state == VoicePhase.THINKING -> "Thinking"
                    state == VoicePhase.SPEAKING -> "Tap again to finish"
                    state == VoicePhase.DONE -> "Done"
                    else -> "Tap to speak"
                }
            } else message
        }
    }

    internal fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /**
     * Purely visual 0.98x press-scale via StateListAnimator, which reacts to
     * the view's own pressed drawable-state — it doesn't add or replace any
     * click/touch listener, so a key's existing action/repeat wiring is
     * untouched.
     */
    /** [LOCAL-ONLY] Classic Cherry 2.0 dark: keycaps sink while held (see [CherryPolish]). */
    internal val polishPress: Boolean get() = palette.polish != null && skin.shape == KeyShape.RAISED

    /**
     * [LOCAL-ONLY] Moves a key's content (label, icon, hint) down with its
     * sinking face while the view is pressed, and back over the release time.
     * Only the view's scroll changes: no transform or layout on the touch
     * host, and the background (the keycap) stays put. Driven by the view's
     * own pressed state, so no extra touch listener.
     */
    internal fun attachPolishPress(view: View) {
        val polish = palette.polish ?: return
        val travel = -dp(palette.keyDepthDp ?: skin.keyDepthDp)
        view.stateListAnimator = android.animation.StateListAnimator().apply {
            addState(intArrayOf(android.R.attr.state_pressed), android.animation.ObjectAnimator.ofInt(view, "scrollY", travel).setDuration(0))
            addState(intArrayOf(), android.animation.ObjectAnimator.ofInt(view, "scrollY", 0).setDuration(polish.releaseMs))
        }
    }

    internal fun attachPressScale(view: View) {
        if (polishPress) {
            attachPolishPress(view)
            return
        }
        val down = android.animation.ObjectAnimator.ofPropertyValuesHolder(
            view,
            android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, 0.98f),
            android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.98f),
        ).setDuration(100)
        val up = android.animation.ObjectAnimator.ofPropertyValuesHolder(
            view,
            android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, 1f),
            android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f),
        ).setDuration(100)
        view.stateListAnimator = android.animation.StateListAnimator().apply {
            addState(intArrayOf(android.R.attr.state_pressed), down)
            addState(intArrayOf(), up)
        }
    }

    internal fun roundedButton(color: Int, baseRadius: Int): android.graphics.drawable.Drawable {
        val radius = (baseRadius * skin.keyCornerScale).toInt()
        when (skin.shape) {
            KeyShape.FLAT -> return GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radius.toFloat()
                setColor(color)
            }
            KeyShape.GLASS -> {
                // iOS key: a solid face over a 1dp shadow line; a held key goes a step darker.
                fun layers(faceColor: Int): android.graphics.drawable.Drawable {
                    val drop = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = radius.toFloat()
                        setColor(palette.keyShadow ?: if (isDarkTheme) Color.argb(90, 0, 0, 0) else Color.argb(38, 0, 0, 0))
                    }
                    val face = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = radius.toFloat()
                        setColor(faceColor)
                    }
                    return android.graphics.drawable.LayerDrawable(arrayOf(drop, face)).apply {
                        setLayerInset(0, 0, dp(1), 0, 0)
                        setLayerInset(1, 0, 0, 0, dp(1))
                    }
                }
                return android.graphics.drawable.StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_pressed), layers(mixColor(color, if (isDarkTheme) Color.WHITE else Color.BLACK, 0.12f)))
                    addState(intArrayOf(), layers(color))
                }
            }
            KeyShape.RAISED -> Unit
        }
        return raisedKeycap(color, radius)
    }

    /**
     * [LOCAL-ONLY] The raised keycap every RAISED (Cherry family) key shares,
     * ordinary and action keys alike, built from four flat layers (no images,
     * no shadows to compute): the edge color filling the key and showing as
     * the lower step ([ImeSkin.keyDepthDp]); a hairline rim of edge blended
     * into the face's bottom color (low contrast, no black outline); a 1dp
     * lighter line along the top; and the face, top-to-bottom gradient.
     * Colors come from the palette's [KeyFace] when [color] is its key or
     * accent color, otherwise they are derived from [color] alone.
     */
    private fun raisedKeycap(color: Int, radius: Int): android.graphics.drawable.Drawable {
        val p = palette
        val face = when (color) {
            p.key -> p.keyFace
            p.accent -> p.accentFace
            p.functionKey -> p.functionFace
            else -> null
        } ?: KeyFace(
            top = mixColor(color, Color.WHITE, 0.09f),
            bottom = mixColor(color, Color.BLACK, 0.18f),
            edge = mixColor(color, Color.BLACK, 0.72f),
            highlight = 0.08f,
        )
        val depth = dp(p.keyDepthDp ?: skin.keyDepthDp)
        // A held key shows a face a step darker (clear press feedback, no animation needed).
        // [LOCAL-ONLY] Polish: instead the cap sinks into its edge and lightens; release fades back.
        val polish = palette.polish
        val pressed = if (polish != null) face.copy(
            top = mixColor(face.top, Color.WHITE, polish.pressLighten),
            bottom = mixColor(face.bottom, Color.WHITE, polish.pressLighten),
        ) else face.copy(
            top = mixColor(face.top, Color.BLACK, 0.10f),
            bottom = mixColor(face.bottom, Color.BLACK, 0.10f),
            highlight = 0f,
        )
        return android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), keycapLayers(pressed, radius, depth, sunk = polish != null))
            addState(intArrayOf(), keycapLayers(face, radius, depth))
            if (polish != null) setExitFadeDuration(polish.releaseMs.toInt())
        }
    }

    /**
     * @param sunk [LOCAL-ONLY] Held state of a polish keycap: the whole cap sits
     *   [depth] lower with no depth below it (its top edge drops, the bottom
     *   stays), so the face lands where its edge was.
     */
    private fun keycapLayers(face: KeyFace, radius: Int, depth: Int, sunk: Boolean = false): android.graphics.drawable.Drawable {
        val rim = (resources.displayMetrics.density * 0.75f).roundToInt().coerceAtLeast(1)
        val inner = (radius - rim).coerceAtLeast(0).toFloat()
        fun layer(fill: Int, corner: Float) = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = corner
            setColor(fill)
        }
        val faceLayer = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = inner
            orientation = GradientDrawable.Orientation.TOP_BOTTOM
            colors = intArrayOf(face.top, face.bottom)
        }
        return android.graphics.drawable.LayerDrawable(arrayOf(
            layer(face.edge, radius.toFloat()),
            layer(mixColor(face.bottom, face.edge, 0.5f), radius.toFloat()),
            layer(mixColor(face.top, Color.WHITE, face.highlight), inner),
            faceLayer,
        )).apply {
            if (sunk) {
                setLayerInset(0, 0, depth, 0, 0)
                setLayerInset(1, 0, depth, 0, 0)
                setLayerInset(2, rim, depth + rim, rim, rim)
                setLayerInset(3, rim, depth + rim + dp(1), rim, rim)
            } else {
                setLayerInset(1, 0, 0, 0, depth)
                setLayerInset(2, rim, rim, rim, depth)
                setLayerInset(3, rim, rim + dp(1), rim, depth)
            }
        }
    }

    // Flat (no keycap relief) background for the encode+candidate strip: a
    // rounded rect a touch lighter than the panel, plus a hairline divider
    // baked in at the fixed 24dp encode/candidate boundary. Since `top`'s
    // height is always exactly dp(60), this offset never drifts.
    internal fun buildEncodeAreaBackground(): android.graphics.drawable.Drawable {
        val panel = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(6).toFloat()
            setColor(surfaceColor(Color.rgb(58, 58, 58), Color.rgb(228, 228, 232)))
        }
        val divider = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(if (palette.surface != null) palette.divider else tone(Color.rgb(82, 82, 82), Color.rgb(205, 205, 210)))
        }
        val dividerBottomInset = (dp(60) - dp(24) - dp(1)).coerceAtLeast(0)
        return android.graphics.drawable.LayerDrawable(arrayOf(panel, divider)).apply {
            setLayerInset(1, dp(8), dp(24), dp(8), dividerBottomInset)
        }
    }

    internal fun mixColor(first: Int, second: Int, amount: Float): Int {
        val ratio = amount.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(first) + (Color.red(second) - Color.red(first)) * ratio).toInt(),
            (Color.green(first) + (Color.green(second) - Color.green(first)) * ratio).toInt(),
            (Color.blue(first) + (Color.blue(second) - Color.blue(first)) * ratio).toInt(),
        )
    }

    private fun startRuntimeService() {
        try {
            OpenLessRuntimeService.setImeRequested(this, true)
            ensureBackendReady()
        } catch (error: Throwable) {
            android.util.Log.w("OpenLessImeService", "failed to start IME runtime service", error)
        }
    }

    /**
     * Exposed so the nested SwipeModeContainer can dismiss the keyboard on a
     * downward swipe — requestHideSelf() itself is protected (inherited from
     * InputMethodService), which a same-file nested class that isn't a
     * subclass can't call directly through an instance reference.
     */
    internal fun hideKeyboardPanel() {
        requestHideSelf(0)
    }

    /**
     * Relaunches the whole app and kills this process, for the voice panel's
     * "mic isn't producing audio" warning — a wedged capture/backend session
     * is more reliably cleared by a real process restart than by retrying
     * in place.
     */
    internal fun restartApp() {
        runCatching {
            packageManager.getLaunchIntentForPackage(packageName)?.let { launchIntent ->
                launchIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
                startActivity(launchIntent)
            }
        }
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    private fun openKeyboardSettings() {
        requestHideSelf(0)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            startActivity(
                android.content.Intent(this, OpenLessKeyboardSettingsActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }, 180L)
    }

    private fun openSettings() {
        requestHideSelf(0)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            // Always go through OpenLessBackendWarmupActivity so there is ever only
            // one tracked Tauri host: it reuses the existing instance if one is
            // running, or starts fresh otherwise. Starting the bare MainActivity
            // here would spin up an untracked second host and re-run Tauri/Rust
            // setup from scratch, which is what produced the black window /
            // native crash seen when settings was opened before any warmup host
            // was tracked as running.
            OpenLessBackendWarmupActivity.openSettings(this)
        }, 180L)
    }

    internal fun ensureBackendReady() = OpenLessBackendWarmupActivity.ensureBackendReady(this)

    private fun stopRuntimeService() {
        OpenLessRuntimeService.setImeRequested(this, false)
    }

    /**
     * Outer IME host for stretch+raise: key panel on top + empty lift strip
     * below. Forces EXACT total height the same way [SwipeModeContainer]
     * forces the key-panel height (setInputView discards LayoutParams).
     * Re-reads prefs on every measure so a settings change applies on the
     * next layout even before a full view rebuild.
     */
    private class RaisedKeyboardHost(
        context: android.content.Context,
    ) : LinearLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val panel = panelHeightPx(context)
            val raise = raiseHeightPx(context)
            if (childCount >= 1) {
                getChildAt(0).layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, panel)
            }
            if (childCount >= 2) {
                val spacer = getChildAt(1)
                spacer.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, raise)
                spacer.visibility = if (raise > 0) View.VISIBLE else View.GONE
            }
            val exactHeightSpec = android.view.View.MeasureSpec.makeMeasureSpec(
                panel + raise,
                android.view.View.MeasureSpec.EXACTLY,
            )
            super.onMeasure(widthMeasureSpec, exactHeightSpec)
        }
    }

    /** Input view while a draft is open: the draft bar stacked above the regular [keyboard] view. */
    private class DraftHost(
        context: android.content.Context,
        val keyboard: View,
    ) : LinearLayout(context)

    /**
     * The draft box's own InputConnection, with key events turned into text
     * edits. The IME window never has window focus, and the framework drops
     * key events dispatched to an unfocused window — so Return, Backspace and
     * the cursor keys sent through sendKeyEvent() would silently do nothing.
     */
    private class DraftConnection(
        target: android.view.inputmethod.InputConnection,
        private val edit: android.widget.EditText,
    ) : android.view.inputmethod.InputConnectionWrapper(target, true) {
        override fun sendKeyEvent(event: android.view.KeyEvent): Boolean {
            if (event.action != android.view.KeyEvent.ACTION_DOWN) return true
            val text = edit.text
            val start = minOf(edit.selectionStart, edit.selectionEnd).coerceAtLeast(0)
            val end = maxOf(edit.selectionStart, edit.selectionEnd).coerceAtLeast(0)
            val layout = edit.layout
            when (event.keyCode) {
                android.view.KeyEvent.KEYCODE_ENTER, android.view.KeyEvent.KEYCODE_NUMPAD_ENTER -> commitText("\n", 1)
                android.view.KeyEvent.KEYCODE_DEL ->
                    if (start != end) commitText("", 1) else deleteSurroundingTextInCodePoints(1, 0)
                android.view.KeyEvent.KEYCODE_FORWARD_DEL ->
                    if (start != end) commitText("", 1) else deleteSurroundingTextInCodePoints(0, 1)
                android.view.KeyEvent.KEYCODE_DPAD_LEFT ->
                    if (layout != null) android.text.Selection.moveLeft(text, layout) else edit.setSelection((start - 1).coerceAtLeast(0))
                android.view.KeyEvent.KEYCODE_DPAD_RIGHT ->
                    if (layout != null) android.text.Selection.moveRight(text, layout) else edit.setSelection((end + 1).coerceAtMost(text.length))
                android.view.KeyEvent.KEYCODE_DPAD_UP -> if (layout != null) android.text.Selection.moveUp(text, layout)
                android.view.KeyEvent.KEYCODE_DPAD_DOWN -> if (layout != null) android.text.Selection.moveDown(text, layout)
                android.view.KeyEvent.KEYCODE_MOVE_HOME -> if (layout != null) android.text.Selection.moveToLeftEdge(text, layout)
                android.view.KeyEvent.KEYCODE_MOVE_END -> if (layout != null) android.text.Selection.moveToRightEdge(text, layout)
                else -> {
                    val codePoint = event.unicodeChar
                    if (codePoint != 0 && !Character.isISOControl(codePoint)) commitText(String(Character.toChars(codePoint)), 1)
                }
            }
            return true
        }

        // A multi-line draft has no editor action; the action key is a line break.
        override fun performEditorAction(actionCode: Int): Boolean = commitText("\n", 1)
    }

    companion object {
        private val nextImeRequest = java.util.concurrent.atomic.AtomicLong()
        const val PREF_KEYBOARD_HEIGHT_DP = "keyboard_height_dp"
        // [LOCAL-ONLY] Fingers land a little below the key they aim at; the
        // pinyin/English key grid reads each touch this much higher.
        internal const val KEY_TOUCH_OFFSET_DP = 3
        /** Top row is reached for, so lands lower; bottom row is near the thumb's base. */
        internal const val KEY_TOUCH_OFFSET_TOP_DP = 4
        internal const val KEY_TOUCH_OFFSET_BOTTOM_DP = 2
        internal const val LATIN_PANEL_TOP_PADDING_DP = 4
        /** [LOCAL-ONLY] Candidate row height on the pinyin/English and stroke panels (was 36). */
        internal const val CANDIDATE_ROW_HEIGHT_DP = 30
        /** [LOCAL-ONLY] Logo + mode toggle distance from the panel top, the same on every panel (was 8). */
        internal const val PANEL_HEADER_TOP_DP = 6
        internal const val LATIN_PANEL_BOTTOM_PADDING_DP = 3
        /** [LOCAL-ONLY] Upward travel that turns a key press into its swipe-up symbol/digit (all panels). Was 10dp. */
        internal const val SWIPE_UP_THRESHOLD_DP = 20
        const val DEFAULT_KEYBOARD_HEIGHT_DP = 300
        const val MIN_KEYBOARD_HEIGHT_DP = 220
        const val MAX_KEYBOARD_HEIGHT_DP = 420
        const val PREF_KEYBOARD_RAISE_DP = "keyboard_raise_dp"
        const val DEFAULT_KEYBOARD_RAISE_DP = 0
        const val MIN_KEYBOARD_RAISE_DP = 0
        const val MAX_KEYBOARD_RAISE_DP = 120

        fun panelHeightDp(context: android.content.Context): Int {
            return context.getSharedPreferences("openless_ime_ui", android.content.Context.MODE_PRIVATE)
                .getInt(PREF_KEYBOARD_HEIGHT_DP, DEFAULT_KEYBOARD_HEIGHT_DP)
                .coerceIn(MIN_KEYBOARD_HEIGHT_DP, MAX_KEYBOARD_HEIGHT_DP)
        }

        fun panelHeightPx(context: android.content.Context): Int {
            return (panelHeightDp(context) * context.resources.displayMetrics.density).toInt()
        }

        fun raiseHeightDp(context: android.content.Context): Int {
            return context.getSharedPreferences("openless_ime_ui", android.content.Context.MODE_PRIVATE)
                .getInt(PREF_KEYBOARD_RAISE_DP, DEFAULT_KEYBOARD_RAISE_DP)
                .coerceIn(MIN_KEYBOARD_RAISE_DP, MAX_KEYBOARD_RAISE_DP)
        }

        fun raiseHeightPx(context: android.content.Context): Int {
            return (raiseHeightDp(context) * context.resources.displayMetrics.density).toInt()
        }

        private const val SILENCE_LEVEL_THRESHOLD = 0.02f
        private const val SILENCE_CHECK_DELAY_MS = 3000L
        private const val BACKEND_HEARTBEAT_INTERVAL_MS = 6000L
        // How long a transient confirmation (已上屏/已完成/已撤销) stays up
        // before settling back to "点击开始说话" — see scheduleRevertToIdle().
        private const val DONE_TO_IDLE_DELAY_MS = 2000L
        // quickNoteDictation()'s own "笔记已记录" confirmation — shorter
        // than DONE_TO_IDLE_DELAY_MS per product request, since there's no
        // undo/redo/edit row to give the user time to read (quick note
        // never inserts anything).
        private const val QUICK_NOTE_CONFIRMATION_DELAY_MS = 1000L
        // Not a hard "show exactly N" cap — the candidate bar is a
        // HorizontalScrollView (see latinPanel.buildEnglishCandidateBar()), so this
        // just bounds how many the provider bothers ranking/returning per
        // keystroke; comfortably more than can fit on screen at once so
        // scrolling actually reveals more real options.
        internal const val ENGLISH_CANDIDATE_QUERY_LIMIT = 10
        internal const val DOUBLE_SPACE_WINDOW_MS = 500L
        // clipboardPanel.buildClipboardView()'s "recent clips" strip. Originally 92dp for
        // 4 equal-weight rows + 5 divider lines (dp(1) each), raised ~1.2x
        // to 109dp per user request: (92-5)/4=21.75dp/row * 1.2 = 26.1,
        // 26.1*4+5=109.4 -> 109. Then reduced from 4 rows to 3 (also per
        // user request) WITHOUT changing this total — 3 rows only need 4
        // dividers, not 5, so the freed divider's dp plus the freed row's
        // own share both land back on the remaining 3: (109-4)/3=35dp/row,
        // up from 26dp. The button grid below needs no matching change —
        // it's already LinearLayout.LayoutParams(.., 0, 1f), i.e. "whatever
        // space is left after this strip's fixed height," so it grows or
        // shrinks on its own the moment this constant or the row count
        // changes.
        /** [LOCAL-ONLY] Clipboard panel: key row height (incl. gaps), half the 4dp key gap, list row height. */
        internal const val CLIP_KEY_ROW_DP = 40
        internal const val CLIP_KEY_HALF_GAP_DP = 2
        internal const val CLIP_ROW_DP = 36
        internal const val CLIP_TEXT_KEY_SP = 18f
        // Swipe-up symbol hint, any LETTERS-layer row (latinPanel.buildEnglishCharKey())
        // — its own independent TextView pinned to the key's top edge, so
        // these are absolute sizes, not a ratio of the 22sp letter below
        // it. Small and close to the top by design; tune these two numbers
        // directly. Shared by row1's digits and row2/row3's punctuation so
        // all three rows read as one consistent hint style.
        internal const val SWIPE_SYMBOL_HINT_TEXT_SIZE_SP = 11f
        internal const val SWIPE_SYMBOL_HINT_TOP_PADDING_DP = 2
        // Same hue family as OpenLessOverlayService's OverlayVisualState
        // (recording/processing), plus a light-green "ready" and an amber
        // "link issue" that overlay doesn't have.
        private val LINK_COLOR_READY = Color.rgb(134, 239, 172)
        // Ready, and the next dictation runs on the local model (asrRoute).
        private val LINK_COLOR_READY_LOCAL = Color.rgb(21, 128, 61)
        // Ready, local model and raw output: no usable polish channel or no network.
        private val LINK_COLOR_READY_LOCAL_RAW = Color.rgb(241, 245, 249)
        private val LINK_COLOR_RECORDING = Color.rgb(244, 63, 94)
        // Recording with rawModeArmed set (mic swipe-up: skip LLM polish on
        // stop) — distinct orange so glancing at the dot tells the two
        // recording states apart without reading any text.
        internal val LINK_COLOR_RECORDING_RAW = Color.rgb(249, 115, 22)
        // Recording with quickNoteArmed set (mic swipe-left: end the
        // dictation and archive it as a standalone note instead of
        // inserting) — green, the same treatment LINK_COLOR_RECORDING_RAW
        // gets for its own swipe-up gesture.
        internal val LINK_COLOR_QUICK_NOTE = Color.rgb(34, 197, 94)
        // Recording with cloudNoteArmed set (mic swipe-right: end the dictation
        // and POST the verbatim transcript to the configured webhook
        // instead of inserting anything) — red, the third accent alongside
        // LINK_COLOR_RECORDING_RAW's orange and LINK_COLOR_QUICK_NOTE's
        // green.
        internal val LINK_COLOR_CLOUD_NOTE = Color.rgb(239, 68, 68)
        // How far on either side of the host caret an edited text's original is looked for.
        private const val HOST_SEARCH_REACH = 4000
        private val LINK_COLOR_PROCESSING = Color.rgb(56, 189, 248)
        private val LINK_COLOR_ISSUE = Color.rgb(250, 204, 21)
        // Ready is the state the indicator sits in almost all the time, so
        // its pulse is slower/gentler ("breathing") than the other, more
        // urgent states — which keep the original brisker cadence.
        private const val BACKEND_LINK_PULSE_DURATION_MS = 900L
        private const val BACKEND_LINK_READY_PULSE_DURATION_MS = 1800L

        @Volatile
        private var lastHeartbeatElapsedRealtime = 0L
        @Volatile
        private var lastHeartbeatReady: Boolean? = null

        /** Runtime/heartbeat state shown in native keyboard settings for diagnosis. */
        fun backendDebugSnapshot(): String {
            val service = activeInstance?.get()
                ?: return "ime=none heartbeat=none"
            val heartbeat = lastHeartbeatReady?.let { if (it) "ready" else "not-ready" } ?: "none"
            val ageMs = if (lastHeartbeatElapsedRealtime == 0L) {
                -1L
            } else {
                (android.os.SystemClock.elapsedRealtime() - lastHeartbeatElapsedRealtime).coerceAtLeast(0L)
            }
            return "ime=present recording=${service.recording} processing=${service.processing} " +
                "backend=${heartbeat} ageMs=$ageMs indicator=${service.backendLinkIndicator != null}"
        }

        /**
         * Opts a view out of Android's system gesture navigation (back/home
         * edge swipes) so our own in-keyboard swipe gestures aren't preempted
         * by the OS, which otherwise reads as the IME window flickering
         * closed and reopening under the user's finger.
         */
        fun excludeFromSystemGestures(view: View) {
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return
            view.addOnLayoutChangeListener { v, left, top, right, bottom, _, _, _, _ ->
                if (right > left && bottom > top) {
                    v.systemGestureExclusionRects = listOf(android.graphics.Rect(0, 0, right - left, bottom - top))
                }
            }
        }

        @Volatile
        private var activeInstance: java.lang.ref.WeakReference<OpenLessImeService>? = null

        /**
         * Whether the input panel is actually on screen right now — checked by
         * OpenLessBackendWarmupActivity.launchWarmup() right before it steals
         * the foreground, so it knows afterward whether restoring the panel is
         * even meaningful (see requestInputPanelAfterWarmup()'s doc comment).
         */
        fun isInputPanelCurrentlyShown(): Boolean {
            val service = activeInstance?.get() ?: return false
            return service.isInputViewShown
        }

        /**
         * Re-open the IME after the one-time backend Activity gives focus
         * back — but only when there is still a real, keyboard-wanting field
         * focused at fire time. Without this check, a warmup silently
         * triggered by an unrelated onStartInput() (e.g. Camera/Dialer
         * momentarily focusing their own non-text-entry views) or by the
         * periodic backend heartbeat could force the panel open over
         * whatever app the user has since switched to — up to ~500ms after
         * the original trigger (120ms launch delay + 180ms self-background +
         * this call's own delay), plenty of time to have left the field, the
         * app, or even backgrounded to the home screen entirely. Callers are
         * additionally expected to only invoke this at all when the panel
         * was visible right before the warmup Activity took focus (see
         * isInputPanelCurrentlyShown()) — this is the second, independent
         * check against the state at the moment of firing.
         */
        fun requestInputPanelAfterWarmup(delayMs: Long = 260L) {
            val service = activeInstance?.get() ?: return
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (activeInstance?.get() === service) {
                    val attribute = service.currentInputEditorInfo
                    if (attribute != null && attribute.inputType != InputType.TYPE_NULL) {
                        service.requestShowSelf(InputMethodManager.SHOW_IMPLICIT)
                    }
                }
            }, delayMs)
        }
    }
}
