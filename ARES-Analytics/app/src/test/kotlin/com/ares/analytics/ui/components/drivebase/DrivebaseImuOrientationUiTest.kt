package com.ares.analytics.ui.components.drivebase

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.ares.analytics.service.drivebase.DriveHardwareDeclaration
import com.ares.analytics.service.drivebase.DriveHardwareRole
import com.ares.analytics.ui.theme.AresTheme
import com.areslib.subsystem.SubsystemHubFacingDirection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

@OptIn(ExperimentalTestApi::class)
class DrivebaseImuOrientationUiTest {
    @Test
    fun `gyro hardware editor renders IMU orientation controls and keeps logo and USB perpendicular`() = runComposeUiTest {
        var latestDevice: DriveHardwareDeclaration? = null
        setContent {
            AresTheme {
                var device by remember {
                    mutableStateOf(
                        DriveHardwareDeclaration(
                            id = "drive.gyro.imu",
                            displayName = "Control Hub IMU",
                            role = DriveHardwareRole.GYRO,
                            hardwareName = "imu",
                            imuLogoFacingDirection = SubsystemHubFacingDirection.RIGHT,
                            imuUsbFacingDirection = SubsystemHubFacingDirection.UP,
                        ),
                    )
                }
                HardwareEditor(
                    device = device,
                    hardware = listOf(device),
                    advanced = false,
                    onUpdate = {
                        device = it
                        latestDevice = it
                    },
                    onRemove = {},
                )
            }
        }

        onNodeWithText("CONTROL HUB IMU MOUNTING ORIENTATION").assertIsDisplayed()
        onNodeWithText("Logo facing · RIGHT").assertIsDisplayed()
        onNodeWithText("USB ports facing · UP").assertIsDisplayed()

        // Selecting UP for Logo while USB is UP must auto-adjust USB to a perpendicular face
        onNodeWithText("Logo facing · RIGHT").performClick()
        onNodeWithText("UP").performClick()

        val updated = latestDevice
        assertEquals(SubsystemHubFacingDirection.UP, updated?.imuLogoFacingDirection)
        assertNotEquals(SubsystemHubFacingDirection.UP, updated?.imuUsbFacingDirection)
        assertNotEquals(SubsystemHubFacingDirection.DOWN, updated?.imuUsbFacingDirection)
    }
}
