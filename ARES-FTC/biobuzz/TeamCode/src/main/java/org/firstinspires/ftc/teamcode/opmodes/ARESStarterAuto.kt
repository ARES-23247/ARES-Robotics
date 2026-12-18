// ARES OWNERSHIP: USER-OWNED
package org.firstinspires.ftc.teamcode.opmodes

import com.areslib.control.turret.AxonTurretServoController
import com.areslib.ftc.FtcBaseRobot
import com.areslib.state.Alliance
import com.areslib.util.RobotClock
import com.qualcomm.robotcore.eventloop.opmode.Autonomous
import org.firstinspires.ftc.teamcode.auto.BiobuzzAutoCapabilities
import org.firstinspires.ftc.teamcode.config.BiobuzzHardwareConfig
import org.firstinspires.ftc.teamcode.dsl.AresAutoBase
import org.firstinspires.ftc.teamcode.hardware.BiobuzzStatusLights
import org.firstinspires.ftc.teamcode.hardware.BiobuzzTurretHardware
import org.firstinspires.ftc.teamcode.shooter.BiobuzzFlywheelController
import org.firstinspires.ftc.teamcode.vision.BiobuzzAutoAimController
import org.firstinspires.ftc.teamcode.vision.BiobuzzTagClusters

/**
 * BIOBUZZ autonomous OpMode wired to the four field-geometry routines in `.ares/autonomous-catalog.json`
 * (`biobuzz-red-scoring`, `biobuzz-red-audience`, `biobuzz-blue-scoring`, `biobuzz-blue-audience`).
 *
 * Automatically binds the Axon turret servo + analog feedback wire ([BiobuzzTurretHardware]) when
 * present on hardware (falling back to fixed-chassis aiming in simulation), updates analog feedback
 * once per loop, runs closed-loop battery-compensated flywheel velocity control, and configures
 * Limelight 3A MegaTag 1 cluster pipelines on robot construction.
 */
@Autonomous(name = "BIOBUZZ Auto", group = "BIOBUZZ")
class ARESStarterAuto : AresAutoBase() {
    var useMegaTagClusterPipelines: Boolean = BiobuzzHardwareConfig.useMegaTagClusterPipelines
    var megaTagAllianceFilter: Alliance? = null
    var autoAim: BiobuzzAutoAimController = BiobuzzHardwareConfig.createAutoAimController()
    var flywheelController: BiobuzzFlywheelController = BiobuzzHardwareConfig.createFlywheelController()
    var turretHardware: BiobuzzTurretHardware? = null
    var turret: AxonTurretServoController? = null
    var turretServoSetter: ((Double) -> Unit)? = null
    var statusLights: BiobuzzStatusLights? = null

    override fun buildRobot(): AresRobot {
        check(!FtcBaseRobot.isAndroid || BiobuzzHardwareConfig.allowPhysicalHardware) {
            "Run 'BIOBUZZ Pit Bring-Up' first, then set BiobuzzHardwareConfig.allowPhysicalHardware = true."
        }
        val robot = super.buildRobot()
        if (turretHardware == null && turret == null) {
            turretHardware = BiobuzzTurretHardware.attach(hardwareMap)
        }
        if (statusLights == null) {
            statusLights = BiobuzzStatusLights.attach(hardwareMap)
        }
        val activeTurretHw = turretHardware?.takeIf { it.isReadyForControl }
        val activeTurret = turret ?: activeTurretHw?.controller
        val activeServoSetter = turretServoSetter ?: activeTurretHw?.let { hw -> hw::commandServo }

        autoAim = BiobuzzHardwareConfig.createAutoAimController(turretCameraActive = activeTurret != null)
        autoAim.reset()
        activeTurret?.reset()
        turretHardware?.readFeedback(RobotClock.currentTimeMillis())

        BiobuzzAutoCapabilities.registerAll(
            autoAim = autoAim,
            turret = activeTurret,
            turretServoSetter = activeServoSetter,
            flywheelController = flywheelController,
            batteryVoltageProvider = { robot.base.powerManager.batteryVoltage },
        )

        if (useMegaTagClusterPipelines) {
            val configuredPipelines = megaTagAllianceFilter?.let(BiobuzzTagClusters::pipelinesForAlliance)
                ?: BiobuzzTagClusters.pipelines
            robot.base.limelightIO?.configureMegaTagClusterPipelines(
                pipelines = configuredPipelines,
                uploadMaps = true,
                autoSwitch = true,
                cameraPitchUpRadians = autoAim.cameraPitchUpRadians,
                minUprightAlignment = autoAim.minUprightAlignment,
            )
        } else {
            robot.base.limelightIO?.configureTargetClusters(BiobuzzTagClusters.clusters)
        }
        return robot
    }

    override fun updateRobot(robot: AresRobot) {
        val nowMs = RobotClock.currentTimeMillis()
        // Single cached Axon analog wire read per loop so capture-time turret angles stay fresh.
        turretHardware?.readFeedback(nowMs)
        // Forward opposite-cell search hints to Limelight in MegaTag pipeline mode.
        autoAim.searchSuggestedClusterId?.let { suggestedId ->
            robot.base.limelightIO?.selectTargetCluster(suggestedId)
        }
        val state = robot.base.store.state
        val alliance = megaTagAllianceFilter ?: state.drive.alliance
        val fw = flywheelController.reusableDualCommand
        val turretHw = turretHardware
        val activeShooting = fw.primaryTargetRpm > 0.0
        val cameraLocked = autoAim.lastAimSource == BiobuzzAutoAimController.AimSource.CAMERA_FINE_TUNED
        statusLights?.update(
            nowMs = nowMs,
            alliance = alliance,
            isAiming = activeShooting || autoAim.isSearchingForTags,
            isCameraLocked = cameraLocked,
            isReadyToFire = fw.isReadyToFire && (turretHw == null || !turretHw.isReadyForControl || turretHw.controller.reusableCommand.isAtPosition),
            isHiveVisiblePassive = autoAim.hasFreshUprightAllianceCluster(state, nowMs, alliance == Alliance.RED),
            hasFault = fw.hasSyncFault || (turretHw != null && turretHw.isReadyForControl && !turretHw.isFeedbackHealthy),
            isSearching = autoAim.isSearchingForTags,
        )
        super.updateRobot(robot)
    }

    override fun safeRobot(activeRobot: AresRobot) {
        autoAim.reset()
        turretHardware?.reset()
        turret?.reset()
        statusLights?.safeStop()
        super.safeRobot(activeRobot)
    }
}
