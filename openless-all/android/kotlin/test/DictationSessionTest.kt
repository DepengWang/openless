package com.openless.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [LOCAL-ONLY] The keyboard's dictation flow (DictationSession) against a fake
 * host: Core commands, events and frames in, field / status / timers out.
 */
class DictationSessionTest {

    private class FakeHost : DictationSession.Host {
        override var editorEpoch = 1L
        var now = 0L
        val commands = mutableListOf<ImeCommand>()
        val statuses = mutableListOf<String>()
        val field = StringBuilder()
        var connected = true
        var cursorState = DictationCursor.COLLAPSED
        var backendReady = true
        var sendOk = true
        var recovered = 0
        var cleanupNotices = 0
        val submitted = mutableListOf<Triple<String, Pair<String, String>?, Long>>()
        val drafts = mutableListOf<Pair<String, Pair<String, String>?>>()
        val dictated = mutableListOf<String>()
        private val timers = mutableListOf<Triple<Long, Long, () -> Unit>>()

        override fun nowMs() = now
        override fun log(message: String) = Unit
        override fun ui(zh: String, en: String) = zh
        override fun sendCommand(command: ImeCommand): Boolean { commands += command; return sendOk }
        override fun captureCursorContext(): AndroidCursorContext? = null
        override fun showStatus(message: String) { statuses += message }
        override fun render() = Unit
        override fun showLevel(level: Float) = Unit
        override fun haptic() = Unit
        override fun postInSession(delayMs: Long, block: () -> Unit) { timers += Triple(editorEpoch, delayMs, block) }
        override fun invalidateEditorSession(message: String) { editorEpoch++; statuses += message }
        var sensitive = false
        var micPermission = true
        override fun isSensitiveField() = sensitive
        override fun hasMicPermission() = micPermission
        override fun isBackendReady() = backendReady
        override fun noteBackendNotReady() = Unit
        override fun recoverBackend() { recovered++ }
        override fun onRecordingStarting() = Unit
        override fun cloudNoteDestination() = "https://example.invalid/hook" to "token"
        override fun commitText(text: String): Boolean { if (!connected) return false; field.append(text); return true }
        override fun onTextDictated(text: String) { dictated += text }
        override fun openCloudNoteDraft(text: String, destination: Pair<String, String>?) { drafts += text to destination }
        override fun submitCloudNote(text: String, destination: Pair<String, String>?, requestId: Long) {
            submitted += Triple(text, destination, requestId)
        }
        override fun showCleanupFailedNotice() { cleanupNotices++ }
        override fun hasConnection() = connected
        override fun textBeforeCursor(length: Int): CharSequence? =
            if (!connected) null else field.substring(maxOf(0, field.length - length))
        override fun deleteBeforeCursor(length: Int): Boolean {
            if (!connected) return false
            field.setLength(maxOf(0, field.length - length)); return true
        }
        override fun cursor() = cursorState

        /** Runs every timer posted so far whose editor session is still current. */
        fun runTimers() {
            val due = timers.toList(); timers.clear()
            due.filter { it.first == editorEpoch }.forEach { it.third() }
        }
        fun actions() = commands.map { it.action }
        val lastStatus get() = statuses.last()
    }

    private val host = FakeHost()
    private val session = DictationSession(host)

    private fun started(id: String = "s1") =
        session.onImeEvent(ImeSessionEvent("started", session.imeRequestId, sessionId = id))

    private fun frame(state: String, id: String? = "s1", level: Float = 0.5f, message: String? = null) =
        session.onFrame(state, message, level, id)

    private fun completed(text: String, id: String = "s1", cloud: Boolean = false, quickNote: Boolean = false) =
        session.onImeEvent(ImeSessionEvent("completed", session.imeRequestId, sessionId = id, text = text, cloud = cloud, quickNote = quickNote))

    /** Start, Core ack, a recording frame. */
    private fun recordingSession(id: String = "s1") {
        session.toggle()
        started(id)
        frame("recording", id)
    }

    @Test
    fun tapStartsRecordingAndSendsStart() {
        session.toggle()
        assertTrue(session.recording)
        assertFalse(session.processing)
        assertEquals(VoicePhase.SPEAKING, session.phase)
        assertEquals(listOf("start"), host.actions())
        assertEquals(session.imeRequestId, host.commands.single().requestId)
        assertTrue(session.imeRequestId != 0L)
    }

    @Test
    fun fullDictationCommitsTextAndSettlesToIdle() {
        recordingSession()
        session.toggle()
        assertEquals(listOf("start", "stop"), host.actions())
        assertEquals(VoicePhase.THINKING, session.phase)
        frame("transcribing")
        frame("done")
        assertTrue(session.processing)
        assertEquals("正在完成听写", host.lastStatus)
        completed("你好")
        assertEquals("你好", host.field.toString())
        assertEquals(listOf("你好"), host.dictated)
        assertEquals(VoicePhase.DONE, session.phase)
        assertFalse(session.recording || session.processing)
        assertEquals("你好", session.lastDictationText)
        host.runTimers()
        assertEquals(VoicePhase.IDLE, session.phase)
        assertEquals("点击开始说话", host.lastStatus)
    }

    @Test
    fun stopBeforeCoreAckIsSentOnAck() {
        session.toggle()
        session.toggle()
        assertEquals(listOf("start"), host.actions())
        assertTrue(session.processing)
        started()
        assertEquals(listOf("start", "stop"), host.actions())
    }

    @Test
    fun lateRecordingFrameAfterStopDoesNotReopenRecording() {
        recordingSession()
        session.toggle()
        frame("recording")
        assertFalse(session.recording)
        assertTrue(session.processing)
        assertEquals(VoicePhase.THINKING, session.phase)
    }

    @Test
    fun missingResultUnlocksTheMicAfterTheTimeout() {
        recordingSession()
        session.toggle()
        frame("done")
        host.runTimers()
        assertFalse(session.processing)
        assertEquals(VoicePhase.ERROR, session.phase)
        assertEquals("cancel", host.actions().last())
        assertEquals(0L, session.imeRequestId)
    }

    @Test
    fun resultTimeoutDoesNothingOnceTheResultArrived() {
        recordingSession()
        session.toggle()
        frame("done")
        completed("好")
        host.runTimers()
        assertEquals("好", host.field.toString())
        assertFalse(host.actions().contains("cancel"))
    }

    @Test
    fun cloudArmedBeforeAckIsAppliedOnAck() {
        session.toggle()
        session.arm(DictationMode.CLOUD)
        assertTrue(session.pendingCloudArm)
        assertFalse(session.cloudNoteArmed)
        started()
        assertFalse(session.pendingCloudArm)
        assertTrue(session.cloudNoteArmed)
        assertEquals("cloud", host.actions().last())
        assertTrue(host.commands.last().cloud)
    }

    @Test
    fun cloudNoteResultIsSubmittedNotCommitted() {
        session.toggle(initialCloud = true)
        assertTrue(session.cloudNoteArmed)
        started()
        frame("recording")
        session.toggle()
        val request = session.imeRequestId
        completed("笔记内容", cloud = true)
        assertEquals("", host.field.toString())
        assertEquals(Triple("笔记内容", host.cloudNoteDestination(), request), host.submitted.single())
        assertFalse(session.cloudNoteArmed)
    }

    @Test
    fun cloudNoteReviewOpensTheDraftInstead() {
        session.toggle(initialCloud = true)
        started()
        session.requestCloudReview()
        session.toggle()
        completed("草稿", cloud = true)
        assertEquals(listOf("草稿" to host.cloudNoteDestination()), host.drafts)
        assertTrue(host.submitted.isEmpty())
    }

    @Test
    fun quickNoteTapSavesWithoutCommitting() {
        recordingSession()
        session.arm(DictationMode.QUICK_NOTE)
        session.toggle()
        assertEquals("正在保存笔记", host.lastStatus)
        assertTrue(host.commands.last().quickNote)
        completed("", quickNote = true)
        assertEquals("", host.field.toString())
        assertEquals("笔记已记录", host.lastStatus)
        assertEquals(VoicePhase.DONE, session.phase)
    }

    @Test
    fun rawAfterCloudSwitchesTheModeForCore() {
        recordingSession()
        session.arm(DictationMode.CLOUD)
        session.arm(DictationMode.RAW)
        assertTrue(session.rawModeArmed)
        assertFalse(session.cloudNoteArmed)
        val last = host.commands.last()
        assertEquals("cloud", last.action)
        assertFalse(last.cloud)
    }

    @Test
    fun floatingBallDictationBlocksTheMicUntilItEnds() {
        frame("recording", id = "ext")
        assertTrue(session.externalVoiceBusy)
        assertEquals("悬浮球正在听写", host.lastStatus)
        session.toggle()
        assertTrue(host.commands.isEmpty())
        assertFalse(session.recording)
        frame("done", id = "ext")
        assertFalse(session.externalVoiceBusy)
        assertEquals(VoicePhase.IDLE, session.phase)
        session.toggle()
        assertEquals(listOf("start"), host.actions())
    }

    @Test
    fun foreignFramesDuringOwnDictationAreIgnored() {
        recordingSession()
        frame("done", id = "other")
        assertTrue(session.recording)
        assertEquals(VoicePhase.SPEAKING, session.phase)
    }

    @Test
    fun cancelSendsCancelAndLateCleanupFailureIsReported() {
        recordingSession()
        val request = session.imeRequestId
        session.cancel()
        assertEquals("cancel", host.actions().last())
        assertFalse(session.recording)
        assertEquals(0L, session.imeRequestId)
        session.onImeEvent(ImeSessionEvent("error", request, sessionId = "s1", error = "Persistence"))
        assertEquals(1, host.cleanupNotices)
    }

    @Test
    fun errorEventEndsTheDictation() {
        recordingSession()
        session.onImeEvent(ImeSessionEvent("error", session.imeRequestId, sessionId = "s1"))
        assertFalse(session.recording || session.processing)
        assertEquals(VoicePhase.ERROR, session.phase)
    }

    @Test
    fun backendNotReadyShowsTheWarningAndDoesNotStart() {
        host.backendReady = false
        session.toggle()
        assertTrue(host.commands.isEmpty())
        assertFalse(session.recording)
        assertEquals(VoicePhase.ERROR, session.phase)
        assertEquals(1, host.recovered)
        assertTrue(session.voiceLinkWarningText != null)
    }

    @Test
    fun failedStartCommandLeavesNothingRecording() {
        host.sendOk = false
        session.toggle()
        assertFalse(session.recording)
        assertEquals(VoicePhase.ERROR, session.phase)
    }

    @Test
    fun undoAndRedoTheLastResult() {
        host.field.append("前文")
        recordingSession()
        session.toggle()
        completed("你好")
        assertEquals("前文你好", host.field.toString())
        session.toggleUndoRedo()
        assertEquals("前文", host.field.toString())
        assertTrue(session.dictationTextUndone)
        session.toggleUndoRedo()
        assertEquals("前文你好", host.field.toString())
        assertFalse(session.dictationTextUndone)
    }

    @Test
    fun undoRefusesWithASelection() {
        recordingSession()
        session.toggle()
        completed("你好")
        host.cursorState = DictationCursor.SELECTION
        session.toggleUndoRedo()
        assertEquals("你好", host.field.toString())
        assertEquals(VoicePhase.ERROR, session.phase)
    }

    @Test
    fun undoInAnotherEditorDoesNothing() {
        recordingSession()
        session.toggle()
        completed("你好")
        host.editorEpoch++
        session.toggleUndoRedo()
        assertEquals("你好", host.field.toString())
    }

    @Test
    fun erasingTheResultHidesItsControls() {
        recordingSession()
        session.toggle()
        completed("你好")
        host.field.setLength(1) // one backspace: a prefix is still there
        session.onCursorMoved()
        assertEquals("你好", session.lastDictationText)
        host.field.setLength(0)
        session.onCursorMoved()
        assertNull(session.lastDictationText)
    }

    @Test
    fun aNewRecordingDropsThePreviousResult() {
        recordingSession()
        session.toggle()
        completed("你好")
        session.toggle()
        assertNull(session.lastDictationText)
    }

    @Test
    fun startedForAnOldEditorIsNotBound() {
        session.toggle()
        host.editorEpoch++
        started()
        frame("done")
        // The ack was refused, so the frame is not this dictation's.
        assertEquals(VoicePhase.SPEAKING, session.phase)
        assertEquals(listOf("start"), host.actions())
    }

    @Test
    fun onlyOneModeIsEverArmed() {
        recordingSession()
        session.arm(DictationMode.RAW)
        session.arm(DictationMode.QUICK_NOTE)
        assertEquals(DictationMode.QUICK_NOTE, session.mode)
        session.arm(DictationMode.CLOUD)
        assertEquals(DictationMode.CLOUD, session.mode)
        session.arm(DictationMode.RAW)
        assertEquals(DictationMode.RAW, session.mode)
        assertFalse(session.cloudNoteArmed)
    }

    @Test
    fun cloudModeStaysWhenCoreRefusesToLeaveIt() {
        recordingSession()
        session.arm(DictationMode.CLOUD)
        host.sendOk = false
        session.arm(DictationMode.RAW)
        assertEquals(DictationMode.CLOUD, session.mode)
    }

    @Test
    fun cancelAndNewRecordingClearTheMode() {
        recordingSession()
        session.arm(DictationMode.CLOUD)
        session.requestCloudReview()
        session.cancel()
        assertEquals(DictationMode.NORMAL, session.mode)
        assertFalse(session.cloudNoteReviewArmed)
        recordingSession("s2")
        session.arm(DictationMode.RAW)
        session.toggle()
        completed("好", id = "s2")
        session.toggle()
        assertEquals(DictationMode.NORMAL, session.mode)
    }

    @Test
    fun modeIsSentWithStop() {
        recordingSession()
        session.arm(DictationMode.RAW)
        session.toggle()
        val stop = host.commands.last()
        assertEquals("stop", stop.action)
        assertTrue(stop.raw)
        assertFalse(stop.cloud || stop.quickNote)
    }

    @Test
    fun cancelSettlesBackToIdle() {
        recordingSession()
        session.cancel()
        assertEquals(VoicePhase.DONE, session.phase)
        assertEquals("已取消", host.lastStatus)
        assertFalse(session.dictationInProgress())
        host.runTimers()
        assertEquals(VoicePhase.IDLE, session.phase)
        assertEquals("点击开始说话", host.lastStatus)
    }

    @Test
    fun cancelWhileThinkingSettlesToo() {
        recordingSession()
        session.toggle()
        session.cancel()
        assertFalse(session.processing)
        assertEquals(VoicePhase.DONE, session.phase)
    }

    @Test
    fun leavingTheEditorCancelsAndForgetsTheResult() {
        session.setLastResult("你好", 0L, undone = false)
        recordingSession()
        session.leaveEditor()
        assertEquals(listOf("start", "cancel"), host.actions())
        assertEquals(0L, session.imeRequestId)
        assertFalse(session.recording)
        assertNull(session.lastDictationText)
    }

    // ---- decideMicTap: every mic-tap check in one place

    private fun check(
        processing: Boolean = false,
        recording: Boolean = false,
        quickNote: Boolean = false,
        busy: Boolean = false,
        sensitive: Boolean = false,
        permission: Boolean = true,
        backend: Boolean = true,
    ) = MicTapCheck(processing, recording, quickNote, busy, { sensitive }, { permission }, { backend })

    @Test
    fun micTapStartsOnlyWhenEveryCheckPasses() {
        assertEquals(MicTap.START, decideMicTap(check()))
        assertEquals(MicTap.BUSY_ELSEWHERE, decideMicTap(check(busy = true, sensitive = true)))
        assertEquals(MicTap.SENSITIVE_FIELD, decideMicTap(check(sensitive = true, permission = false)))
        assertEquals(MicTap.NEED_PERMISSION, decideMicTap(check(permission = false, backend = false)))
        assertEquals(MicTap.BACKEND_NOT_READY, decideMicTap(check(backend = false)))
    }

    @Test
    fun micTapWhileProcessingIsIgnored() {
        assertEquals(MicTap.IGNORE, decideMicTap(check(processing = true, recording = true)))
    }

    @Test
    fun endingOwnRecordingNeverRunsTheStartChecks() {
        val never = { throw AssertionError("start check ran") }
        val stop = MicTapCheck(false, true, false, true, never, never, never)
        assertEquals(MicTap.STOP, decideMicTap(stop))
        val quick = MicTapCheck(false, true, true, false, never, never, never)
        assertEquals(MicTap.FINISH_QUICK_NOTE, decideMicTap(quick))
    }

    @Test
    fun sensitiveFieldBlocksStartWithAStatus() {
        host.sensitive = true
        session.toggle()
        assertFalse(session.recording)
        assertTrue(host.commands.isEmpty())
        assertEquals("敏感字段，禁止听写", host.lastStatus)
    }

    @Test
    fun missingMicPermissionBlocksStart() {
        host.micPermission = false
        session.toggle()
        assertFalse(session.recording)
        assertEquals("请先授予麦克风权限", host.lastStatus)
    }

    @Test
    fun recordingCanStillBeStoppedAfterPermissionIsGone() {
        recordingSession()
        host.micPermission = false
        host.sensitive = true
        session.toggle()
        assertTrue(session.processing)
        assertEquals(listOf("start", "stop"), host.actions())
    }
}

