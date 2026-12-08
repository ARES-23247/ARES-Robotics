package org.aresfirst.marvin

import com.areslib.action.RobotAction
import com.areslib.drivetrain.SwerveOffsetData
import com.areslib.drivetrain.SwerveOffsetManager
import com.areslib.frc.FrcSwerveRobot
import com.areslib.frc.vision.FrcLocalizationCalibrationSession
import com.areslib.frc.vision.FrcVisionTracker
import com.areslib.hardware.drive.SwerveHardwareIO
import com.areslib.util.RobotClock
import edu.wpi.first.wpilibj.DriverStation
import edu.wpi.first.wpilibj.XboxController
import org.aresfirst.marvin.config.CanonicalDrivebaseConfig
import org.aresfirst.marvin.robot.FrcLocalizationCalibrationControls

internal fun installSwerveOffsetCalibrationListener(
    robot: FrcSwerveRobot,
    swerveIO: SwerveHardwareIO?,
    swerveCalibrationSamples: SwerveOffsetCalibrationSampleCache,
    calibrationEncoderPositions: DoubleArray,
) {
    robot.store.actionListener = { action ->
        if (action is RobotAction.CalibrateSwerveOffsets && swerveIO != null) {
            val nowMs = RobotClock.currentTimeMillis()
            if (swerveCalibrationSamples.copyFresh(nowMs, calibrationEncoderPositions)) {
                val activeOffsets = SwerveOffsetManager.loadOffsets(CanonicalDrivebaseConfig.profiledOffsets())
                val newOffsets = SwerveOffsetData(
                    frontLeft = activeOffsets.frontLeft - calibrationEncoderPositions[0],
                    frontRight = activeOffsets.frontRight - calibrationEncoderPositions[1],
                    backLeft = activeOffsets.backLeft - calibrationEncoderPositions[2],
                    backRight = activeOffsets.backRight - calibrationEncoderPositions[3],
                )
                SwerveOffsetManager.saveRuntimeOffsets(
                    newOffsets,
                    robot.telemetryManager.dataLoggingTelemetry,
                )
            } else {
                val message = "Swerve offset calibration rejected: four fresh, finite, plausible " +
                    "absolute-encoder readings are required"
                robot.telemetry.putString("Calibration/Swerve/Error", message)
                DriverStation.reportError(message, false)
            }
        }
    }
}

/** Coordinates Test-mode localization calibration session lifecycle and cleanup. */
internal class FrcTestCalibrationCoordinator {
    private var session: FrcLocalizationCalibrationSession? = null
    private var visionTracker: FrcVisionTracker? = null
    private var controls: FrcLocalizationCalibrationControls? = null

    val isActive: Boolean get() = session != null

    fun start(robot: FrcSwerveRobot) {
        session?.close()
        val tracker = robot.visionTracker as? FrcVisionTracker
        visionTracker = tracker
        val created = FrcLocalizationCalibrationSession(
            store = robot.store,
            swerveIO = robot.swerveDrivetrainIO,
            measurementsProvider = { tracker?.visionInputs?.measurements ?: emptyList() },
        )
        session = created
        controls = FrcLocalizationCalibrationControls(
            session = created,
            timestampMs = { RobotClock.currentTimeMillis() },
        ).also { it.reset() }
    }

    fun update(controller: XboxController, robot: FrcSwerveRobot, homingComboPressed: Boolean) {
        controls?.update(
            controller = controller,
            tracker = visionTracker,
            telemetry = robot.telemetry,
            homingComboPressed = homingComboPressed,
        )
    }

    fun stop() {
        try {
            visionTracker?.fusionEnabled = true
            session?.close()
        } finally {
            visionTracker = null
            session = null
            controls = null
        }
    }
}
