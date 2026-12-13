package com.openless.app

/** [LOCAL-ONLY] One IME command for Core; the service turns it into nativeImeCommand JSON. */
internal data class ImeCommand(
    val action: String,
    val requestId: Long,
    val sessionId: String?,
    val raw: Boolean,
    val quickNote: Boolean,
    val cloud: Boolean,
    /** Only a "start" carries the snapshot. */
    val cursorContext: AndroidCursorContext? = null,
)

/** [LOCAL-ONLY] One IME session event from Core, parsed by the service (missing fields: "" / 0 / false). */
internal data class ImeSessionEvent(
    val kind: String,
    val requestId: Long,
    val sessionId: String = "",
    val error: String = "",
    val text: String = "",
    val cloud: Boolean = false,
    val quickNote: Boolean = false,
)

/**
 * [LOCAL-ONLY] What the running dictation ends as. One value, so two modes can
 * never be armed at once: mic swipe up = RAW (skip polish), left = QUICK_NOTE
 * (archive, insert nothing), right = CLOUD (send to the webhook).
 */
internal enum class DictationMode { NORMAL, RAW, QUICK_NOTE, CLOUD }

/** [LOCAL-ONLY] Where the caret stands for undo/redo. */
internal enum class DictationCursor { COLLAPSED, SELECTION, UNKNOWN }

/**
 * [LOCAL-ONLY] The keyboard's own dictation, moved out of OpenLessImeService:
 * recording/thinking state, the armed gesture mode (raw / quick note / cloud
 * note), the Core request and its frame gate, frames of dictations started
 * elsewhere (floating ball), the mic-silence watch, the status phase with its
 * revert to idle, and the last result's undo/redo.
 *
 * Plain Kotlin: everything Android (Core calls, the input field, views,
 * haptics, timers, the draft bar) goes through [Host], so the whole flow
 * runs in JVM unit tests with a fake host.
 */
internal class DictationSession(private val host: Host) {

    interface Host {
        /** Editor session token (OpenLessImeService.sessionEpoch). */
        val editorEpoch: Long
        fun nowMs(): Long
        fun log(message: String)
        fun ui(zh: String, en: String): String
        /** Sends [command] to Core; false when the call failed or Core refused it. */
        fun sendCommand(command: ImeCommand): Boolean
        fun captureCursorContext(): AndroidCursorContext?
        /** New status line text (also repaints the voice panel and the status dot). */
        fun showStatus(message: String)
        /** Repaints the voice panel from the current state. */
        fun render()
        fun showLevel(level: Float)
        fun haptic()
        /** Runs [block] after [delayMs] unless the editor session changed first. */
        fun postInSession(delayMs: Long, block: () -> Unit)
        /** Bumps the editor session and shows [message] (cancel). */
        fun invalidateEditorSession(message: String)
        /** The focused field is a password or number field: no dictation into it. */
        fun isSensitiveField(): Boolean
        fun hasMicPermission(): Boolean
        fun isBackendReady(): Boolean
        /** A mic tap found the backend not ready: start timing the recovery. */
        fun noteBackendNotReady()
        /** Wake the backend and watch for it to become ready. */
        fun recoverBackend()
        /** A recording is about to start (an in-flight cloud-note draft submit lets go). */
        fun onRecordingStarting()
        /** Webhook URL and token from settings. */
        fun cloudNoteDestination(): Pair<String, String>
        /** Commits [text] into the current field; false when there is no usable connection. */
        fun commitText(text: String): Boolean
        /** [text] was dictated into the field (usage learning). */
        fun onTextDictated(text: String)
        fun openCloudNoteDraft(text: String, destination: Pair<String, String>?)
        fun submitCloudNote(text: String, destination: Pair<String, String>?, requestId: Long)
        /** A cancelled request's recording could not be cleaned up. */
        fun showCleanupFailedNotice()
        fun hasConnection(): Boolean
        fun textBeforeCursor(length: Int): CharSequence?
        fun deleteBeforeCursor(length: Int): Boolean
        fun cursor(): DictationCursor
    }

    // ---------------------------------------------------------------- request

    private var lastCancelledImeRequest = 0L
    var imeRequestId = 0L
        private set
    private var imeSessionId: String? = null
    /**
     * [from mainline] Capsule frames are broadcast for every dictation
     * (keyboard, floating ball, other entries). The gate only lets the
     * keyboard's own session change its recording state; frames of other
     * sessions are "external" and only update a hint (see [onFrame]).
     */
    private var activeImeOwner: ImeRequestOwner? = null
    private val imeFrameGate = ImeScopedFrameGate()
    /** Session id of a dictation started outside the keyboard, while it runs. */
    private var externalVoiceSessionId: String? = null
    var externalVoiceBusy = false
        private set
    /**
     * [from mainline ImeVoiceFramePolicy] Stop was sent for this request / its
     * audio capture has ended. After that a late "recording" frame must not
     * reopen the recording UI (a second tap would send a second stop), and
     * "done" means "wait for this request's result".
     */
    private var imeStopRequested = false
    private var imeCaptureEnded = false
    var pendingCloudArm = false
        private set
    private var pendingImeStop = false
    private var cloudNoteDestination: Pair<String, String>? = null

    // ------------------------------------------------------------ voice state

    var phase = VoicePhase.IDLE
        private set
    var recording = false
        private set
    var processing = false
        private set
    // Guards the delayed "settle back to Tap to speak" callback (see scheduleRevertToIdle()).
    private var statusRevertToken = 0L

    /** The armed mode (see [DictationMode]); changed only through [arm] and the request's own lifecycle. */
    var mode = DictationMode.NORMAL
        private set
    val rawModeArmed: Boolean get() = mode == DictationMode.RAW
    val quickNoteArmed: Boolean get() = mode == DictationMode.QUICK_NOTE
    val cloudNoteArmed: Boolean get() = mode == DictationMode.CLOUD
    // Set by a swipe up on the mic while a Cloud notes recording is in
    // progress, which also ends that recording: the recognized text then
    // opens in the draft bar for editing instead of going straight to the
    // webhook. Cleared whenever cloud mode is.
    var cloudNoteReviewArmed = false
        private set

    /**
     * Arms [target] for the running (or about-to-start) dictation. RAW and
     * QUICK_NOTE are local until stop; CLOUD is sent to Core at once, or —
     * before Core acknowledged the start — remembered and sent with the ack.
     */
    fun arm(target: DictationMode) {
        when (target) {
            DictationMode.CLOUD -> setCloud(true)
            DictationMode.NORMAL -> clearMode()
            DictationMode.RAW, DictationMode.QUICK_NOTE -> {
                pendingCloudArm = false
                if (mode == DictationMode.CLOUD) {
                    setCloud(false)
                    if (mode == DictationMode.CLOUD) return // Core refused leaving cloud mode
                }
                mode = target
                // The gesture changes the mode while the recording prompt is
                // already visible; re-render so the accent follows at once.
                host.render()
            }
        }
    }

    /** Swipe up during a Cloud notes recording: the result opens as a draft first. */
    fun requestCloudReview() {
        cloudNoteReviewArmed = true
    }

    /** Back to an ordinary dictation (new recording, cancel). */
    private fun clearMode() {
        if (mode == DictationMode.RAW || mode == DictationMode.QUICK_NOTE) {
            mode = DictationMode.NORMAL
            host.render()
        }
        setCloud(false)
    }

    // The Core session owns retention; cloud mode only displays the accepted destination.
    private fun setCloud(value: Boolean) {
        if (!value) {
            pendingCloudArm = false
            cloudNoteReviewArmed = false
        }
        if (value && imeRequestId != 0L && imeSessionId == null) {
            pendingCloudArm = true
            host.showStatus(host.ui("正在准备云笔记", "Preparing cloud note"))
            return
        }
        if (cloudNoteArmed == value) return
        val previous = mode
        mode = if (value) DictationMode.CLOUD else DictationMode.NORMAL
        if (imeSessionId != null && !sendImeCommand("cloud")) { mode = previous; return }
        if (value) cloudNoteDestination = host.cloudNoteDestination()
        host.render()
    }

    // The webhook POST that follows a Cloud notes dictation. cloudNoteArmed is
    // already back to false by then, so this keeps the red accent up until the
    // submit itself finishes. Display only: it never blocks a new mic tap.
    var cloudNoteSubmitting = false
        private set

    // Silence watch for the current recording.
    private var recordingStartedAtMs = 0L
    private var maxObservedLevelThisSession = 0f
    /**
     * Mic warning under the voice button (service not ready / no mic audio),
     * null when hidden. Cleared when the voice panel is rebuilt.
     */
    var voiceLinkWarningText: String? = null

    // ---------------------------------------------------------- last result

    // The exact text this dictation session committed, so the undo/redo
    // toggle can remove/restore precisely that span rather than guessing.
    var lastDictationText: String? = null
        private set
    var lastDictationEpoch: Long = -1
        private set
    var dictationTextUndone = false
        private set

    /** The draft bar replaced or restored the last result. */
    fun setLastResult(text: String?, epoch: Long, undone: Boolean) {
        lastDictationText = text
        lastDictationEpoch = epoch
        dictationTextUndone = undone
    }

    fun clearLastResult() {
        lastDictationText = null
        dictationTextUndone = false
    }

    /** True from the start of a recording through the "thinking" step that follows it. */
    fun dictationInProgress(): Boolean = phase.inProgress

    /** Recording and thinking flags off, phase untouched (a result is being handed on). */
    fun settle() {
        recording = false
        processing = false
    }

    /** The cloud-note webhook POST started. */
    fun beginCloudNoteSubmit() {
        cloudNoteSubmitting = true
    }

    /** A new or finished editor: its request is cancelled; no recording, no result to undo. */
    fun leaveEditor() {
        cancelRequest()
        recording = false
        processing = false
        // A dictation result belongs to the editor it was typed into; carrying
        // it over to whatever field the user taps next risks an undo/edit
        // silently mangling unrelated text.
        lastDictationText = null
        dictationTextUndone = false
    }

    // --------------------------------------------------------------- Core I/O

    private fun sendImeCommand(action: String, cursorContext: AndroidCursorContext? = null): Boolean {
        val ok = host.sendCommand(
            ImeCommand(action, imeRequestId, imeSessionId, rawModeArmed, quickNoteArmed, cloudNoteArmed,
                cursorContext.takeIf { action == "start" }),
        )
        if (!ok) setPhase(VoicePhase.ERROR, host.ui("语音操作失败，请重试", "Voice operation failed; please retry"))
        return ok
    }

    /**
     * The request's Core session is over (result, error, cancel, failed
     * start): its frames go stale and no stop or cloud switch is pending.
     * imeRequestId stays, so a result's follow-up (cloud submit, draft) can
     * still tell whether it is the latest request.
     */
    private fun endRequest() {
        imeFrameGate.finish(activeImeOwner)
        activeImeOwner = null
        imeSessionId = null
        imeStopRequested = false
        imeCaptureEnded = false
        pendingImeStop = false
        pendingCloudArm = false
    }

    /** Drops the current request (if any) and everything that belongs to it. */
    fun cancelRequest() {
        if (imeRequestId != 0L) { lastCancelledImeRequest = imeRequestId; sendImeCommand("cancel") }
        imeRequestId = 0L
        endRequest()
        cloudNoteDestination = null
        cloudNoteSubmitting = false
    }

    private fun stopImeSession() {
        imeStopRequested = true
        imeCaptureEnded = true
        if (imeSessionId == null) pendingImeStop = true
        else if (!sendImeCommand("stop")) { recording = false; processing = false }
    }

    fun onImeEvent(event: ImeSessionEvent) {
        if (event.requestId != imeRequestId || imeRequestId == 0L) {
            // A late event of an older request: its frames are stale from now on.
            event.sessionId.takeIf { it.isNotBlank() }?.let(imeFrameGate::retire)
            if (event.requestId == lastCancelledImeRequest && event.error == "Persistence") {
                host.showCleanupFailedNotice()
            }
            return
        }
        when (event.kind) {
            "started" -> {
                val identity = event.sessionId
                val owner = activeImeOwner
                if (owner == null || !owner.matches(host.editorEpoch, imeRequestId)) {
                    if (identity.isNotBlank()) imeFrameGate.retire(identity)
                    return
                }
                if (imeSessionId == identity && imeFrameGate.isBound(owner, identity)) return // replayed ack
                val buffered = imeFrameGate.bind(owner, identity)
                if (!imeFrameGate.isBound(owner, identity)) {
                    cancelRequest()
                    setPhase(VoicePhase.ERROR, host.ui("无法确认听写会话，请重试", "Could not identify the dictation session; retry"))
                    return
                }
                imeSessionId = identity
                if (!ImeVoiceFramePolicy.canApplyQueuedStartActions(buffered?.state)) {
                    // Core already stopped or failed before this ack. Stop is not
                    // idempotent: never send a queued stop (or cloud mode) now.
                    pendingImeStop = false
                    pendingCloudArm = false
                    imeStopRequested = false
                    buffered?.let { applyCapsuleFrame(it.state, it.message, it.level) }
                    return
                }
                // Frames that arrived before this ack were held back; apply the newest.
                buffered?.let { applyCapsuleFrame(it.state, it.message, it.level) }
                if (pendingCloudArm) { pendingCloudArm = false; setCloud(true) }
                if (cloudNoteArmed && !sendImeCommand("cloud")) { cancelRequest(); return }
                if (pendingImeStop) { pendingImeStop = false; stopImeSession() }
            }
            "completed" -> {
                if (event.sessionId != imeSessionId) return
                val destination = cloudNoteDestination
                val reviewCloudNote = cloudNoteReviewArmed
                endRequest()
                recording = false
                processing = false
                setCloud(false)
                if (event.cloud) {
                    if (reviewCloudNote) host.openCloudNoteDraft(event.text, destination)
                    else host.submitCloudNote(event.text, destination, imeRequestId)
                }
                else if (event.quickNote) setPhase(VoicePhase.DONE, host.ui("笔记已记录", "Note saved"))
                else commitResult(event.text)
            }
            "error" -> {
                endRequest()
                recording = false
                processing = false
                setPhase(VoicePhase.ERROR, host.ui("听写失败，请重试", "Dictation failed; please retry"))
            }
        }
    }

    // ------------------------------------------------------------ user taps

    /** The mic key: starts a recording, or ends the running one. Field checks (sensitive, permission) are the caller's. */
    fun toggle(initialCloud: Boolean = false) {
        val tap = decideMicTap(MicTapCheck(
            processing = processing,
            recording = recording,
            quickNoteArmed = quickNoteArmed,
            externalVoiceBusy = externalVoiceBusy,
            sensitiveField = host::isSensitiveField,
            micPermission = host::hasMicPermission,
            backendReady = host::isBackendReady,
        ))
        when (tap) {
            MicTap.IGNORE -> return
            MicTap.FINISH_QUICK_NOTE -> {
                quickNoteDictation()
                return
            }
            MicTap.STOP -> {
                recording = false
                processing = true
                setPhase(VoicePhase.THINKING, "正在思考")
                stopImeSession()
                return
            }
            MicTap.BUSY_ELSEWHERE -> {
                // Core runs one dictation at a time; this one belongs to the floating ball.
                host.showStatus(host.ui("悬浮球正在听写，请先在那里结束", "Dictation is running from the floating button; finish it there first"))
                return
            }
            MicTap.SENSITIVE_FIELD -> {
                host.showStatus("敏感字段，禁止听写")
                return
            }
            MicTap.NEED_PERMISSION -> {
                host.showStatus("请先授予麦克风权限")
                return
            }
            MicTap.BACKEND_NOT_READY -> {
                host.noteBackendNotReady()
                setPhase(VoicePhase.ERROR, host.ui("服务尚未就绪", "Service not ready yet"))
                voiceLinkWarningText = host.ui("服务尚未就绪，点击重启应用", "Service not ready — tap to restart the app")
                host.render()
                host.recoverBackend()
                return
            }
            MicTap.START -> Unit
        }
        // A new recording can write into the open draft while the previous
        // Cloud Notes request is still in flight; see ImeDraftBar.onDictationStarted().
        host.onRecordingStarting()
        recording = true
        processing = false
        clearMode()
        // The actual start of a new recording attempt — reset the silence
        // watch and fire the start haptic here, not in the "recording" frame
        // (recording is already true by the time that frame arrives).
        recordingStartedAtMs = host.nowMs()
        maxObservedLevelThisSession = 0f
        voiceLinkWarningText = null
        host.render()
        host.haptic()
        // A new utterance makes the previous result's undo/redo/edit controls
        // stale the moment recording starts.
        lastDictationText = null
        setPhase(VoicePhase.SPEAKING, "再次点击结束 · 下划取消")
        imeRequestId = 0L
        imeSessionId = null
        setCloud(initialCloud)
        imeRequestId = nextImeRequest.incrementAndGet()
        activeImeOwner = ImeRequestOwner(host.editorEpoch, imeRequestId).also(imeFrameGate::begin)
        imeStopRequested = false
        imeCaptureEnded = false
        externalVoiceBusy = false
        externalVoiceSessionId = null
        pendingImeStop = false
        if (!sendImeCommand("start", host.captureCursorContext())) {
            recording = false
            processing = false
            endRequest()
        }
    }

    /** Swipe down on the mic (and every other "drop this dictation"). */
    fun cancel() {
        recording = false
        processing = false
        clearMode()
        cloudNoteSubmitting = false
        host.invalidateEditorSession("已取消")
        cancelRequest()
        // Settle like any other finished dictation: "已取消" for a moment, then
        // back to "Tap to speak" with the gesture hint visible again. (Before,
        // the phase stayed SPEAKING, which kept the hint row hidden.) A failed
        // cancel command has already shown its error and left the phase.
        if (phase.inProgress) setPhase(VoicePhase.DONE, "已取消")
    }

    private fun quickNoteDictation() {
        recording = false
        processing = true
        setPhase(VoicePhase.THINKING, host.ui("正在保存笔记", "Saving note"))
        stopImeSession()
    }

    // ---------------------------------------------------------------- frames

    /** A capsule frame from Core, for this or any other dictation. */
    fun onFrame(state: String, message: String?, level: Float, sessionId: String?) {
        val frame = ImeCapsuleFrame(sessionId, state, message, level)
        when (imeFrameGate.accept(frame)) {
            ImeFrameDisposition.OWNED -> applyCapsuleFrame(state, message, level)
            ImeFrameDisposition.EXTERNAL -> applyExternalFrame(state, sessionId)
            // Held until "started" binds the session, another session's frame,
            // one without an id, or a late frame of a finished session.
            ImeFrameDisposition.BUFFERED, ImeFrameDisposition.FOREIGN,
            ImeFrameDisposition.UNIDENTIFIED, ImeFrameDisposition.STALE -> Unit
        }
    }

    /**
     * A dictation the keyboard did not start (floating ball etc.): never
     * touches recording/processing, only shows a hint, and blocks the mic key
     * until it ends (see [toggle]).
     */
    private fun applyExternalFrame(state: String, sessionId: String?) {
        when (state) {
            "recording", "transcribing", "polishing" -> {
                val wasBusy = externalVoiceBusy
                externalVoiceBusy = true
                externalVoiceSessionId = sessionId
                if (!wasBusy && !recording && !processing) host.showStatus(host.ui("悬浮球正在听写", "Dictating from the floating button"))
            }
            "idle", "done", "cancelled", "error" -> {
                if (sessionId == null || externalVoiceSessionId == null || sessionId == externalVoiceSessionId) {
                    val wasBusy = externalVoiceBusy
                    externalVoiceBusy = false
                    externalVoiceSessionId = null
                    if (wasBusy && !recording && !processing) setPhase(VoicePhase.IDLE, "点击开始说话")
                }
                // Idle can be temporary; only real ends retire the id.
                if (state != "idle") sessionId?.let(imeFrameGate::retire)
            }
        }
    }

    /** The keyboard's own dictation frame. */
    private fun applyCapsuleFrame(state: String, message: String?, level: Float) {
        val action = ImeVoiceFramePolicy.resolve(true, imeCaptureEnded, state, imeStopRequested)
        if (action == ImeVoiceFrameAction.IGNORE) return // late "recording" after stop, or idle
        host.showLevel(level.coerceIn(0f, 1f))
        when (state) {
            "recording" -> {
                if (!recording) {
                    // Fresh recording attempt — give it a clean silence watch.
                    recordingStartedAtMs = host.nowMs()
                    maxObservedLevelThisSession = 0f
                    voiceLinkWarningText = null
                    host.haptic()
                }
                recording = true
                processing = false
                maxObservedLevelThisSession = maxOf(maxObservedLevelThisSession, level)
                val elapsedMs = host.nowMs() - recordingStartedAtMs
                if (maxObservedLevelThisSession >= SILENCE_LEVEL_THRESHOLD) {
                    voiceLinkWarningText = null
                } else if (elapsedMs > SILENCE_CHECK_DELAY_MS) {
                    voiceLinkWarningText = host.ui("检测到麦克风无声音，点击重启应用", "No mic audio detected — tap to restart the app")
                }
                setPhase(VoicePhase.SPEAKING, "再次点击结束 · 下划取消")
            }
            "transcribing" -> {
                // Either this or "polishing" can be the first to fire after
                // recording actually stops — only whichever gets there first vibrates.
                if (recording) host.haptic()
                imeCaptureEnded = true
                recording = false
                processing = true
                setPhase(VoicePhase.THINKING, "正在思考")
            }
            "polishing" -> {
                if (recording) host.haptic()
                imeCaptureEnded = true
                recording = false
                processing = true
                setPhase(VoicePhase.THINKING, "正在思考")
            }
            "done" -> if (action == ImeVoiceFrameAction.WAIT_RESULT) {
                // The text comes with this request's own "completed" event.
                imeCaptureEnded = true
                recording = false
                processing = true
                setPhase(VoicePhase.THINKING, host.ui("正在完成听写", "Finishing dictation"))
                awaitImeResult()
            } else {
                // Ended without our stop (e.g. auto-stop); "completed" still delivers the text.
                imeCaptureEnded = true
                recording = false
                processing = false
                setPhase(VoicePhase.DONE, message.orDefault("已完成"))
                host.haptic()
            }
            "cancelled" -> {
                recording = false
                processing = false
                setPhase(VoicePhase.IDLE, message.orDefault("已取消"))
            }
            "error" -> if (imeStopRequested) {
                // A failure cue after our stop: this request's own error or
                // completed event settles it (it may still carry text).
                imeCaptureEnded = true
                recording = false
                processing = true
                setPhase(VoicePhase.THINKING, message.orDefault("正在确认听写结果"))
                awaitImeResult()
            } else {
                recording = false
                processing = false
                setPhase(VoicePhase.ERROR, message.orDefault("识别失败"))
            }
        }
    }

    /**
     * Safety net while waiting for a stopped request's result: if neither
     * "completed" nor "error" comes, unlock the mic key instead of staying on
     * "thinking" for good. The text may still be in history.
     */
    private fun awaitImeResult() {
        val request = imeRequestId
        host.postInSession(IME_RESULT_TIMEOUT_MS) {
            if (request != 0L && request == imeRequestId && processing && imeStopRequested) {
                host.log("dictation result not received in ${IME_RESULT_TIMEOUT_MS}ms")
                cancelRequest()
                recording = false
                processing = false
                setPhase(VoicePhase.ERROR, host.ui("未收到听写结果，请到历史记录查看", "No dictation result arrived; check history"))
            }
        }
    }

    /**
     * `message ?: fallback` only substitutes for a literal null — a blank but
     * non-null frame message would otherwise land the status line on invisible
     * text that nothing ever corrects.
     */
    private fun String?.orDefault(fallback: String): String = this?.takeIf { it.isNotBlank() } ?: fallback

    // ------------------------------------------------------------ the result

    private fun commitResult(text: String) {
        if (text.isBlank()) {
            recording = false
            processing = false
            setPhase(VoicePhase.ERROR, "没有识别到文字")
            return
        }
        if (!host.commitText(text)) {
            recording = false
            processing = false
            setPhase(VoicePhase.ERROR, "输入连接已失效")
            return
        }
        recording = false
        processing = false
        lastDictationText = text
        lastDictationEpoch = host.editorEpoch
        dictationTextUndone = false
        host.onTextDictated(text)
        setPhase(VoicePhase.DONE, "已上屏")
    }

    /** Toggles between removing this dictation's committed text and restoring it. */
    fun toggleUndoRedo() {
        val text = lastDictationText ?: return
        if (host.editorEpoch != lastDictationEpoch) return
        if (!host.hasConnection()) return
        when (host.cursor()) {
            DictationCursor.UNKNOWN -> {
                setPhase(VoicePhase.ERROR, host.ui("无法确认光标位置，未修改文字", "Cannot verify cursor position; text unchanged"))
                return
            }
            DictationCursor.SELECTION -> {
                setPhase(VoicePhase.ERROR, host.ui("请先取消选区，再撤销/重做", "Clear the selection before undo/redo"))
                return
            }
            DictationCursor.COLLAPSED -> Unit
        }
        if (!dictationTextUndone) {
            // deleteSurroundingText is length-based. If the utterance is no
            // longer exactly before the cursor (backspaced away, or the caret
            // sits inside it), deleting would erase neighboring text.
            val beforeCursor = host.textBeforeCursor(text.length)
            if (beforeCursor == null) {
                setPhase(VoicePhase.ERROR, host.ui("无法读取原文，未撤销", "Cannot read original text; undo cancelled"))
                return
            }
            if (!DictationSpan.matchesBeforeCursor(beforeCursor, text)) {
                lastDictationText = null
                host.render()
                return
            }
            // Flip the flag before deleting: onUpdateSelection() may run
            // synchronously inside deleteSurroundingText() and would otherwise
            // see dictationTextUndone still false, mistake this for the user
            // erasing the text, and wipe lastDictationText — breaking redo.
            dictationTextUndone = true
            if (!host.deleteBeforeCursor(text.length)) {
                dictationTextUndone = false
                return
            }
            host.showStatus("已撤销")
            scheduleRevertToIdle()
        } else {
            if (!host.commitText(text)) return
            dictationTextUndone = false
            host.showStatus("已上屏")
            scheduleRevertToIdle()
        }
    }

    /**
     * The caret moved with nothing selected: hides undo/redo/edit once none of
     * the dictated span is still immediately before the cursor. A shorter
     * matching prefix keeps the controls (one backspace must not hide them).
     */
    fun onCursorMoved() {
        val text = lastDictationText ?: return
        if (dictationTextUndone) return
        val beforeCursor = host.textBeforeCursor(text.length) ?: return
        if (DictationSpan.hasRemainingPrefix(beforeCursor, text)) return
        lastDictationText = null
        host.render()
    }

    // ----------------------------------------------------------------- phase

    fun setPhase(nextState: VoicePhase, message: String, revertDelayMs: Long = DONE_TO_IDLE_DELAY_MS) {
        phase = nextState
        // The submit only ever shows as "thinking"; any other state means
        // it finished, failed, or a new dictation took over.
        if (nextState != VoicePhase.THINKING) cloudNoteSubmitting = false
        host.showStatus(message)
        // A finished commit/edit settles back to the ready state shortly after
        // (see scheduleRevertToIdle()); quick notes use a shorter delay.
        if (nextState == VoicePhase.DONE) scheduleRevertToIdle(revertDelayMs)
    }

    /**
     * Shows "点击开始说话" again [delayMs] after whatever confirmation is up. A
     * monotonic token guards the delayed callback, so only the most recently
     * scheduled revert fires (undo right after a commit restarts the countdown);
     * the editor session is checked by postInSession.
     */
    private fun scheduleRevertToIdle(delayMs: Long = DONE_TO_IDLE_DELAY_MS) {
        val token = ++statusRevertToken
        host.postInSession(delayMs) {
            if (statusRevertToken == token) {
                setPhase(VoicePhase.IDLE, host.ui("点击开始说话", "Tap to speak"))
            }
        }
    }

    companion object {
        private val nextImeRequest = java.util.concurrent.atomic.AtomicLong()
        // Peak level that counts as "the mic hears something", and how long a
        // recording may stay below it before the warning shows.
        private const val SILENCE_LEVEL_THRESHOLD = 0.02f
        private const val SILENCE_CHECK_DELAY_MS = 3000L
        internal const val DONE_TO_IDLE_DELAY_MS = 2000L
        internal const val QUICK_NOTE_CONFIRMATION_DELAY_MS = 1000L
        private const val IME_RESULT_TIMEOUT_MS = 20_000L
    }
}

/** [LOCAL-ONLY] What a mic tap does (see [decideMicTap]). */
internal enum class MicTap {
    /** Still turning the last recording into text. */
    IGNORE,
    FINISH_QUICK_NOTE,
    STOP,
    /** The floating ball owns the running dictation. */
    BUSY_ELSEWHERE,
    SENSITIVE_FIELD,
    NEED_PERMISSION,
    BACKEND_NOT_READY,
    START,
}

/**
 * What [decideMicTap] reads. The start-only checks are lazy: the backend one
 * calls into native code, and none of them runs when a tap ends a recording.
 */
internal class MicTapCheck(
    val processing: Boolean,
    val recording: Boolean,
    val quickNoteArmed: Boolean,
    val externalVoiceBusy: Boolean,
    val sensitiveField: () -> Boolean,
    val micPermission: () -> Boolean,
    val backendReady: () -> Boolean,
)

/**
 * [LOCAL-ONLY, idea from mainline's voice eligibility] Every mic-tap check in
 * one place. Ending our own recording never depends on the field, the
 * permission or the backend; only a new start does, in this order: the
 * floating ball's dictation, a sensitive field, the mic permission, the
 * backend.
 */
internal fun decideMicTap(check: MicTapCheck): MicTap = when {
    check.processing -> MicTap.IGNORE
    check.recording && check.quickNoteArmed -> MicTap.FINISH_QUICK_NOTE
    check.recording -> MicTap.STOP
    check.externalVoiceBusy -> MicTap.BUSY_ELSEWHERE
    check.sensitiveField() -> MicTap.SENSITIVE_FIELD
    !check.micPermission() -> MicTap.NEED_PERMISSION
    !check.backendReady() -> MicTap.BACKEND_NOT_READY
    else -> MicTap.START
}
