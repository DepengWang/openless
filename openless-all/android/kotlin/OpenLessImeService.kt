package com.openless.app

import android.Manifest
import android.content.Context
import android.content.res.Configuration
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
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
import android.text.InputType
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
    // only ever commits a chosen candidate. The 拼音/EN key toggles this
    // (see latinPanel.buildKeyboardView()'s latinToggleKey); the panel/View tree itself
    // is never rebuilt into a second layout for PINYIN — see
    // docs/pinyin-lite/phase-0-audit.md section 7.
    internal enum class LatinInputMode {
        ENGLISH,
        PINYIN;

        fun toggled(): LatinInputMode = if (this == ENGLISH) PINYIN else ENGLISH
    }

    /**
     * [LOCAL-ONLY] The keyboard's own dictation: state, Core request, frames,
     * the last result (DictationSession.kt). The service only answers what it
     * asks through this Host.
     */
    internal val dictation: DictationSession = DictationSession(object : DictationSession.Host {
        override val editorEpoch: Long get() = sessionEpoch
        override fun nowMs(): Long = android.os.SystemClock.elapsedRealtime()
        override fun log(message: String) { android.util.Log.w("OpenLessImeService", message) }
        override fun ui(zh: String, en: String): String = this@OpenLessImeService.ui(zh, en)
        override fun sendCommand(command: ImeCommand): Boolean = sendImeCommand(command)
        override fun captureCursorContext(): AndroidCursorContext? = this@OpenLessImeService.captureCursorContext()
        override fun showStatus(message: String) = updateStatus(message)
        override fun render() = renderVoice()
        override fun showLevel(level: Float) = voicePanel.showAudioLevel(level)
        override fun haptic() = performKeyHaptic()
        override fun postInSession(delayMs: Long, block: () -> Unit) = this@OpenLessImeService.postInSession(delayMs, block)
        override fun invalidateEditorSession(message: String) = invalidateSession(message)
        override fun isBackendReady(): Boolean = backendLink.isBackendReady()
        override fun noteBackendNotReady() = backendLink.onNotReadyAtMicTap()
        override fun recoverBackend() {
            ensureBackendReady()
            backendLink.scheduleBackendReadyRecheck()
        }
        override fun onRecordingStarting() = draftBar.onDictationStarted()
        override fun cloudNoteDestination(): Pair<String, String> {
            val prefs = getSharedPreferences("openless_ime_ui", MODE_PRIVATE)
            return (prefs.getString("key_cloud_note_webhook_url", "") ?: "").trim() to
                (prefs.getString("key_cloud_note_webhook_token", "") ?: "").trim()
        }
        override fun commitText(text: String): Boolean = currentInputConnection?.commitText(text, 1) == true
        override fun onTextDictated(text: String) {
            // [LOCAL-ONLY] Characters you say also count as ones you use (TextUsageFrequency).
            if (personalizedLearningAllowed() && OpenLessAndroidPreferences.strokeUsageEnabled(this@OpenLessImeService)) {
                TextUsageFrequency.of(this@OpenLessImeService).recordDictated(text)
            }
        }
        override fun openCloudNoteDraft(text: String, destination: Pair<String, String>?) = draftBar.openCloudNoteDraft(text, destination)
        override fun submitCloudNote(text: String, destination: Pair<String, String>?, requestId: Long) =
            submitCloudNoteText(text, destination, requestId)
        override fun showCleanupFailedNotice() {
            OpenLessNativeNotice.makeText(this@OpenLessImeService, this@OpenLessImeService.ui("录音清理失败，重新打开应用后重试", "Recording cleanup failed; reopen the app to retry"), Toast.LENGTH_LONG).show()
        }
        override fun hasConnection(): Boolean = currentInputConnection != null
        override fun textBeforeCursor(length: Int): CharSequence? = currentInputConnection?.getTextBeforeCursor(length, 0)
        override fun deleteBeforeCursor(length: Int): Boolean = currentInputConnection?.deleteSurroundingText(length, 0) == true
        override fun cursor(): DictationCursor {
            val connection = currentInputConnection ?: return DictationCursor.UNKNOWN
            val extracted = connection.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0)
            val length = extracted?.text?.length ?: -1
            if (extracted == null || extracted.selectionStart !in 0..length || extracted.selectionEnd !in 0..length) {
                return DictationCursor.UNKNOWN
            }
            return if (extracted.selectionStart != extracted.selectionEnd) DictationCursor.SELECTION else DictationCursor.COLLAPSED
        }
    })

    private fun sendImeCommand(command: ImeCommand): Boolean = try {
        val request = org.json.JSONObject().apply {
            put("action", command.action)
            put("requestId", command.requestId)
            command.sessionId?.let { put("sessionId", it) }
            put("raw", command.raw)
            put("quickNote", command.quickNote)
            put("cloud", command.cloud)
            // Core builds the prompt envelope; only the session's "start" carries the snapshot.
            val cursorContext = command.cursorContext
            if (command.action == "start" && cursorContext != null) {
                cursorContext.packageName?.let { put("frontApp", it) }
                put("cursorBefore", cursorContext.before)
                put("cursorAfter", cursorContext.after)
            }
        }
        val response = org.json.JSONObject(OpenLessNative.nativeImeCommand(request.toString()))
        check(response.optBoolean("ok")) { response.optString("error", "IME command failed") }
        true
    } catch (_: Throwable) {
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

    private fun onImeSessionEvent(json: String) {
        val event = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return
        dictation.onImeEvent(
            ImeSessionEvent(
                kind = event.optString("kind"),
                requestId = event.optLong("requestId"),
                sessionId = event.optString("sessionId"),
                error = event.optString("error"),
                text = event.optString("text"),
                cloud = event.optBoolean("cloud"),
                quickNote = event.optBoolean("quickNote"),
            ),
        )
    }

    /**
     * [LOCAL-ONLY] Editor session token: bumped whenever the target field
     * changes (onStartInput) or goes away (onFinishInput -> invalidateSession).
     * Anything that finishes later than it started checks it, or a finer
     * token of its own, before touching the field or the panel:
     *  - dictation events / cloud-note submit: imeRequestId (the session is
     *    cancelled on every field change, so its result is dropped);
     *  - draft bar callbacks: ImeDraftBar's draftToken;
     *  - English candidate queries: LatinPanel's query epoch (bumped by
     *    resetComposition()); Rime: RimePinyinController's generation;
     *  - delayed UI work: postInSession(), cancelled in onFinishInput;
     *  - key repeat / long press: the press's own session (keyboardKey()).
     */
    internal var sessionEpoch = 0L
    private val sessionHandler = Handler(Looper.getMainLooper())

    /** Runs [block] after [delayMs] unless the editor session changed first (see [sessionEpoch]). */
    private fun postInSession(delayMs: Long, block: () -> Unit) {
        val epoch = sessionEpoch
        sessionHandler.postDelayed({ if (epoch == sessionEpoch) block() }, delayMs)
    }
    /** Accent of whichever gesture mode is armed — orange for Raw, green for Quick notes, red for Cloud notes (including its submit step) — or null for an ordinary dictation. Single source of truth for the status line, the hint row and the link indicator, so they can never disagree on which mode currently owns the color. */
    internal fun armedAccentColor(): Int? = when {
        dictation.rawModeArmed -> LINK_COLOR_RECORDING_RAW
        dictation.quickNoteArmed -> LINK_COLOR_QUICK_NOTE
        dictation.cloudNoteArmed || dictation.cloudNoteSubmitting -> LINK_COLOR_CLOUD_NOTE
        else -> null
    }

    /** True from the start of a recording through the "thinking" step that follows it — the span an armed mode keeps its accent for. */
    private fun dictationInProgress(): Boolean = dictation.dictationInProgress()

    /** Status text color while a recording or thinking prompt is showing — the armed mode's accent, normal otherwise. */
    private fun recordingAccentColor(): Int =
        if (dictationInProgress()) armedAccentColor() ?: statusNormalColor else statusNormalColor
    internal var inputMode = InputMode.VOICE
    internal var traditionalOutput = false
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
    internal var englishUi = false
    internal val simplifiedToTraditional by lazy { Transliterator.getInstance("Hans-Hant") }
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

    // Mirrors whatever's currently in strokeCandidates (word/stroke matches
    // or phrase associations) as plain (label, action) pairs, so the "show
    // more" overlay can replay the exact same set without duplicating the
    // stroke-match vs. association branching logic.
    internal var candidateOverlayEntries: List<Pair<String, () -> Unit>> = emptyList()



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
        backendLink.startRuntimeService()
        // Load the offline stroke dictionary and the (much larger, ~220k-
        // phrase) association dictionary while the IME is idle — the latter
        // used to load lazily on whichever word's commit was the first to
        // ever need an association, which is exactly the moment a user is
        // sitting there waiting for the candidate row to update.
        strokeController.preloadAsync()
        clipboardManager.addPrimaryClipChangedListener(clipboardHistoryListener)
        backendLink.startHeartbeat()
    }

    override fun onDestroy() {
        dictation.cancelRequest()
        if (activeInstance?.get() === this) {
            activeInstance = null
        }
        if (OpenLessOverlayBridge.imeListener === this) {
            OpenLessOverlayBridge.imeListener = null
            OpenLessOverlayBridge.imeSessionListener = null
        }
        backendLink.stopHeartbeat()
        clipboardManager.removePrimaryClipChangedListener(clipboardHistoryListener)
        backendLink.stopRuntimeService()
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
        backendLink.startRuntimeService()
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
        return draftBar.wrapWithDraftBar(view)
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
     * right, -1 = from the left) — used for toggle-segment taps so the
     * transition reads as a move along the toggle, not an instant swap. Only the content BELOW the header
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
        val keyboard = (newView as? ImeDraftBar.DraftHost)?.keyboard ?: newView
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


    // Tapping a toggle segment slides the new panel in
    // (refreshInputView(slideDirection)) — direction follows the segments'
    // own left-to-right InputMode.entries order (see ModeToggle.onDraw()),
    // so a segment to the right slides in from the right. Tapping the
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
                val logoTint = imeColors.logoTint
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
        wrapper.addView(
            backendLink.buildIndicator(),
            LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginStart = dp(5) },
        )
        return wrapper
    }

    /**
     * [LOCAL-ONLY] The one way a key opens the Voice panel (stroke "0" and letter
     * Space long-press with [startRecording], the stroke number page's voice key
     * without): the same full mode switch as the toggle, so every panel resets.
     */
    internal fun openVoicePanel(startRecording: Boolean) {
        selectInputMode(InputMode.VOICE)
        if (startRecording && !dictation.recording) toggleDictation()
    }

    private fun selectInputMode(selected: InputMode, slideDirection: Int? = null) {
        if (dictation.recording || dictation.processing) cancelDictation()
        inputMode = selected
        saveInputMode(selected)
        latinPanel.resetForModeSwitch()
        strokeController.resetForModeSwitch()
        clipboardPanel.resetForModeSwitch()
        if (slideDirection != null) refreshInputView(slideDirection) else refreshInputView()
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
        dictation.cancelRequest()
        draftBar.closeDraft()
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
                    TextUsageFrequency.of(this).recordTyped(text)
                } else {
                    latinPanel.rimePinyinController.associationLearning.reset()
                }
                latinPanel.rimePinyinController.recordCommittedText(text)
                performKeyHaptic()
                true
            } else false
        }
        if (ImeLearningPolicy.isPassword(attribute?.inputType ?: 0) ||
            ImeEditorFieldPolicy.prefersNumeric(attribute?.inputType ?: 0)) {
            // [LOCAL-ONLY, from mainline] Number / phone / date fields open the
            // 123 page. Only for this field: nothing is saved, the next field
            // restores the last panel (restoreInputMode / resetForNewInputSession).
            if (ImeEditorFieldPolicy.prefersNumeric(attribute?.inputType ?: 0)) latinPanel.englishLayer = EnglishLayer.NUMBERS
            inputMode = InputMode.ENGLISH
            latinPanel.latinInputMode = LatinInputMode.ENGLISH
        }
        latinPanel.renderEnglishCandidates(emptyList())
        backendLink.startRuntimeService()
        sessionEpoch++
        dictation.resetForEditor()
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
        if (backendLink.isBackendReady()) backendLink.refreshAsrRoute()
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
        if (draftBar.isOpen && (dictation.recording || dictation.processing)) cancelDictation()
        draftBar.closeDraft()
        super.onFinishInputView(finishingInput)
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK && draftBar.isOpen && isInputViewShown) {
            event.startTracking()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK && draftBar.isOpen && event.isTracking && !event.isCanceled) {
            draftBar.discardDraft()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onFinishInput() {
        // Delayed work for the field that is going away (see postInSession()).
        sessionHandler.removeCallbacksAndMessages(null)
        latinPanel.resetComposition()
        if (draftBar.isOpen && (dictation.recording || dictation.processing)) cancelDictation()
        draftBar.closeDraft()
        dictation.cancelRequest()
        strokeController.resetForNewInputSession()
        if (dictation.recording) {
            dictation.cancelRequest()
        }
        dictation.resetForEditor()
        invalidateSession("输入目标已失效")
        super.onFinishInput()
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
        if (!draftBar.isOpen) latinPanel.invalidateEnglishAutoTextSelection(newSelStart, newSelEnd)
        // Selecting another span must not discard the user's pending undo/redo.
        if (newSelStart < 0 || newSelStart != newSelEnd) return
        dictation.onCursorMoved()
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
        if (draftBar.isOpen) return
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

    /** The mic key. Field checks stay here; the dictation itself is [DictationSession.toggle]. */
    internal fun toggleDictation(initialCloud: Boolean = false) {
        if (dictation.processing) return
        if (isSensitiveField(currentInputEditorInfo)) {
            updateStatus("敏感字段，禁止听写")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            updateStatus("请先授予麦克风权限")
            return
        }
        dictation.toggle(initialCloud)
    }

    internal fun cancelDictation() = dictation.cancel()

    internal fun runNativeAction(action: String, call: () -> Unit) {
        try {
            call()
        } catch (error: Throwable) {
            dictation.settle()
            updateStatus("${action}失败，请打开 OpenLess 后重试")
            android.util.Log.w("OpenLessImeService", "$action native bridge unavailable", error)
        }
    }

    override fun onCapsuleStateChanged(state: String, message: String?, level: Float) {
        onCapsuleStateChangedWithSession(state, message, level, null)
    }

    override fun onCapsuleStateChangedWithSession(state: String, message: String?, level: Float, sessionId: String?) =
        dictation.onFrame(state, message, level, sessionId)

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
        recording = dictation.recording,
        // The Cloud notes submit shows the same thinking dots as the step
        // before it, even though `processing` itself is already false.
        processing = dictation.processing || dictation.cloudNoteSubmitting,
        rawModeActive = dictation.rawModeArmed,
        quickNoteActive = dictation.quickNoteArmed,
        cloudNoteActive = dictation.cloudNoteArmed || dictation.cloudNoteSubmitting,
        linkWarning = dictation.voiceLinkWarningText,
        // Not gated on DONE: the next utterance flips the phase almost at once,
        // and the controls must stay while a previous result can still be
        // undone/redone/edited.
        resultControlsVisible = inputMode == InputMode.VOICE && dictation.lastDictationText != null,
        // A dictation made into an open draft can still be undone there, but
        // not edited in a second draft on top of the first.
        editVisible = !draftBar.isOpen,
        resultUndone = dictation.dictationTextUndone,
    )

    /** Re-renders the voice panel from [voiceUiState] (a no-op while it is not built). */
    internal fun renderVoice() = voicePanel.render(voiceUiState())

    internal fun updateStatus(message: String) {
        currentMessage = message
        renderVoice()
        backendLink.updateBackendLinkIndicator()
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
            dictationInProgress() && dictation.rawModeArmed -> ui("原样转写", "Raw Mode")
            dictationInProgress() && dictation.quickNoteArmed -> ui("速记模式", "Quick notes")
            dictationInProgress() && dictation.cloudNoteArmed && dictation.cloudNoteReviewArmed -> ui("云笔记 · 发送前编辑", "Cloud notes · edit before sending")
            dictation.phase == VoicePhase.SPEAKING && dictation.cloudNoteArmed -> ui("云笔记 · 上划编辑后发送", "Cloud notes · swipe up to edit first")
            dictationInProgress() && (dictation.cloudNoteArmed || dictation.cloudNoteSubmitting) -> ui("云笔记", "Cloud notes")
            else -> ui("上划RAW · 左划速记 · 右划云笔记", "Up: Raw · Left: Quick notes · Right: Cloud notes")
        }
    }

    /** Same orange/green/red as the status line's own Raw/Quick-notes/Cloud-notes coloring and every other indicator for each mode (VoiceButton's armed pill/waveform/dots) — muted gray otherwise. */
    internal fun rawModeHintColor(): Int {
        val armedAccent = if (dictationInProgress()) armedAccentColor() else null
        return armedAccent ?: imeColors.voiceHint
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

    /**
     * Every key, candidate, backspace and dictation commit in this service
     * writes through currentInputConnection. While a draft is up that is the
     * draft box, never the host app's field — and never a fallback to the
     * host connection, even if the draft's own one is unavailable (see
     * ImeDraftBar.inputConnection()).
     */
    override fun getCurrentInputConnection(): android.view.inputmethod.InputConnection? =
        if (draftBar.isOpen) draftBar.inputConnection() else super.getCurrentInputConnection()

    /** The host app's field, also while a draft has taken over currentInputConnection. */
    internal fun hostInputConnection(): android.view.inputmethod.InputConnection? = super.getCurrentInputConnection()

    /** [LOCAL-ONLY] The draft bar (cloud note review, dictation edit): ImeDraftBar.kt. */
    internal val draftBar = ImeDraftBar(this)

    /** [LOCAL-ONLY] Backend link: heartbeat, status dot, recognizer route, runtime service (ImeBackendLink.kt). */
    internal val backendLink = ImeBackendLink(this)

    /** Shows/hides and relabels the undo↔redo toggle and edit button for the last dictation result. */
    internal fun updateDictationResultControls() {
        renderVoice()
    }

    internal fun toggleUndoRedoDictation() = dictation.toggleUndoRedo()

    /** Status phase and line; owned by the dictation (see [DictationSession.setPhase]). */
    internal fun setState(nextState: VoicePhase, message: String, revertDelayMs: Long = DictationSession.DONE_TO_IDLE_DELAY_MS) =
        dictation.setPhase(nextState, message, revertDelayMs)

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
                    message.contains("失败") || dictation.phase == VoicePhase.ERROR -> "Dictation failed. Please try again."
                    dictation.phase == VoicePhase.THINKING -> "Thinking"
                    dictation.phase == VoicePhase.SPEAKING -> "Tap again to finish"
                    dictation.phase == VoicePhase.DONE -> "Done"
                    else -> "Tap to speak"
                }
            } else message
        }
    }

    internal fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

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
        internal const val HOST_SEARCH_REACH = 4000
        /** Runtime/heartbeat state shown in native keyboard settings for diagnosis. */
        fun backendDebugSnapshot(): String {
            val service = activeInstance?.get()
                ?: return "ime=none heartbeat=none"
            val heartbeat = ImeBackendLink.lastHeartbeatReady?.let { if (it) "ready" else "not-ready" } ?: "none"
            val ageMs = if (ImeBackendLink.lastHeartbeatElapsedRealtime == 0L) {
                -1L
            } else {
                (android.os.SystemClock.elapsedRealtime() - ImeBackendLink.lastHeartbeatElapsedRealtime).coerceAtLeast(0L)
            }
            return "ime=present recording=${service.dictation.recording} processing=${service.dictation.processing} " +
                "backend=${heartbeat} ageMs=$ageMs indicator=${service.backendLink.hasIndicator}"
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
