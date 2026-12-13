package com.openless.app

import com.openless.app.MicSwipeGesture.Direction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MicSwipeGestureTest {
    private val gesture = MicSwipeGesture(30f).apply { down(100f, 100f) }

    private fun state(
        recording: Boolean = false,
        processing: Boolean = false,
        cloudPending: Boolean = false,
        rawArmed: Boolean = false,
        cloudArmed: Boolean = false,
        quickNoteArmed: Boolean = false,
    ) = MicSwipeAction.State(recording, processing, cloudPending, rawArmed, cloudArmed, quickNoteArmed)

    @Test
    fun shortMovesArmNothing() {
        assertEquals(emptyList<Direction>(), gesture.move(129f, 71f, recording = true))
        assertNull(gesture.release())
    }

    @Test
    fun crossingArmsAndComingBackDisarms() {
        assertEquals(listOf(Direction.UP), gesture.move(100f, 70f, recording = false))
        assertTrue(gesture.isArmed(Direction.UP))
        assertEquals(emptyList<Direction>(), gesture.move(100f, 60f, recording = false))
        assertEquals(listOf(Direction.UP), gesture.move(100f, 80f, recording = false))
        assertFalse(gesture.isArmed(Direction.UP))
        assertNull(gesture.release())
    }

    @Test
    fun eachDirectionArmsPastTheThreshold() {
        gesture.move(70f, 100f, recording = false)
        assertEquals(Direction.LEFT, gesture.release())
        gesture.down(100f, 100f)
        gesture.move(130f, 100f, recording = false)
        assertEquals(Direction.RIGHT, gesture.release())
        gesture.down(100f, 100f)
        gesture.move(100f, 130f, recording = true)
        assertEquals(Direction.DOWN, gesture.release())
    }

    @Test
    fun downOnlyCountsWhileRecording() {
        assertEquals(emptyList<Direction>(), gesture.move(100f, 160f, recording = false))
        assertNull(gesture.release())
    }

    @Test
    fun downDisarmsWhenRecordingStopsMidDrag() {
        gesture.move(100f, 140f, recording = true)
        assertEquals(listOf(Direction.DOWN), gesture.move(100f, 140f, recording = false))
        assertNull(gesture.release())
    }

    @Test
    fun diagonalArmsOnlyTheFartherDirection() {
        assertEquals(listOf(Direction.RIGHT), gesture.move(145f, 60f, recording = false))
        assertFalse(gesture.isArmed(Direction.UP))
        assertEquals(Direction.RIGHT, gesture.release())
        gesture.down(100f, 100f)
        assertEquals(listOf(Direction.UP), gesture.move(140f, 50f, recording = false))
        assertEquals(Direction.UP, gesture.release())
    }

    @Test
    fun tieGoesDownThenUpThenRightThenLeft() {
        gesture.move(60f, 140f, recording = true)
        assertEquals(Direction.DOWN, gesture.release())
        gesture.down(100f, 100f)
        gesture.move(60f, 60f, recording = false)
        assertEquals(Direction.UP, gesture.release())
        gesture.down(100f, 100f)
        gesture.move(140f, 140f, recording = false)
        assertEquals(Direction.RIGHT, gesture.release())
    }

    @Test
    fun turningMidDragHandsOverToTheNewDirection() {
        gesture.move(100f, 60f, recording = false)
        assertEquals(listOf(Direction.UP, Direction.RIGHT), gesture.move(150f, 80f, recording = false))
        assertTrue(gesture.isArmed(Direction.RIGHT))
        assertFalse(gesture.isArmed(Direction.UP))
        assertEquals(Direction.RIGHT, gesture.release())
    }

    @Test
    fun downNotCountingWhileIdleLeavesTheSidewaysSwipe() {
        assertEquals(listOf(Direction.RIGHT), gesture.move(135f, 160f, recording = false))
        assertEquals(Direction.RIGHT, gesture.release())
    }

    @Test
    fun releaseAndCancelDisarm() {
        gesture.move(140f, 100f, recording = false)
        gesture.cancel()
        assertNull(gesture.release())
        gesture.down(100f, 100f)
        gesture.move(140f, 100f, recording = false)
        gesture.release()
        assertFalse(gesture.isArmed(Direction.RIGHT))
        assertNull(gesture.release())
    }

    @Test
    fun downAlwaysCancels() {
        assertEquals(MicSwipeAction.CANCEL, MicSwipeAction.resolve(Direction.DOWN, state(recording = true)))
    }

    @Test
    fun upArmsRawOrStartsRawOrAsksForCloudReview() {
        assertEquals(MicSwipeAction.ARM_RAW, MicSwipeAction.resolve(Direction.UP, state(recording = true)))
        assertEquals(MicSwipeAction.NONE, MicSwipeAction.resolve(Direction.UP, state(recording = true, rawArmed = true)))
        assertEquals(MicSwipeAction.START_THEN_ARM_RAW, MicSwipeAction.resolve(Direction.UP, state()))
        assertEquals(MicSwipeAction.NONE, MicSwipeAction.resolve(Direction.UP, state(processing = true)))
        assertEquals(MicSwipeAction.CLOUD_REVIEW, MicSwipeAction.resolve(Direction.UP, state(recording = true, cloudPending = true, rawArmed = true)))
    }

    @Test
    fun rightArmsOrStartsCloudNote() {
        assertEquals(MicSwipeAction.ARM_CLOUD, MicSwipeAction.resolve(Direction.RIGHT, state(recording = true)))
        assertEquals(MicSwipeAction.NONE, MicSwipeAction.resolve(Direction.RIGHT, state(recording = true, cloudArmed = true)))
        assertEquals(MicSwipeAction.START_CLOUD_THEN_ARM, MicSwipeAction.resolve(Direction.RIGHT, state()))
        assertEquals(MicSwipeAction.NONE, MicSwipeAction.resolve(Direction.RIGHT, state(processing = true)))
    }

    @Test
    fun leftArmsOrStartsQuickNote() {
        assertEquals(MicSwipeAction.ARM_QUICK_NOTE, MicSwipeAction.resolve(Direction.LEFT, state(recording = true)))
        assertEquals(MicSwipeAction.NONE, MicSwipeAction.resolve(Direction.LEFT, state(recording = true, quickNoteArmed = true)))
        assertEquals(MicSwipeAction.START_THEN_ARM_QUICK_NOTE, MicSwipeAction.resolve(Direction.LEFT, state()))
        assertEquals(MicSwipeAction.NONE, MicSwipeAction.resolve(Direction.LEFT, state(processing = true)))
    }

    @Test
    fun noReleaseDirectionDoesNothing() {
        assertEquals(MicSwipeAction.NONE, MicSwipeAction.resolve(null, state(recording = true)))
    }

    @Test
    fun rawPreviewHiddenWhenUpMeansCloudReview() {
        assertTrue(MicSwipeAction.showsRawPreview(upArmed = true, recording = true, cloudPending = false))
        assertFalse(MicSwipeAction.showsRawPreview(upArmed = true, recording = true, cloudPending = true))
        assertTrue(MicSwipeAction.showsRawPreview(upArmed = true, recording = false, cloudPending = true))
        assertFalse(MicSwipeAction.showsRawPreview(upArmed = false, recording = false, cloudPending = false))
    }
}
