package com.areslib.ftc.vision

import com.areslib.hardware.vision.AprilTagClusterFmap
import com.areslib.hardware.vision.AprilTagClusterPipeline
import com.areslib.hardware.vision.ClusterTargetMeasurement
import com.areslib.hardware.vision.VisionIOInputs
import com.areslib.util.RobotClock
import com.qualcomm.hardware.limelightvision.LLFieldMap
import com.qualcomm.hardware.limelightvision.LLResult
import com.qualcomm.hardware.limelightvision.LLResultTypes
import com.qualcomm.hardware.limelightvision.Limelight3A
import org.firstinspires.ftc.robotcore.external.navigation.AngleUnit
import org.firstinspires.ftc.robotcore.external.navigation.DistanceUnit
import kotlin.math.cos
import kotlin.math.sin

/**
 * Allocation-free multi-pipeline MegaTag 1 joint-PnP cluster runtime for [FtcLimelightIO].
 *
 * Each configured [AprilTagClusterPipeline] owns one Limelight pipeline slot (`0..9`) with a
 * cluster-local `.fmap` centered on the shared aiming point. Frames are gated by latency,
 * freshness, pipeline index agreement, and active-cluster tag visibility. MegaTag 2 is never used
 * because moving/tilting clusters are not fixed to the field gyro frame.
 */
internal class FtcLimelightMegaTagClusterEngine(
    private val limelight: Limelight3A,
    private val sourceId: String,
) {
    private var pipelines = emptyArray<AprilTagClusterPipeline>()
    private var memberIds = emptyArray<IntArray>()
    private var tagCounts = IntArray(0)
    private var seenMasks = IntArray(0)
    private val output = ClusterTargetMeasurement()
    private var autoSwitch = true
    private var cameraPitchUpRadians = 0.0
    private var minUprightAlignment = 0.0
    private var blindToggleAfterEmptyMs = DEFAULT_BLIND_TOGGLE_EMPTY_MS
    private var requestedPipelineIndex = -1
    private var lastSwitchMs = Long.MIN_VALUE
    private var emptySinceMs = Long.MIN_VALUE

    val isConfigured: Boolean
        get() = pipelines.isNotEmpty()

    val activePipelineIndex: Int
        get() = requestedPipelineIndex

    fun clear() {
        pipelines = emptyArray()
        memberIds = emptyArray()
        tagCounts = IntArray(0)
        seenMasks = IntArray(0)
        requestedPipelineIndex = -1
        lastSwitchMs = Long.MIN_VALUE
        emptySinceMs = Long.MIN_VALUE
    }

    fun resetSession() {
        requestedPipelineIndex = -1
        lastSwitchMs = Long.MIN_VALUE
        emptySinceMs = Long.MIN_VALUE
    }

    fun configure(
        configured: List<AprilTagClusterPipeline>,
        uploadMaps: Boolean,
        autoSwitch: Boolean,
        cameraPitchUpRadians: Double = 0.0,
        minUprightAlignment: Double = 0.0,
        blindToggleAfterEmptyMs: Long = DEFAULT_BLIND_TOGGLE_EMPTY_MS,
    ) {
        require(cameraPitchUpRadians.isFinite()) { "Camera pitch must be finite" }
        require(minUprightAlignment.isFinite() && minUprightAlignment in -1.0..1.0) {
            "Minimum upright alignment must be in -1.0..1.0"
        }
        require(blindToggleAfterEmptyMs >= 0L) {
            "blindToggleAfterEmptyMs must be non-negative, got $blindToggleAfterEmptyMs"
        }
        require(configured.map { it.pipelineIndex }.distinct().size == configured.size) {
            "Duplicate Limelight pipeline index"
        }
        require(configured.map { it.cluster.id }.distinct().size == configured.size) {
            "Duplicate cluster ID"
        }
        val tagIds = HashSet<Int>()
        for (pipeline in configured) {
            for (member in pipeline.cluster.members) {
                require(tagIds.add(member.tagId)) { "Tag ${member.tagId} belongs to multiple clusters" }
            }
        }
        if (configured.isEmpty()) {
            clear()
            return
        }
        pipelines = configured.toTypedArray()
        memberIds = Array(configured.size) { index ->
            val members = configured[index].cluster.members
            IntArray(members.size) { m -> members[m].tagId }
        }
        tagCounts = IntArray(configured.size)
        seenMasks = IntArray(configured.size)
        this.autoSwitch = autoSwitch
        this.cameraPitchUpRadians = cameraPitchUpRadians
        this.minUprightAlignment = minUprightAlignment
        this.blindToggleAfterEmptyMs = blindToggleAfterEmptyMs
        requestedPipelineIndex = configured[0].pipelineIndex
        lastSwitchMs = Long.MIN_VALUE
        emptySinceMs = Long.MIN_VALUE

        if (uploadMaps) {
            uploadFieldmaps()
        }
        try {
            limelight.pipelineSwitch(requestedPipelineIndex)
        } catch (e: Throwable) {
            System.err.println(
                "FtcLimelightIO: Failed to switch to cluster pipeline $requestedPipelineIndex: ${e.message}"
            )
        }
    }

    fun uploadFieldmaps(): Boolean {
        if (pipelines.isEmpty()) return false
        var allSucceeded = true
        for (i in pipelines.indices) {
            val pipeline = pipelines[i]
            val fiducials = pipeline.cluster.members.sortedBy { it.tagId }.map { member ->
                LLFieldMap.Fiducial(
                    member.tagId,
                    pipeline.tagSizeMillimeters,
                    pipeline.family,
                    AprilTagClusterFmap.memberTransformMatrix(member),
                    true,
                )
            }
            val fieldMap = LLFieldMap(fiducials, AprilTagClusterFmap.DEFAULT_MAP_TYPE)
            val uploaded = try {
                limelight.uploadFieldmap(fieldMap, pipeline.pipelineIndex)
            } catch (e: Throwable) {
                System.err.println(
                    "FtcLimelightIO: Failed uploading cluster fmap '${pipeline.cluster.id}' to pipeline ${pipeline.pipelineIndex}: ${e.message}"
                )
                false
            }
            if (!uploaded) {
                allSucceeded = false
            }
        }
        return allSucceeded
    }

    fun selectCluster(clusterId: String): Boolean {
        if (pipelines.isEmpty()) return false
        for (i in pipelines.indices) {
            val pipeline = pipelines[i]
            if (pipeline.cluster.id == clusterId) {
                val switched = try {
                    limelight.pipelineSwitch(pipeline.pipelineIndex)
                } catch (_: Throwable) {
                    false
                }
                if (switched) {
                    requestedPipelineIndex = pipeline.pipelineIndex
                    lastSwitchMs = RobotClock.currentTimeMillis()
                    emptySinceMs = Long.MIN_VALUE
                }
                return switched
            }
        }
        return false
    }

    fun update(
        result: LLResult,
        fiducials: List<LLResultTypes.FiducialResult>,
        inputs: VisionIOInputs,
        resultsOut: ArrayList<ClusterTargetMeasurement>,
        maxStalenessMs: Long,
    ) {
        val captureLatency = result.captureLatency
        val targetingLatency = result.targetingLatency
        val latency = captureLatency + targetingLatency
        if (!captureLatency.isFinite() || captureLatency < 0.0 ||
            !targetingLatency.isFinite() || targetingLatency < 0.0 || latency > maxStalenessMs
        ) {
            return
        }
        val frame = result.getControlHubTimeStamp()
        val timestamp = frame - kotlin.math.ceil(latency).toLong()
        val now = RobotClock.currentTimeMillis()
        if (timestamp < 0 || timestamp > now || now - timestamp > maxStalenessMs) return

        tagCounts.fill(0)
        seenMasks.fill(0)
        for (i in fiducials.indices) {
            val tagId = fiducials[i].getFiducialId()
            var matched = false
            for (p in memberIds.indices) {
                val ids = memberIds[p]
                for (m in ids.indices) {
                    if (ids[m] == tagId) {
                        val bit = 1 shl m
                        if ((seenMasks[p] and bit) == 0) {
                            seenMasks[p] = seenMasks[p] or bit
                            tagCounts[p]++
                        }
                        matched = true
                        break
                    }
                }
                if (matched) break
            }
        }

        val reportedPipeline = result.getPipelineIndex()
        var activeIndex = -1
        for (p in pipelines.indices) {
            if (pipelines[p].pipelineIndex == reportedPipeline) {
                activeIndex = p
                break
            }
        }

        if (autoSwitch && (activeIndex < 0 || tagCounts[activeIndex] == 0)) {
            var bestOther = -1
            var bestCount = 0
            for (p in pipelines.indices) {
                val count = tagCounts[p]
                if (count > bestCount) {
                    bestCount = count
                    bestOther = p
                }
            }
            if (bestOther >= 0) {
                trySwitchPipeline(pipelines[bestOther].pipelineIndex, now, AUTO_SWITCH_COOLDOWN_MS)
            } else if (blindToggleAfterEmptyMs > 0L && pipelines.size > 1 &&
                activeIndex >= 0 && pipelines[activeIndex].pipelineIndex == requestedPipelineIndex
            ) {
                // Hard ID filters can hide tags from other pipelines; after seeing zero matching
                // tags for blindToggleAfterEmptyMs, toggle to the next configured pipeline slot.
                if (emptySinceMs == Long.MIN_VALUE || now < emptySinceMs) {
                    emptySinceMs = now
                } else if (now - emptySinceMs >= blindToggleAfterEmptyMs) {
                    val nextSlot = pipelines[(activeIndex + 1) % pipelines.size].pipelineIndex
                    trySwitchPipeline(nextSlot, now, blindToggleAfterEmptyMs)
                }
            }
        }

        // Fail closed while an asynchronous pipeline switch is in flight or an unconfigured slot is active.
        if (activeIndex < 0) return
        val activePipeline = pipelines[activeIndex]
        if (activePipeline.pipelineIndex != requestedPipelineIndex) return

        val visibleInActive = tagCounts[activeIndex]
        if (visibleInActive <= 0) return
        emptySinceMs = Long.MIN_VALUE

        // Use MegaTag 1 (getBotpose) exclusively; MegaTag 2 assumes field-fixed tag orientation.
        val botpose = result.getBotpose() ?: return
        val position = botpose.position
        val orientation = botpose.orientation
        val xb = DistanceUnit.METER.fromUnit(position.unit, position.x)
        val yb = DistanceUnit.METER.fromUnit(position.unit, position.y)
        val zb = DistanceUnit.METER.fromUnit(position.unit, position.z)
        val roll = orientation.getRoll(AngleUnit.RADIANS)
        val pitch = orientation.getPitch(AngleUnit.RADIANS)
        val yaw = orientation.getYaw(AngleUnit.RADIANS)

        val reportedTagCount = result.getBotposeTagCount()
        if (reportedTagCount > activePipeline.cluster.members.size) return

        if (!AprilTagClusterFmap.clusterLocalPoseToCameraOptical(
                xMeters = xb,
                yMeters = yb,
                zMeters = zb,
                rollRadians = roll,
                pitchRadians = pitch,
                yawRadians = yaw,
                maxRangeMeters = activePipeline.cluster.maxRangeMeters,
                out = output,
            )
        ) {
            return
        }

        output.clusterId = activePipeline.cluster.id
        output.sourceId = sourceId
        output.timestampMs = timestamp
        output.frameId = frame
        output.contributingTags =
            if (reportedTagCount in 1..visibleInActive) reportedTagCount else visibleInActive
        output.visibleTags = visibleInActive
        output.spreadMeters = 0.0
        resultsOut.add(output)
        inputs.clusterTargets = resultsOut

        // If the active cluster is upside down (or mid-tip below minUprightAlignment), switch away
        // to another cluster with visible tags—or blind-toggle to the next configured slot when
        // strict ID filters hide other clusters' tags.
        if (autoSwitch) {
            val alignment = -output.upY * cos(cameraPitchUpRadians) + output.upZ * sin(cameraPitchUpRadians)
            val upright = alignment.isFinite() &&
                if (minUprightAlignment == 0.0) alignment > 0.0 else alignment >= minUprightAlignment
            if (!upright) {
                var bestOther = -1
                var bestCount = 0
                for (p in pipelines.indices) {
                    if (p == activeIndex) continue
                    val count = tagCounts[p]
                    if (count > bestCount) {
                        bestCount = count
                        bestOther = p
                    }
                }
                if (bestOther >= 0) {
                    trySwitchPipeline(pipelines[bestOther].pipelineIndex, now, AUTO_SWITCH_COOLDOWN_MS)
                } else if (blindToggleAfterEmptyMs > 0L && pipelines.size > 1) {
                    val nextSlot = pipelines[(activeIndex + 1) % pipelines.size].pipelineIndex
                    trySwitchPipeline(nextSlot, now, blindToggleAfterEmptyMs)
                }
            }
        }
    }

    private fun trySwitchPipeline(targetSlot: Int, nowMs: Long, cooldownMs: Long) {
        val cooldownElapsed = lastSwitchMs == Long.MIN_VALUE ||
            nowMs < lastSwitchMs ||
            nowMs - lastSwitchMs >= cooldownMs
        if (targetSlot == requestedPipelineIndex || !cooldownElapsed) return
        val switched = try {
            limelight.pipelineSwitch(targetSlot)
        } catch (_: Throwable) {
            false
        }
        if (switched) {
            requestedPipelineIndex = targetSlot
            lastSwitchMs = nowMs
            emptySinceMs = Long.MIN_VALUE
        }
    }

    private companion object {
        const val AUTO_SWITCH_COOLDOWN_MS = 100L
        const val DEFAULT_BLIND_TOGGLE_EMPTY_MS = 200L
    }
}
