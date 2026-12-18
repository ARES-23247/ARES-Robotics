package com.areslib.codegen

import com.areslib.drivetrain.DrivetrainComponentDocument

/** Emits FTC Control Hub IMU orientation properties and default-PIDF helper for generated runtimes. */
internal fun StringBuilder.appendFtcImuOrientationProperties(gyro: DrivetrainComponentDocument?) {
    val imuLogo = gyro?.imuLogoFacingDirection?.name ?: "UP"
    val imuUsb = gyro?.imuUsbFacingDirection?.name ?: "FORWARD"
    appendLine("    /** Control Hub logo facing direction for the FTC IMU component. */")
    appendLine("    val imuLogoFacingDirection: RevHubOrientationOnRobot.LogoFacingDirection get() = RevHubOrientationOnRobot.LogoFacingDirection.$imuLogo")
    appendLine("    /** Control Hub USB ports facing direction for the FTC IMU component. */")
    appendLine("    val imuUsbFacingDirection: RevHubOrientationOnRobot.UsbFacingDirection get() = RevHubOrientationOnRobot.UsbFacingDirection.$imuUsb")
}

internal fun StringBuilder.appendFtcImuOrientationArgs() {
    appendLine("            imuLogoFacingDirection = imuLogoFacingDirection,")
    appendLine("            imuUsbFacingDirection = imuUsbFacingDirection,")
}

internal fun StringBuilder.appendFtcMotorPidfDefaultHelper() {
    appendLine("    /** Zero custom gains mean: retain the motor type's FTC SDK controller defaults. */")
    appendLine("    private fun isDefaultMotorPidf(gains: PIDFCoefficients): Boolean =")
    appendLine("        gains.kP == 0.0 && gains.kI == 0.0 && gains.kD == 0.0 && gains.kF == 0.0")
}
