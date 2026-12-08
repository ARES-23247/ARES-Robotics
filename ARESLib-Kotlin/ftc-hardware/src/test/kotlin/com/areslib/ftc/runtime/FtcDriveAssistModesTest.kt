package com.areslib.ftc.runtime

import com.areslib.state.RobotState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FtcDriveAssistModesTest {
    @Test
    fun `position hold requires explicit enable and fresh valid motion feedback`() {
        val modes = FtcDriveAssistModes()
        val healthy = RobotState().copy(
            drive = RobotState().drive.copy(
                measuredMotionValid = true,
                poseEstimator = RobotState().drive.poseEstimator.copy(lastObservationTimestampMs = 100L),
            ),
        )

        assertFalse(modes.positionHoldAllowed(healthy, nowMs = 120L, staleFeedbackTimeoutMs = 50L))
        modes.positionHoldEnabled = true
        assertTrue(modes.positionHoldAllowed(healthy, nowMs = 120L, staleFeedbackTimeoutMs = 50L))
        assertFalse(modes.positionHoldAllowed(healthy, nowMs = 151L, staleFeedbackTimeoutMs = 50L))
        assertFalse(
            modes.positionHoldAllowed(
                healthy.copy(drive = healthy.drive.copy(measuredMotionValid = false)),
                nowMs = 120L,
                staleFeedbackTimeoutMs = 50L,
            ),
        )
    }

    @Test
    fun `slow mode toggles speed scale and clamps out-of-range or non-finite values safely`() {
        val modes = FtcDriveAssistModes()
        assertEquals(1.0, modes.effectiveDriveSpeedScale(), 1e-9)
        assertFalse(modes.isSlowModeEnabled())

        modes.setSlowMode(true)
        assertTrue(modes.isSlowModeEnabled())
        assertEquals(FtcDriveAssistModes.DEFAULT_SLOW_MODE_SCALE, modes.effectiveDriveSpeedScale(), 1e-9)

        modes.toggleSlowMode()
        assertFalse(modes.isSlowModeEnabled())
        assertEquals(1.0, modes.effectiveDriveSpeedScale(), 1e-9)

        modes.driveSpeedScale = 0.01
        assertEquals(FtcDriveAssistModes.MIN_DRIVE_SPEED_SCALE, modes.effectiveDriveSpeedScale(), 1e-9)

        modes.driveSpeedScale = Double.NaN
        assertEquals(1.0, modes.effectiveDriveSpeedScale(), 1e-9)
    }
}
