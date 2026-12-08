package org.aresfirst.marvin

internal data class FrcFieldContract(
    val config: com.areslib.state.RobotFieldConfig,
    val aprilTagLayout: edu.wpi.first.apriltag.AprilTagFieldLayout,
)

/** Pure field loader used by both the roboRIO and desktop simulation composition paths. */
internal object FrcFieldContractLoader {
    var error: String? = null
        private set

    fun load(bytes: ByteArray): FrcFieldContract? {
        error = null
        val config = runCatching {
            com.areslib.state.ValidatedRobotFieldLoader.load(
                bytes,
                requiredFieldType = com.areslib.state.FieldType.FRC,
                requireAprilTags = true,
            )
        }.getOrElse { failure ->
            error = failure.message ?: failure::class.java.simpleName
            return null
        }
        return runCatching {
            FrcFieldContract(
                config,
                com.areslib.frc.vision.FrcAprilTagFieldLayoutFactory.create(config),
            )
        }.getOrElse { failure ->
            error = failure.message ?: failure::class.java.simpleName
            null
        }
    }
}

internal fun loadFrcFieldContract(bytes: ByteArray): FrcFieldContract? = FrcFieldContractLoader.load(bytes)
