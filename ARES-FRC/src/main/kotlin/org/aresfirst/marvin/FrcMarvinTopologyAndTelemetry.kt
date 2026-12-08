package org.aresfirst.marvin

import com.areslib.frc.FrcSwerveRobot
import com.areslib.hardware.HardwareRegistry
import com.areslib.hardware.actuator.ClimberIO
import com.areslib.hardware.actuator.CowlIO
import com.areslib.hardware.actuator.FeederIO
import com.areslib.hardware.actuator.FloorIO
import com.areslib.hardware.actuator.FlywheelIO
import com.areslib.hardware.actuator.IntakeIO
import com.areslib.hardware.drive.SwerveHardwareIO
import com.areslib.hardware.vision.VisionIO
import edu.wpi.first.wpilibj.RobotBase
import org.aresfirst.marvin.generated.drivebase.GeneratedAresDrivebaseConfig
import org.aresfirst.marvin.marvin.marvin

internal fun registerMarvinMechanismTopology(
    hardwareRegistry: HardwareRegistry,
    flywheelIO: FlywheelIO,
    cowlIO: CowlIO,
    intakeIO: IntakeIO,
    feederIO: FeederIO,
    floorIO: FloorIO,
    climberIO: ClimberIO,
) {
    // Register each logical mechanism once for lifecycle/telemetry and attach its physical CAN
    // identity for dashboard topology discovery. Multi-motor mechanisms retain every member ID
    // in metadata while canId identifies the primary controller.
    hardwareRegistry.registerDevice("Flywheel", flywheelIO, marvinCanTopology("Flywheel", 9, 9, 10, 11, 12))
    hardwareRegistry.registerDevice("Cowl", cowlIO, marvinCanTopology("Cowl", 13, 13))
    hardwareRegistry.registerDevice("Intake", intakeIO, marvinCanTopology("Intake", 14, 14, 15))
    hardwareRegistry.registerDevice("Feeder", feederIO, marvinCanTopology("Feeder", 20, 20))
    hardwareRegistry.registerDevice("Floor", floorIO, marvinCanTopology("Floor", 16, 16))
    hardwareRegistry.registerDevice("Climber", climberIO, marvinCanTopology("Climber", 19, 19))
}

internal fun registerMarvinSwerveAndVisionTopology(
    hardwareRegistry: HardwareRegistry,
    swerveIO: SwerveHardwareIO?,
    visionIO: VisionIO?,
) {
    if (swerveIO != null) {
        hardwareRegistry.registerDevice(
            "Swerve",
            swerveIO,
            com.areslib.telemetry.schema.TopologyNode(
                id = "Swerve",
                type = com.areslib.telemetry.schema.TopologyNodeType.CANIVORE,
                displayName = "CTRE Swerve (${GeneratedAresDrivebaseConfig.CTRE_CAN_BUS})",
                canBus = GeneratedAresDrivebaseConfig.CTRE_CAN_BUS,
                connectionType = "CAN-FD",
                metadata = mapOf(
                    "driveMotorCanIds" to "8,2,6,4",
                    "steerMotorCanIds" to "7,1,5,3",
                    "encoderCanIds" to "14,11,13,12",
                    "pigeonCanId" to "9",
                ),
            ),
        )
    }
    if (visionIO != null) {
        hardwareRegistry.registerDevice(
            "Vision",
            visionIO,
            com.areslib.telemetry.schema.TopologyNode(
                id = "Vision",
                type = com.areslib.telemetry.schema.TopologyNodeType.CAMERA,
                displayName = "Dual Limelight",
                connectionType = "NetworkTables",
                metadata = mapOf("sources" to "limelight-shooter,limelight-back"),
            ),
        )
    }
}

internal fun installMarvinTelemetryPublisher(
    robot: FrcSwerveRobot,
    superstructureTelemetry: DoubleArray,
    can2UtilizationProvider: () -> Double,
) {
    robot.telemetryManager.customPublishers.add { state, telemetry ->
        val marvin = state.superstructure.marvin
        superstructureTelemetry[0] = marvin.flywheel.velocityRpm
        superstructureTelemetry[1] = marvin.flywheel.targetVelocityRpm
        superstructureTelemetry[2] = marvin.cowl.angleRotations
        superstructureTelemetry[3] = marvin.cowl.targetAngleRotations
        superstructureTelemetry[4] = marvin.intake.pivotAngleDegrees
        superstructureTelemetry[5] = marvin.intake.targetAngleDegrees
        superstructureTelemetry[6] = if (marvin.intake.isDeployed) 1.0 else 0.0
        superstructureTelemetry[7] = marvin.intake.rollerVelocityRps
        superstructureTelemetry[8] = marvin.feeder.velocityRps
        superstructureTelemetry[9] = if (marvin.feeder.gamePieceDetected) 1.0 else 0.0
        superstructureTelemetry[10] = marvin.floor.velocityRps
        superstructureTelemetry[11] = marvin.climber.positionRotations
        superstructureTelemetry[12] = marvin.climber.targetVoltage
        superstructureTelemetry[13] = if (marvin.slamtakeActive) 1.0 else 0.0
        telemetry.putDoubleArray("Superstructure/PackedState", superstructureTelemetry)
        telemetry.putBoolean("Safety/MechanismFaultLatched", marvin.mechanismSafetyFaultLatched)
        telemetry.putString("Safety/MechanismFaultReason", marvin.mechanismSafetyFaultReason)
        val loopCounter = state.timestampMs / 20 // 50Hz
        val can2Utilization = can2UtilizationProvider()
        if (RobotBase.isReal() && loopCounter % 25L == 0L && can2Utilization.isFinite()) { // 2Hz
            telemetry.putNumber("${GeneratedAresDrivebaseConfig.CTRE_CAN_BUS}/BusUtilization", can2Utilization)
        }
    }
}
