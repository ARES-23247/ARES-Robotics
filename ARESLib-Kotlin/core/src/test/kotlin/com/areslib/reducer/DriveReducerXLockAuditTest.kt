package com.areslib.reducer

import com.areslib.action.RobotAction
import com.areslib.state.DriveMode
import com.areslib.state.DriveState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Verifies SetDriveMode clears isXLock when transitioning out of X_BRAKE. */
class DriveReducerXLockAuditTest {
    @Test
    fun `leaving X_BRAKE via SetDriveMode clears isXLock`() {
        val xLocked = DriveReducer.reduce(DriveState(), RobotAction.SetDriveMode(DriveMode.X_BRAKE))
        assertEquals(DriveMode.X_BRAKE, xLocked.driveMode)
        assertTrue(xLocked.isXLock)

        val headingHold = DriveReducer.reduce(xLocked, RobotAction.SetDriveMode(DriveMode.HEADING_HOLD))
        assertEquals(DriveMode.HEADING_HOLD, headingHold.driveMode)
        assertFalse(headingHold.isXLock, "Leaving X_BRAKE to HEADING_HOLD must clear isXLock")

        val positionHold = DriveReducer.reduce(xLocked, RobotAction.SetDriveMode(DriveMode.POSITION_HOLD))
        assertEquals(DriveMode.POSITION_HOLD, positionHold.driveMode)
        assertFalse(positionHold.isXLock, "Leaving X_BRAKE to POSITION_HOLD must clear isXLock")

        val teleop = DriveReducer.reduce(xLocked, RobotAction.SetDriveMode(DriveMode.TELEOP))
        assertEquals(DriveMode.TELEOP, teleop.driveMode)
        assertFalse(teleop.isXLock, "Leaving X_BRAKE to TELEOP must clear isXLock")
    }
}
