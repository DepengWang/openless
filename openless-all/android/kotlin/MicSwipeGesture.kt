package com.openless.app

/**
 * [LOCAL-ONLY] The voice mic's four swipes, without views: up = RAW, left =
 * quick note, right = cloud note, down = cancel (only while recording).
 *
 * Each direction is armed live while the finger is at least [thresholdPx]
 * past the touch-down point and disarms when it comes back; every change is
 * reported so the caller can tick the haptic and tint the mic. Nothing
 * commits until release, which picks one armed direction: down, then up,
 * then right, then left.
 */
internal class MicSwipeGesture(private val thresholdPx: Float) {
    enum class Direction { UP, DOWN, LEFT, RIGHT }

    private var downX = 0f
    private var downY = 0f
    private val armed = mutableSetOf<Direction>()

    fun isArmed(direction: Direction): Boolean = direction in armed

    fun down(x: Float, y: Float) {
        downX = x
        downY = y
        armed.clear()
    }

    /**
     * The finger moved; returns the directions that armed or disarmed.
     * Down is only looked at while [recording] (it keeps its last state
     * otherwise).
     */
    fun move(x: Float, y: Float, recording: Boolean): List<Direction> {
        val changed = ArrayList<Direction>(2)
        fun set(direction: Direction, active: Boolean) {
            if (active == (direction in armed)) return
            if (active) armed.add(direction) else armed.remove(direction)
            changed.add(direction)
        }
        if (recording) set(Direction.DOWN, y - downY >= thresholdPx)
        set(Direction.UP, downY - y >= thresholdPx)
        set(Direction.RIGHT, x - downX >= thresholdPx)
        set(Direction.LEFT, downX - x >= thresholdPx)
        return changed
    }

    /** The finger lifted: the direction to act on, or null; always disarms. */
    fun release(): Direction? {
        val picked = RELEASE_ORDER.firstOrNull { it in armed }
        armed.clear()
        return picked
    }

    fun cancel() = armed.clear()

    private companion object {
        val RELEASE_ORDER = listOf(Direction.DOWN, Direction.UP, Direction.RIGHT, Direction.LEFT)
    }
}

/** [LOCAL-ONLY] What a released mic swipe does, given the dictation state at that instant. */
internal enum class MicSwipeAction {
    NONE,
    CANCEL,
    /** Up during a cloud-note recording: stop and open the result in the draft bar. */
    CLOUD_REVIEW,
    ARM_RAW,
    START_THEN_ARM_RAW,
    ARM_CLOUD,
    START_CLOUD_THEN_ARM,
    ARM_QUICK_NOTE,
    START_THEN_ARM_QUICK_NOTE;

    /** The dictation flags [resolve] reads. */
    data class State(
        val recording: Boolean,
        val processing: Boolean,
        /** Cloud note armed, or asked for before the session started. */
        val cloudPending: Boolean,
        val rawArmed: Boolean,
        val cloudArmed: Boolean,
        val quickNoteArmed: Boolean,
    )

    companion object {
        fun resolve(direction: MicSwipeGesture.Direction?, state: State): MicSwipeAction = when (direction) {
            null -> NONE
            MicSwipeGesture.Direction.DOWN -> CANCEL
            MicSwipeGesture.Direction.UP -> when {
                state.recording && state.cloudPending -> CLOUD_REVIEW
                state.recording && !state.rawArmed -> ARM_RAW
                !state.recording && !state.processing -> START_THEN_ARM_RAW
                else -> NONE
            }
            MicSwipeGesture.Direction.RIGHT -> when {
                state.recording && !state.cloudArmed -> ARM_CLOUD
                !state.recording && !state.processing -> START_CLOUD_THEN_ARM
                else -> NONE
            }
            MicSwipeGesture.Direction.LEFT -> when {
                state.recording && !state.quickNoteArmed -> ARM_QUICK_NOTE
                !state.recording && !state.processing -> START_THEN_ARM_QUICK_NOTE
                else -> NONE
            }
        }

        /** The orange RAW tint while dragging up: not when up would mean cloud review. */
        fun showsRawPreview(upArmed: Boolean, recording: Boolean, cloudPending: Boolean): Boolean =
            upArmed && !(recording && cloudPending)
    }
}
