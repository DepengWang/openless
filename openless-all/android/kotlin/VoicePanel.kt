package com.openless.app

import android.widget.Toast
import com.openless.app.OpenLessImeService.Companion.LINK_COLOR_CLOUD_NOTE
import com.openless.app.OpenLessImeService.Companion.LINK_COLOR_QUICK_NOTE
import com.openless.app.OpenLessImeService.Companion.LINK_COLOR_RECORDING_RAW
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * [LOCAL-ONLY] Voice panel and its footer / dictation result overlay. Moved out of OpenLessImeService unchanged; each
 * function body runs with the service as receiver.
 */
internal class VoicePanel(private val service: OpenLessImeService) {
    /** Voice panel + floating dictation-result overlay (former onCreateInputView body). */
    internal fun buildVoiceInputView(): View = with(service) {
        val panel = SwipeModeContainer(this) { direction -> swipeInputMode(direction) }.apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, keyboardPanelHeightPx())
            minimumHeight = keyboardPanelHeightPx()
            setPadding(dp(16), dp(OpenLessImeService.PANEL_HEADER_TOP_DP), dp(16), dp(4))
            setBackgroundColor(palette.panel)
            clipChildren = false
            clipToPadding = false
        }
        panel.addView(buildVoiceHeader(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(38),
        ))
        // [LOCAL-ONLY] On a light panel the skin's hint color, which keeps 4.5:1 contrast.
        statusNormalColor = palette.hint?.takeIf { !darkPanel } ?: tone(Color.rgb(190, 190, 190), Color.rgb(110, 110, 115))
        // A rebuilt panel starts without the mic warning, as before; the next
        // recording event re-raises it if the mic is still silent.
        voiceLinkWarningText = null
        status = TextView(this).apply {
            text = displayStatus(currentMessage)
            textSize = 16f
            if (englishUi) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = android.view.Gravity.CENTER
            setTextColor(statusNormalColor)
        }
        // [LOCAL-ONLY] The status line no longer has its own row at the top:
        // it joins the mic and the swipe hint as one centred group (below).

        voiceButton = VoiceButton(this, darkPanel, palette).apply {
            isClickable = true
            setOnClickListener { toggleDictation() }
            contentDescription = ui("OpenLess 语音听写", "OpenLess dictation")
            // All four swipe gestures follow the same pattern: a LIVE
            // boolean re-evaluated every ACTION_MOVE (not a one-way latch),
            // a matching live visual on VoiceButton (idle capsule orange for
            // swipe-up-to-raw / green for swipe-left-to-quick-notes / red for
            // swipe-right-to-cloud-notes, waveform light red for swipe-down-to-
            // cancel — all four ease back the moment the finger drops back
            // below their own threshold), a single haptic tick on every
            // crossing in either direction, and the actual action (cancel /
            // enter raw mode / enter quick-notes mode / enter cloud-notes mode)
            // only committed on release, gated on whichever one is still
            // active at that instant. Nothing commits mid-drag — swipe down
            // used to cancel the moment the threshold was first crossed
            // during the move, but that gave no chance to back out of an
            // accidental trigger, same reasoning as the swipe-up threshold's
            // own move-to-release change earlier.
            //
            // requestDisallowInterceptTouchEvent is still claimed
            // unconditionally on DOWN (not only once a threshold is
            // crossed), matching latinPanel.buildEnglishCharKey()'s same fix earlier
            // this session: without it, a downward drag here is
            // indistinguishable from the enclosing SwipeModeContainer's own
            // "long downward drag dismisses the keyboard" gesture, and that
            // ancestor can steal the sequence before our own dp(30) check
            // ever sees the full distance.
            var downX = 0f
            var downY = 0f
            var swipeUpActive = false
            var swipeDownActive = false
            // Same shape as swipeUpActive (no `recording` gate on the MOVE
            // check — armable both from idle and mid-recording), just on the
            // horizontal axis — see cloudNoteArmed's own doc comment for what
            // release does in each case.
            var swipeRightActive = false
            // Same shape again, mirrored to the other horizontal direction —
            // see quickNoteArmed's own doc comment for what release does.
            var swipeLeftActive = false
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.x
                        downY = event.y
                        swipeUpActive = false
                        swipeDownActive = false
                        swipeRightActive = false
                        swipeLeftActive = false
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (recording) {
                            val active = event.y - downY >= dp(30)
                            if (active != swipeDownActive) {
                                swipeDownActive = active
                                voiceButton?.armedForCancel = active
                                performKeyHaptic()
                            }
                        }
                        val active = downY - event.y >= dp(30)
                        if (active != swipeUpActive) {
                            swipeUpActive = active
                            // Mid Cloud-notes recording a swipe up asks for the
                            // draft editor, not Raw — keep the orange preview off.
                            voiceButton?.armedForRawSwipe = active && !(recording && (cloudNoteArmed || pendingCloudArm))
                            // One tick every time the threshold is
                            // crossed, either direction — entering AND
                            // leaving the armed zone both get felt, not
                            // just the eventual release.
                            performKeyHaptic()
                        }
                        val activeRight = event.x - downX >= dp(30)
                        if (activeRight != swipeRightActive) {
                            swipeRightActive = activeRight
                            voiceButton?.armedForCloudNote = activeRight
                            performKeyHaptic()
                        }
                        val activeLeft = downX - event.x >= dp(30)
                        if (activeLeft != swipeLeftActive) {
                            swipeLeftActive = activeLeft
                            voiceButton?.armedForQuickNote = activeLeft
                            performKeyHaptic()
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        if (swipeDownActive) {
                            performDoubleKeyHaptic()
                            cancelDictation()
                        } else if (swipeUpActive) {
                            if (recording && (cloudNoteArmed || pendingCloudArm)) {
                                // Ends the recording right here; the result opens
                                // in the draft bar instead of being sent. The
                                // click that may follow this release is a no-op:
                                // toggleDictation() ignores taps while processing.
                                cloudNoteReviewArmed = true
                                performDoubleKeyHaptic()
                                toggleDictation()
                            } else if (recording && !rawModeArmed) {
                                rawModeArmed = true
                                performDoubleKeyHaptic()
                                updateStatus(currentMessage)
                            } else if (!recording && !processing) {
                                toggleDictation()
                                if (recording) {
                                    rawModeArmed = true
                                    performDoubleKeyHaptic()
                                    updateStatus(currentMessage)
                                }
                            }
                        } else if (swipeRightActive) {
                            if (recording && !cloudNoteArmed) {
                                cloudNoteArmed = true
                                performDoubleKeyHaptic()
                                updateStatus(currentMessage)
                            } else if (!recording && !processing) {
                                toggleDictation(initialCloud = true)
                                if (recording) {
                                    cloudNoteArmed = true
                                    performDoubleKeyHaptic()
                                    updateStatus(currentMessage)
                                }
                            }
                        } else if (swipeLeftActive) {
                            if (recording && !quickNoteArmed) {
                                quickNoteArmed = true
                                performDoubleKeyHaptic()
                                updateStatus(currentMessage)
                            } else if (!recording && !processing) {
                                toggleDictation()
                                if (recording) {
                                    quickNoteArmed = true
                                    performDoubleKeyHaptic()
                                    updateStatus(currentMessage)
                                }
                            }
                        }
                        swipeUpActive = false
                        swipeDownActive = false
                        swipeRightActive = false
                        swipeLeftActive = false
                        voiceButton?.armedForRawSwipe = false
                        voiceButton?.armedForCancel = false
                        voiceButton?.armedForQuickNote = false
                        voiceButton?.armedForCloudNote = false
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        swipeUpActive = false
                        swipeDownActive = false
                        swipeRightActive = false
                        swipeLeftActive = false
                        voiceButton?.armedForRawSwipe = false
                        voiceButton?.armedForCancel = false
                        voiceButton?.armedForQuickNote = false
                        voiceButton?.armedForCloudNote = false
                    }
                }
                false
            }
        }
        // FrameLayout, not LinearLayout: voiceButton is centered purely by
        // its own Gravity.CENTER, independent of whatever else shares this
        // holder — a LinearLayout would instead center the *whole stack* of
        // children as one block, which pushed the mic icon itself upward
        // (away from the status line above) once voiceRawHint became a
        // permanently-participating sibling instead of an occasional one.
        // voiceRawHint/voiceLinkWarning use that same CENTER anchor plus a
        // fixed topMargin, so they sit a fixed distance below the mic
        // without perturbing its own position at all.
        val buttonHolder = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            clipChildren = false
            clipToPadding = false
        }
        buttonHolder.addView(voiceButton!!, FrameLayout.LayoutParams(dp(176), dp(72), android.view.Gravity.CENTER))
        // [LOCAL-ONLY] Prompt, mic and swipe hint form one centred group: the
        // prompt sits a fixed 12dp above the mic capsule (36dp half height),
        // the hint 12dp below it, all anchored on the mic's own centre.
        buttonHolder.addView(status!!, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.CENTER,
        ).apply { bottomMargin = dp(36 + 12 + 11) })

        // Small companion hint — deliberately muted (low size + alpha) so it
        // doesn't compete with "Tap to speak" for attention, but
        // discoverable enough that a user notices the three swipe gestures
        // exist at all. Sits just above the footer row (right above the
        // Return key, which is horizontally centered there the same way
        // this hint is) rather than directly under the mic — out of the way
        // of the mic capsule and its own waveform/pill animations, but still
        // close enough to read while a hand hovers over the mic. Tap or
        // long-press explains what Raw mode actually does via a Toast,
        // rather than building a dedicated tooltip bubble for a single
        // one-off explanation. Hidden entirely while recording/thinking in
        // an ordinary (non-Raw) dictation — see rawModeHintVisible() —
        // since at that point it's neither teaching a still-relevant
        // gesture nor confirming anything, just noise.
        val rawModeTooltip = ui("Raw模式，语音原样转写，不做AI润色整理", "Raw mode, verbatim transcription without AI polishing")
        voiceRawHint = TextView(this).apply {
            text = rawModeHintText()
            textSize = 11f
            if (englishUi) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = android.view.Gravity.CENTER
            setTextColor(rawModeHintColor())
            visibility = if (rawModeHintVisible()) View.VISIBLE else View.GONE
            isClickable = true
            setOnClickListener { OpenLessNativeNotice.makeText(service, rawModeTooltip, Toast.LENGTH_SHORT).show() }
            setOnLongClickListener {
                OpenLessNativeNotice.makeText(service, rawModeTooltip, Toast.LENGTH_SHORT).show()
                true
            }
        }
        buttonHolder.addView(
            voiceRawHint,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.CENTER,
            ).apply {
                topMargin = dp(36 + 12 + 8)
            },
        )
        voiceLinkWarning = TextView(this).apply {
            text = ui("检测到麦克风无声音，点击重启应用", "No mic audio detected — tap to restart the app")
            textSize = 16f
            if (englishUi) {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            } else {
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            gravity = android.view.Gravity.CENTER
            setTextColor(Color.rgb(255, 90, 90))
            setPadding(dp(12), 0, dp(12), 0)
            visibility = View.GONE
            isClickable = true
            setOnClickListener { restartApp() }
        }
        buttonHolder.addView(
            voiceLinkWarning,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, android.view.Gravity.CENTER).apply {
                // Below where the Raw hint sits, so the two never overlap on
                // the rare occasion both are visible at once (Raw-armed
                // recording with a simultaneous mic-silence warning).
                topMargin = dp(36 + 12 + 16 + 12 + 11)
            },
        )
        panel.addView(buttonHolder, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f,
        ))

        panel.addView(buildVoiceFooter(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(84),
        ))

        // The undo/redo/edit controls float over the panel instead of taking
        // a reserved slot in its own layout — that way showing or hiding
        // them can never nudge the mic (or anything else) out of its
        // original centered position, regardless of visibility state.
        val overlayHost = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, keyboardPanelHeightPx())
        }
        overlayHost.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlayHost.addView(buildDictationResultOverlay(), FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.BOTTOM,
        ).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
            // Panel's own bottom padding (4dp) + footer height (84dp) + a
            // small gap (6dp), so this lands just above @ and backspace.
            bottomMargin = dp(4) + dp(84) + dp(6)
        })
        return overlayHost
    }

    /** Flat pill fill (no elevation) shared by every footer-row button — @, return, backspace, undo/redo, edit. */
    internal fun flattenFooterButton(view: TextView, height: Int): Unit = with(service) {
        view.elevation = 0f
        view.translationZ = 0f
        // A single flat fill, not roundedButton()'s layered "keycap" look
        // (gradient face + exposed darker step) — genuinely flat, matching
        // the mic capsule's own plain drawRoundRect fill exactly.
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = (height / 2).toFloat()
            // [LOCAL-ONLY] A Cherry skin uses its key color, so the key text keeps its contrast.
            setColor(palette.footerKey ?: palette.functionKey ?: if (palette.keyFace != null) palette.key else tone(Color.rgb(60, 60, 60), Color.rgb(225, 225, 228)))
        }
    }

    /** @ / return / backspace — the plain footer row, unaffected by the undo/redo/edit overlay above it. */
    internal fun buildVoiceFooter(): LinearLayout = with(service) {
        val footerButtonHeight = dp(48)
        val footer = LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val atButton = keyboardKey("@", 1f, action = { currentInputConnection?.commitText("@", 1) }).apply {
            textSize = 20f
            contentDescription = ui("输入 @", "Insert at sign")
            layoutParams = LinearLayout.LayoutParams(dp(84), footerButtonHeight)
            flattenFooterButton(this, footerButtonHeight)
        }
        // [LOCAL-ONLY] The shared Return icon, as on every panel (drawEditKeyIcon()).
        val returnButton = keyboardKey("↵", 1f, action = { sendEnterKey() }).apply {
            contentDescription = ui("回车", "Return")
            layoutParams = LinearLayout.LayoutParams(dp(120), footerButtonHeight)
            flattenFooterButton(this, footerButtonHeight)
        }
        val backspaceButton = keyboardKey(
            "⌫",
            1f,
            action = { deleteBackward() },
            repeatOnLongPress = true,
            repeatAction = { deleteBackward() },
        ).apply {
            textSize = 22f
            contentDescription = ui("退格", "Backspace")
            layoutParams = LinearLayout.LayoutParams(dp(84), footerButtonHeight)
            flattenFooterButton(this, footerButtonHeight)
        }
        val returnHolder = LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER
            addView(returnButton)
        }
        footer.addView(atButton)
        footer.addView(returnHolder, LinearLayout.LayoutParams(0, dp(84), 1f))
        footer.addView(backspaceButton)
        return footer
    }

    /**
     * Undo/redo + edit controls for the last dictation result, same size and
     * style as the footer's @/backspace keys. Built standalone (not part of
     * buildVoiceFooter()'s layout flow) so it can be positioned as a
     * FrameLayout overlay above the footer — showing or hiding it can never
     * shift the mic or footer since it never occupies space in their own
     * LinearLayout.
     */
    internal fun buildDictationResultOverlay(): View = with(service) {
        val footerButtonHeight = dp(48)
        undoRedoButton = keyboardKey("✕", 1f, action = { toggleUndoRedoDictation() }).apply {
            textSize = 20f
            contentDescription = ui("撤销本次听写结果", "Undo this dictation")
            layoutParams = LinearLayout.LayoutParams(dp(84), footerButtonHeight)
            flattenFooterButton(this, footerButtonHeight)
        }
        editResultButton = keyboardKey("✎", 1f, action = { openDictationEditDraft(requireSelection = false) }).apply {
            textSize = 20f
            contentDescription = ui("编辑听写结果", "Edit dictation result")
            layoutParams = LinearLayout.LayoutParams(dp(84), footerButtonHeight)
            flattenFooterButton(this, footerButtonHeight)
        }
        val row = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        row.addView(undoRedoButton!!, LinearLayout.LayoutParams(dp(84), footerButtonHeight))
        row.addView(View(this), LinearLayout.LayoutParams(0, footerButtonHeight, 1f))
        row.addView(editResultButton!!, LinearLayout.LayoutParams(dp(84), footerButtonHeight))
        dictationResultRow = row
        updateDictationResultControls()
        return row
    }

    // [LOCAL-ONLY] Moved from OpenLessImeService: state and logic this panel owns.

    /** The single place voice panel views are written from service state (see VoiceUiState). */
    internal fun render(state: VoiceUiState) {
        status?.text = state.statusText
        status?.setTextColor(state.statusColor)
        voiceRawHint?.text = state.hintText
        voiceRawHint?.setTextColor(state.hintColor)
        voiceRawHint?.visibility = if (state.hintVisible) View.VISIBLE else View.GONE
        voiceButton?.isRecording = state.recording
        voiceButton?.isProcessing = state.processing
        // Re-pushed on every render: a panel rebuild mid-dictation (a draft
        // opening or closing, a mode switch) hands us a fresh VoiceButton.
        voiceButton?.rawModeActive = state.rawModeActive
        voiceButton?.quickNoteActive = state.quickNoteActive
        voiceButton?.cloudNoteActive = state.cloudNoteActive
        voiceLinkWarning?.let { warning ->
            if (state.linkWarning == null) {
                warning.visibility = View.GONE
            } else {
                warning.text = state.linkWarning
                warning.visibility = View.VISIBLE
            }
        }
        // An overlay above the footer, so GONE never shifts the mic or footer.
        dictationResultRow?.visibility = if (state.resultControlsVisible) View.VISIBLE else View.GONE
        editResultButton?.visibility = if (state.editVisible) View.VISIBLE else View.INVISIBLE
        undoRedoButton?.text = if (state.resultUndone) "↻" else "✕"
        undoRedoButton?.contentDescription = if (state.resultUndone) {
            service.ui("重做本次听写结果", "Redo this dictation")
        } else {
            service.ui("撤销本次听写结果", "Undo this dictation")
        }
    }

    /** Per-frame mic level, outside VoiceUiState on purpose (see its doc). */
    internal fun showAudioLevel(level: Float) {
        voiceButton?.audioLevel = level
    }
    internal var status: TextView? = null
    internal var voiceRawHint: TextView? = null
    internal var voiceButton: VoiceButton? = null
    // Silence-detection for the main voice panel: if the mic capture never
    // reports a meaningful level for a while after recording starts, the
    // audio link is probably broken upstream (muted mic, dead capture
    // session, etc.) even though the UI otherwise looks like it's recording.
    internal var voiceLinkWarning: TextView? = null
    internal var undoRedoButton: TextView? = null
    internal var editResultButton: TextView? = null
    // The row holding undoRedoButton/editResultButton, toggled as a whole so
    // it stays visible any time there's a result to act on (not just while
    // state == VoicePhase.DONE), directly above the @/backspace footer row.
    internal var dictationResultRow: LinearLayout? = null
}

internal class VoiceButton(context: android.content.Context, private val darkTheme: Boolean, palette: ImePalette) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    // Panel's own dark-theme background is rgb(48,48,48); this reads
    // 12/255 lighter (tried 6 — too subtle to tell apart from the panel
    // — then 24, which read as too strong; 12 is the settled value).
    // [LOCAL-ONLY] Derived from the skin's panel color (classic: 48 -> 60 dark, 242 -> 225 light).
    // [LOCAL-ONLY] A palette may set the idle mic capsule directly.
    private val idlePillColor = palette.micPill ?: palette.panel.let { p ->
        val d = if (darkTheme) 12 else -17
        Color.rgb((Color.red(p) + d).coerceIn(0, 255), (Color.green(p) + d).coerceIn(0, 255), (Color.blue(p) + d).coerceIn(0, 255))
    }
    private val idleIconColor = palette.polish?.micIcon ?: palette.iconOnKey ?: if (darkTheme) Color.WHITE else Color.rgb(60, 60, 64)
    // [LOCAL-ONLY] Polish: outline of the idle capsule (null = none).
    private val idleOutlineColor: Int? = palette.polish?.micStroke
    // Match the raw-mode recording indicator exactly, so the swipe-up
    // preview and the resulting raw recording state use one consistent
    // orange-yellow accent.
    private val swipeArmedPillColor = LINK_COLOR_RECORDING_RAW
    // Same idea, for the swipe-left-to-Note gesture's own idle-pill
    // preview — see armedForQuickNote/pillArmedAmountGreen below.
    private val quickNoteArmedPillColor = LINK_COLOR_QUICK_NOTE
    // Same idea again, for the swipe-right-to-Cloud-notes gesture's own
    // idle-pill preview — see armedForCloudNote/pillArmedAmountRed below.
    private val cloudNoteArmedPillColor = LINK_COLOR_CLOUD_NOTE
    // Light red, blended into the waveform bars while a swipe-down-to-
    // cancel gesture is past its commit threshold — same value in both
    // themes, mirroring swipeArmedPillColor's own choice.
    private val cancelArmedWaveformColor = Color.rgb(255, 150, 150)
    private val waveformColor = palette.iconOnKey ?: if (darkTheme) Color.rgb(222, 222, 222) else Color.rgb(70, 70, 74)
    private val processingDotColors = if (darkTheme) {
        intArrayOf(
            Color.rgb(245, 245, 245), Color.rgb(205, 205, 205),
            Color.rgb(170, 170, 170), Color.rgb(235, 235, 235),
            Color.rgb(190, 190, 190), Color.rgb(220, 220, 220),
        )
    } else {
        intArrayOf(
            Color.rgb(40, 40, 40), Color.rgb(90, 90, 90),
            Color.rgb(130, 130, 130), Color.rgb(55, 55, 55),
            Color.rgb(100, 100, 100), Color.rgb(70, 70, 70),
        )
    }
    // Per-dot alpha for the thinking ring when an armed mode tints it
    // (see armedModeColor()) — the same strong/soft rhythm around the
    // ring as processingDotColors' own grays, in one hue.
    private val processingDotAlphas = intArrayOf(255, 205, 160, 240, 185, 220)
    var isRecording: Boolean = false
        set(value) {
            field = value
            invalidate()
        }
    var isProcessing: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var rawModeActive: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var quickNoteActive: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var cloudNoteActive: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var audioLevel: Float = 0f
        set(value) {
            field = value
            invalidate()
        }

    // Live "would releasing now enter raw mode?" indicator — the
    // setter only starts an ease toward the target (see
    // pillArmedAmount below); it doesn't jump straight there, so
    // rapid on/off toggling right at the dp(30) threshold doesn't
    // flicker instantly between the two colors.
    var armedForRawSwipe: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            pillArmedAnimator?.cancel()
            pillArmedAnimator = android.animation.ValueAnimator.ofFloat(pillArmedAmount, if (value) 1f else 0f).apply {
                duration = 120L
                addUpdateListener { pillArmedAmount = it.animatedValue as Float }
                start()
            }
        }
    private var pillArmedAmount: Float = 0f
        set(value) {
            field = value
            invalidate()
        }
    private var pillArmedAnimator: android.animation.ValueAnimator? = null

    // Same pattern as armedForRawSwipe/pillArmedAmount above, for the
    // swipe-left-to-Note idle-pill preview.
    var armedForQuickNote: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            pillArmedAnimatorGreen?.cancel()
            pillArmedAnimatorGreen = android.animation.ValueAnimator.ofFloat(pillArmedAmountGreen, if (value) 1f else 0f).apply {
                duration = 120L
                addUpdateListener { pillArmedAmountGreen = it.animatedValue as Float }
                start()
            }
        }
    private var pillArmedAmountGreen: Float = 0f
        set(value) {
            field = value
            invalidate()
        }
    private var pillArmedAnimatorGreen: android.animation.ValueAnimator? = null

    // Same pattern again, for the swipe-right-to-Cloud-notes idle-pill
    // preview.
    var armedForCloudNote: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            pillArmedAnimatorRed?.cancel()
            pillArmedAnimatorRed = android.animation.ValueAnimator.ofFloat(pillArmedAmountRed, if (value) 1f else 0f).apply {
                duration = 120L
                addUpdateListener { pillArmedAmountRed = it.animatedValue as Float }
                start()
            }
        }
    private var pillArmedAmountRed: Float = 0f
        set(value) {
            field = value
            invalidate()
        }
    private var pillArmedAnimatorRed: android.animation.ValueAnimator? = null

    // Same pattern as armedForRawSwipe/pillArmedAmount above, applied
    // to the recording waveform instead of the idle capsule — swipe
    // DOWN past the threshold while recording tints the waveform bars
    // light red instead of the capsule turning green.
    var armedForCancel: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            waveformCancelAnimator?.cancel()
            waveformCancelAnimator = android.animation.ValueAnimator.ofFloat(waveformCancelAmount, if (value) 1f else 0f).apply {
                duration = 120L
                addUpdateListener { waveformCancelAmount = it.animatedValue as Float }
                start()
            }
        }
    private var waveformCancelAmount: Float = 0f
        set(value) {
            field = value
            invalidate()
        }
    private var waveformCancelAnimator: android.animation.ValueAnimator? = null

    private fun lerpColor(from: Int, to: Int, amount: Float): Int {
        val t = amount.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(from) + (Color.red(to) - Color.red(from)) * t).toInt(),
            (Color.green(from) + (Color.green(to) - Color.green(from)) * t).toInt(),
            (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).toInt(),
        )
    }

    /** Accent of the armed gesture mode, shared by the recording waveform and the thinking dots so the two never disagree — null for an ordinary dictation. */
    private fun armedModeColor(): Int? = when {
        rawModeActive -> LINK_COLOR_RECORDING_RAW
        quickNoteActive -> LINK_COLOR_QUICK_NOTE
        cloudNoteActive -> LINK_COLOR_CLOUD_NOTE
        else -> null
    }

    private var phase = 0f
    private val animator = object : Runnable {
        override fun run() {
            phase += 0.18f
            invalidate()
            postDelayed(this, 50L)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post(animator)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(animator)
        pillArmedAnimator?.cancel()
        pillArmedAnimatorGreen?.cancel()
        pillArmedAnimatorRed?.cancel()
        waveformCancelAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val centerX = width / 2f
        val centerY = height / 2f
        val scale = if (isRecording) {
            1f + 0.04f + audioLevel * 0.20f
        } else {
            1f
        }
        val pillWidth = width * 0.86f
        val pillHeight = minOf(pillWidth * 192f / 470f, height * 0.90f)
        val left = centerX - pillWidth / 2f
        val top = centerY - pillHeight * scale / 2f
        val right = centerX + pillWidth / 2f
        val bottom = centerY + pillHeight * scale / 2f
        val radius = pillHeight * 0.5f
        // Recording/thinking states show only the animation with the capsule background
        // fully removed; the idle state keeps the mic button.
        if (!isRecording && !isProcessing) {
            val pillColor = lerpColor(
                lerpColor(
                    lerpColor(idlePillColor, swipeArmedPillColor, pillArmedAmount),
                    quickNoteArmedPillColor,
                    pillArmedAmountGreen,
                ),
                cloudNoteArmedPillColor,
                pillArmedAmountRed,
            )
            paint.color = pillColor
            canvas.drawRoundRect(left, top, right, bottom, radius, radius, paint)
            // [LOCAL-ONLY] Polish: thin outline inside the idle capsule, only with no swipe preview.
            val outline = idleOutlineColor
            if (outline != null && pillArmedAmount == 0f && pillArmedAmountGreen == 0f && pillArmedAmountRed == 0f) {
                val half = resources.displayMetrics.density / 2f
                val oldStyle = paint.style
                val oldWidth = paint.strokeWidth
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = half * 2f
                paint.color = outline
                canvas.drawRoundRect(left + half, top + half, right - half, bottom - half, radius - half, radius - half, paint)
                paint.style = oldStyle
                paint.strokeWidth = oldWidth
            }
        }

        paint.color = idleIconColor
        paint.strokeWidth = width * 0.025f
        paint.strokeCap = Paint.Cap.ROUND
        if (!isRecording && !isProcessing) {
            // Reference crop: capsule (393,380)-(863,572), 470 x 192.
            // All geometry uses that ONE coordinate system and uniform scaling.
            canvas.save()
            val unit = pillHeight / 192f
            canvas.translate(centerX - 235f * unit, centerY - 96f * unit)
            canvas.scale(unit, unit)
            paint.style = Paint.Style.FILL
            canvas.drawRoundRect(213f, 40f, 259f, 113f, 23f, 23f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 11f
            val arc = Path().apply {
                moveTo(196f, 96f)
                cubicTo(198f, 118f, 215f, 130f, 236f, 130f)
                cubicTo(257f, 130f, 274f, 118f, 275f, 96f)
            }
            canvas.drawPath(arc, paint)
            canvas.drawLine(236f, 130f, 236f, 146f, paint)
            paint.style = Paint.Style.FILL
            canvas.restore()
            return
        }
        if (isRecording) {
            // The normal waveform is monochrome; RAW recording uses the
            // same orange-yellow accent as the RAW indicator and the
            // swipe-up preview. Quiet input stays compact while speech
            // expands the bars clearly with the live microphone level.
            // Longer bar group (17 vs the original 9) with a genuine
            // left-flowing traveling wave — as `phase` advances, the sine
            // term's peak visibly drifts from higher to lower bar
            // indices, i.e. right to left — layered on top of the same
            // bell-shaped envelope (tallest in the middle) as before.
            // Gap is derived from bar count so the group always spans the
            // same ~86% of the view width regardless of how many bars.
            val live = (audioLevel * 1.15f).coerceIn(0f, 1f)
            val barCount = 17
            val envelopeCenter = (barCount - 1) / 2f
            val gap = width * 0.86f / (barCount - 1)
            val startX = centerX - gap * (barCount - 1) / 2f
            val rawWaveformColor = armedModeColor() ?: waveformColor
            val currentWaveformColor = lerpColor(rawWaveformColor, cancelArmedWaveformColor, waveformCancelAmount)
            for (index in 0 until barCount) {
                val x = startX + index * gap
                val distanceFromCenter = kotlin.math.abs(index - envelopeCenter) / envelopeCenter
                val envelope = 1f - distanceFromCenter * distanceFromCenter * 0.75f
                val flow = 0.55f + 0.45f * kotlin.math.sin(
                    (phase * 2.2f + index * 0.9f).toDouble(),
                ).toFloat()
                val halfHeight = minOf(height * 0.95f, dp(66).toFloat()) *
                    (0.035f + live * 0.965f) * envelope * flow
                paint.color = currentWaveformColor
                paint.strokeWidth = dp(3).toFloat()
                canvas.drawLine(x, centerY - halfHeight, x, centerY + halfHeight, paint)
            }
        } else if (isProcessing) {
            // Analysis state uses the same restrained monochrome palette
            // for an ordinary dictation, and the armed mode's own accent
            // (the color its recording waveform just had) otherwise;
            // the ring of dots keeps rotating exactly as before, and on
            // top of that the whole ring's radius now breathes — growing
            // then shrinking together as one — rather than each dot
            // sizing itself independently off its own angle.
            val accent = armedModeColor()
            val colors = processingDotColors
            val baseOrbit = minOf(width * 0.28f, height * 0.52f)
            val baseDotRadius = minOf(width * 0.055f, height * 0.15f)
            val breathe = 0.6f + 0.4f * ((1f + kotlin.math.sin((phase * 0.5f).toDouble()).toFloat()) / 2f)
            val orbit = baseOrbit * breathe
            val dotRadius = baseDotRadius * breathe
            colors.forEachIndexed { index, color ->
                val angle = phase * 0.65f + index * (Math.PI.toFloat() / 3f)
                val x = centerX + kotlin.math.cos(angle.toDouble()).toFloat() * orbit
                val y = centerY + kotlin.math.sin(angle.toDouble()).toFloat() * orbit
                paint.color = if (accent == null) {
                    color
                } else {
                    Color.argb(processingDotAlphas[index], Color.red(accent), Color.green(accent), Color.blue(accent))
                }
                canvas.drawCircle(x, y, dotRadius, paint)
            }
        }
    }
}
