package com.openless.app

/**
 * [LOCAL-ONLY] Phase of the voice panel's own dictation display. Replaces the
 * old "idle"/"speaking"/"thinking"/"done"/"error" strings: a typo is now a
 * compile error and a `when` must cover every phase. The native capsule
 * events (recording/transcribing/polishing/...) stay strings at their one
 * boundary, onCapsuleStateChanged(), which maps them onto these phases.
 */
internal enum class VoicePhase {
    IDLE,
    /** Recording. */
    SPEAKING,
    /** Transcribing / polishing / saving / submitting. */
    THINKING,
    DONE,
    ERROR;

    /** Recording or the step right after it: an armed mode keeps its accent for this span. */
    val inProgress: Boolean get() = this == SPEAKING || this == THINKING
}

/**
 * [LOCAL-ONLY] Everything the voice panel shows, as one value. Built by
 * OpenLessImeService.voiceUiState() from service state and written into the
 * views only by VoicePanel.render(), so no callback edits a view directly.
 * Live touch feedback (swipe arming) and the audio level stay direct: they
 * change per touch/audio frame and belong to the panel itself.
 */
internal data class VoiceUiState(
    val statusText: String,
    val statusColor: Int,
    val hintText: String,
    val hintColor: Int,
    val hintVisible: Boolean,
    val recording: Boolean,
    val processing: Boolean,
    val rawModeActive: Boolean,
    val quickNoteActive: Boolean,
    val cloudNoteActive: Boolean,
    /** Red warning under the mic; null hides it. */
    val linkWarning: String?,
    /** Undo/redo + edit row for the last dictation result. */
    val resultControlsVisible: Boolean,
    val editVisible: Boolean,
    /** The last result is currently undone (the toggle offers redo). */
    val resultUndone: Boolean,
)
