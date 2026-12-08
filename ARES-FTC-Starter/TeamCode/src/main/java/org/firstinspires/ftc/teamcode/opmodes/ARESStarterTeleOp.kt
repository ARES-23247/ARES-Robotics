// ARES OWNERSHIP: GENERATED STARTER
package org.firstinspires.ftc.teamcode.opmodes

import com.areslib.math.geometry.Pose2d
import com.areslib.math.geometry.Rotation2d
import com.areslib.util.PoseStorage
import com.qualcomm.robotcore.eventloop.opmode.TeleOp
import org.firstinspires.ftc.teamcode.dsl.AresTeleOpBase

/** Generic simulation-first TeleOp driven by the checked-in controller binding document. */
@TeleOp(name = "ARES Zero-Code TeleOp", group = "ARES")
class ARESStarterTeleOp : AresTeleOpBase() {
    override val allowGeneratedDrive: Boolean = true
    override fun define() = teleOp {
        onStart {
            // Standalone TeleOp (no prior Autonomous handoff) starts at 0 deg so pushing forward
            // on the left stick drives away from the driver without an unexpected 90 deg offset.
            if (PoseStorage.snapshot == null) {
                robot.base.resetPose(Pose2d(0.0, 0.0, Rotation2d(0.0)))
            }
        }
        // The checked-in .arescontrols document owns periodic driver behavior. This explicit
        // lifecycle hook keeps the shared FTC DSL's bounded-loop contract visible and testable.
        everyLoop { }
    }
}
