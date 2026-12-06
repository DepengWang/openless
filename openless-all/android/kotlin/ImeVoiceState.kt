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
