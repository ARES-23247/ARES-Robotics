package com.ares.analytics.ui.components.biobuzz

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ares.analytics.ui.theme.AresAmber
import com.ares.analytics.ui.theme.AresBackground
import com.ares.analytics.ui.theme.AresBorder
import com.ares.analytics.ui.theme.AresCyan
import com.ares.analytics.ui.theme.AresGold
import com.ares.analytics.ui.theme.AresGreen
import com.ares.analytics.ui.theme.AresRed
import com.ares.analytics.ui.theme.AresSurface
import com.ares.analytics.ui.theme.AresTextPrimary
import com.ares.analytics.ui.theme.AresTextSecondary
import com.areslib.control.ballistics.BiobuzzBallisticSolver
import com.areslib.math.geometry.Pose2d
import com.areslib.math.geometry.Rotation2d
import org.ares.biobuzz.BallKind
import org.ares.biobuzz.BiobuzzField
import org.ares.biobuzz.BiobuzzSnapshot
import org.ares.biobuzz.FlowerView
import org.ares.biobuzz.HiveView
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max

/**
 * Summary of a BIOBUZZ Hive's upward cell mass relative to the `0.440 lb` (`8 Pollen` / `5 Nectar`) detent threshold.
 */
data class BiobuzzTippingSummary(
    val red: Boolean,
    val upwardCellIndex: Int,
    val pollenCount: Int,
    val nectarCount: Int,
    val currentMassKg: Double,
    val thresholdMassKg: Double,
    val currentMassLbs: Double,
    val thresholdMassLbs: Double,
    val loadFraction: Double,
    val remainingPollenToTip: Int,
    val remainingNectarToTip: Int,
    val tipping: Boolean,
    val tips: Int,
    val statusBadge: String,
)

/**
 * Live BIOBUZZ match score and container status summary derived from [BiobuzzSnapshot].
 */
data class BiobuzzScoreBreakdown(
    val redScore: Int,
    val blueScore: Int,
    val redHiveTips: Int,
    val blueHiveTips: Int,
    val redHiveBalls: Int,
    val blueHiveBalls: Int,
    val redFlowerBalls: Int,
    val blueFlowerBalls: Int,
    val blockedFlowerIndices: List<Int>,
)

/**
 * Predicted 3D descending-arc landing point and receiver alignment state for HUD rendering.
 */
data class BiobuzzReticlePoint(
    val label: String,
    val voltage: Double,
    val nozzleX: Double,
    val nozzleY: Double,
    val landingX: Double,
    val landingY: Double,
    val targetZ: Double,
    val timeOfFlightSeconds: Double,
    val isAlignedWithReceiver: Boolean,
    val alignedReceiverName: String?,
)

/**
 * Complete tactical HUD model computed from a [BiobuzzSnapshot].
 */
data class BiobuzzTacticalHudState(
    val score: BiobuzzScoreBreakdown,
    val hiveSummaries: List<BiobuzzTippingSummary>,
    val flowerBlockedFlags: List<Boolean>,
    val flowerReticle: BiobuzzReticlePoint?,
    val hiveReticle: BiobuzzReticlePoint?,
)

object BiobuzzTacticalCalculator {
    const val DETENT_LOAD_LBS: Double = 0.440
    const val POLLEN_MASS_LBS: Double = 0.055
    const val NECTAR_MASS_LBS: Double = 0.091
    val DETENT_LOAD_KG: Double = 8.0 * BallKind.POLLEN.massKg

    const val FLOWER_SHOT_PRESET_VOLTAGE: Double = 6.372413793103449
    const val HIVE_SHOT_PRESET_VOLTAGE: Double = 12.0

    const val POINTS_PER_HIVE_TIP: Int = 20
    const val POINTS_PER_HIVE_BALL: Int = 3
    const val POINTS_PER_FLOWER_POLLEN: Int = 2
    const val POINTS_PER_FLOWER_NECTAR: Int = 4

    private val solver = BiobuzzBallisticSolver()

    /**
     * Returns `true` when a Flower's bottom slot (`index 0`) contains a Nectar ball,
     * which physically blocks bottom Pollen retrieval.
     */
    fun isFlowerBottomBlocked(flower: FlowerView): Boolean {
        val bottom = flower.contents.firstOrNull() ?: return false
        return bottom != BallKind.POLLEN
    }

    /**
     * Computes the exact detent tipping load summary for a [HiveView].
     */
    fun computeHiveTippingSummary(hive: HiveView): BiobuzzTippingSummary {
        val activeContents = hive.contents
        val pollen = activeContents.count { it == BallKind.POLLEN }
        val nectar = activeContents.size - pollen
        val massKg = activeContents.sumOf { it.massKg }
        val massLbs = pollen * POLLEN_MASS_LBS + nectar * NECTAR_MASS_LBS
        val fraction = (massKg / DETENT_LOAD_KG).coerceIn(0.0, 1.0)
        val deficitKg = max(0.0, DETENT_LOAD_KG - massKg - 1e-9)
        val remPollen = if (deficitKg <= 0.0) 0 else ceil(deficitKg / BallKind.POLLEN.massKg).toInt()
        val remNectar = if (deficitKg <= 0.0) 0 else ceil(deficitKg / BallKind.RED_NECTAR.massKg).toInt()

        val badge = when {
            hive.tipping -> "TIPPING!"
            remPollen == 0 -> "READY TO TIP"
            else -> "${(fraction * 100.0).toInt()}% · ${remPollen}P/${remNectar}N to tip"
        }

        return BiobuzzTippingSummary(
            red = hive.red,
            upwardCellIndex = hive.upward,
            pollenCount = pollen,
            nectarCount = nectar,
            currentMassKg = massKg,
            thresholdMassKg = DETENT_LOAD_KG,
            currentMassLbs = massLbs,
            thresholdMassLbs = DETENT_LOAD_LBS,
            loadFraction = fraction,
            remainingPollenToTip = remPollen,
            remainingNectarToTip = remNectar,
            tipping = hive.tipping,
            tips = hive.tips,
            statusBadge = badge,
        )
    }

    /**
     * Computes live Red and Blue match score breakdown from [BiobuzzSnapshot].
     */
    fun computeScoreBreakdown(state: BiobuzzSnapshot): BiobuzzScoreBreakdown {
        val redHive = state.hives.firstOrNull { it.red }
        val blueHive = state.hives.firstOrNull { !it.red }

        val redTips = redHive?.tips ?: 0
        val blueTips = blueHive?.tips ?: 0
        val redHiveBalls = redHive?.contents?.size ?: 0
        val blueHiveBalls = blueHive?.contents?.size ?: 0

        // Flowers 0 & 1 are in the +Y (Red) half; Flowers 2 & 3 are in the -Y (Blue) half.
        // Red Nectar anywhere in Flowers scores for Red; Blue Nectar anywhere in Flowers scores for Blue.
        var redFlowerPoints = 0
        var blueFlowerPoints = 0
        var redFlowerCount = 0
        var blueFlowerCount = 0
        val blockedIndices = mutableListOf<Int>()

        state.flowers.forEachIndexed { idx, flower ->
            if (isFlowerBottomBlocked(flower)) {
                blockedIndices.add(idx)
            }
            val isRedSideFlower = flower.y >= 0.0
            for (ball in flower.contents) {
                when (ball) {
                    BallKind.POLLEN -> {
                        if (isRedSideFlower) {
                            redFlowerPoints += POINTS_PER_FLOWER_POLLEN
                            redFlowerCount++
                        } else {
                            blueFlowerPoints += POINTS_PER_FLOWER_POLLEN
                            blueFlowerCount++
                        }
                    }
                    BallKind.RED_NECTAR -> {
                        redFlowerPoints += POINTS_PER_FLOWER_NECTAR
                        redFlowerCount++
                    }
                    BallKind.BLUE_NECTAR -> {
                        blueFlowerPoints += POINTS_PER_FLOWER_NECTAR
                        blueFlowerCount++
                    }
                }
            }
        }

        val redScore = redTips * POINTS_PER_HIVE_TIP + redHiveBalls * POINTS_PER_HIVE_BALL + redFlowerPoints
        val blueScore = blueTips * POINTS_PER_HIVE_TIP + blueHiveBalls * POINTS_PER_HIVE_BALL + blueFlowerPoints

        return BiobuzzScoreBreakdown(
            redScore = redScore,
            blueScore = blueScore,
            redHiveTips = redTips,
            blueHiveTips = blueTips,
            redHiveBalls = redHiveBalls,
            blueHiveBalls = blueHiveBalls,
            redFlowerBalls = redFlowerCount,
            blueFlowerBalls = blueFlowerCount,
            blockedFlowerIndices = blockedIndices,
        )
    }

    /**
     * Computes the complete [BiobuzzTacticalHudState] including descending-arc landing reticles for
     * both Flower (`6.37 V`) and Hive (`12.0 V`) shots from the robot's current pose.
     */
    fun computeHudState(
        state: BiobuzzSnapshot,
        robotVxMps: Double = 0.0,
        robotVyMps: Double = 0.0,
    ): BiobuzzTacticalHudState {
        val pose = Pose2d(state.x, state.y, Rotation2d(state.heading))
        val nozzleX = state.x + BiobuzzBallisticSolver.DEFAULT_NOZZLE_FORWARD_METERS * cos(state.heading)
        val nozzleY = state.y + BiobuzzBallisticSolver.DEFAULT_NOZZLE_FORWARD_METERS * kotlin.math.sin(state.heading)

        val nextBallDiameter = state.inventory.firstOrNull()?.diameter ?: BallKind.POLLEN.diameter
        val flowerTargetZ = BiobuzzField.FLOWER_MOUTH_HEIGHT + nextBallDiameter / 2.0
        val hiveTargetZ = 1.46 + nextBallDiameter / 2.0

        val flowerLanding = BiobuzzBallisticSolver.LandingPrediction()
        solver.predictLandingPoint(
            robotPose = pose,
            flywheelVoltage = FLOWER_SHOT_PRESET_VOLTAGE,
            targetHeightMeters = flowerTargetZ,
            robotVxMps = robotVxMps,
            robotVyMps = robotVyMps,
            out = flowerLanding,
        )
        val flowerReticle = if (flowerLanding.reachesTargetHeight) {
            var alignedFlower: String? = null
            val flowerClearance = max(0.06, BiobuzzField.FLOWER_MOUTH_RADIUS)
            for ((idx, f) in state.flowers.withIndex()) {
                if (hypot(flowerLanding.landingX - f.x, flowerLanding.landingY - f.y) <= flowerClearance) {
                    alignedFlower = "F${idx + 1}"
                    break
                }
            }
            BiobuzzReticlePoint(
                label = alignedFlower?.let { "FLOWER LOCK ($it)" } ?: "FLOWER ARC",
                voltage = FLOWER_SHOT_PRESET_VOLTAGE,
                nozzleX = nozzleX,
                nozzleY = nozzleY,
                landingX = flowerLanding.landingX,
                landingY = flowerLanding.landingY,
                targetZ = flowerTargetZ,
                timeOfFlightSeconds = flowerLanding.timeOfFlightSeconds,
                isAlignedWithReceiver = alignedFlower != null,
                alignedReceiverName = alignedFlower,
            )
        } else null

        val hiveLanding = BiobuzzBallisticSolver.LandingPrediction()
        solver.predictLandingPoint(
            robotPose = pose,
            flywheelVoltage = HIVE_SHOT_PRESET_VOLTAGE,
            targetHeightMeters = hiveTargetZ,
            robotVxMps = robotVxMps,
            robotVyMps = robotVyMps,
            out = hiveLanding,
        )
        val hiveReticle = if (hiveLanding.reachesTargetHeight) {
            var alignedHive: String? = null
            for (hive in state.hives) {
                if (hive.tipping) continue
                val sign = if (hive.upward == 0) -1.0 else 1.0
                val cx = hive.x + sign * BiobuzzField.CELL_OFFSET * cos(hive.angle)
                val halfDepth = (BiobuzzField.CELL_DEPTH - nextBallDiameter) / 2.0
                val halfWidth = (BiobuzzField.CELL_WIDTH - nextBallDiameter) / 2.0
                if (abs(hiveLanding.landingX - cx) <= halfDepth && abs(hiveLanding.landingY - hive.y) <= halfWidth) {
                    alignedHive = if (hive.red) "RED HIVE" else "BLUE HIVE"
                    break
                }
            }
            BiobuzzReticlePoint(
                label = alignedHive?.let { "HIVE LOCK ($it)" } ?: "HIVE ARC",
                voltage = HIVE_SHOT_PRESET_VOLTAGE,
                nozzleX = nozzleX,
                nozzleY = nozzleY,
                landingX = hiveLanding.landingX,
                landingY = hiveLanding.landingY,
                targetZ = hiveTargetZ,
                timeOfFlightSeconds = hiveLanding.timeOfFlightSeconds,
                isAlignedWithReceiver = alignedHive != null,
                alignedReceiverName = alignedHive,
            )
        } else null

        return BiobuzzTacticalHudState(
            score = computeScoreBreakdown(state),
            hiveSummaries = state.hives.map(::computeHiveTippingSummary),
            flowerBlockedFlags = state.flowers.map(::isFlowerBottomBlocked),
            flowerReticle = flowerReticle,
            hiveReticle = hiveReticle,
        )
    }
}

/**
 * Rich BIOBUZZ Scoreboard, 4-Slot FIFO Magazine, and Hive Tipping Status banner for [com.ares.analytics.ui.components.dashboard.FieldViewerCard].
 */
@Composable
fun BiobuzzScoreboardBanner(
    state: BiobuzzSnapshot,
    modifier: Modifier = Modifier,
) {
    val hud = BiobuzzTacticalCalculator.computeHudState(state)
    val score = hud.score

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(AresSurface.copy(alpha = 0.75f), RoundedCornerShape(8.dp))
            .border(1.dp, AresBorder, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        // Top Row: Live Scoreboard + 4-Slot FIFO Robot Magazine
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Live Red vs Blue Scoreboard
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .background(AresRed.copy(alpha = 0.22f), RoundedCornerShape(4.dp))
                        .border(1.dp, AresRed.copy(alpha = 0.7f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = "RED ${score.redScore} pts (${score.redHiveTips} tips)",
                        color = AresRed,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text("vs", color = AresTextSecondary, fontSize = 10.sp)
                Box(
                    modifier = Modifier
                        .background(AresCyan.copy(alpha = 0.22f), RoundedCornerShape(4.dp))
                        .border(1.dp, AresCyan.copy(alpha = 0.7f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = "BLUE ${score.blueScore} pts (${score.blueHiveTips} tips)",
                        color = AresCyan,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            // 4-Slot FIFO Robot Magazine
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "FIFO MAG (${state.inventory.size}/4):",
                    color = AresTextSecondary,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                for (slot in 0 until 4) {
                    val ball = state.inventory.getOrNull(slot)
                    val ballColor = when (ball) {
                        BallKind.POLLEN -> AresGold
                        BallKind.RED_NECTAR -> AresRed
                        BallKind.BLUE_NECTAR -> AresCyan
                        null -> AresBackground
                    }
                    val slotLabel = when (ball) {
                        BallKind.POLLEN -> if (slot == 0) "1:P" else "P"
                        BallKind.RED_NECTAR -> if (slot == 0) "1:RN" else "RN"
                        BallKind.BLUE_NECTAR -> if (slot == 0) "1:BN" else "BN"
                        null -> "${slot + 1}"
                    }
                    Box(
                        modifier = Modifier
                            .background(
                                color = if (ball != null) ballColor.copy(alpha = 0.28f) else AresBackground.copy(alpha = 0.6f),
                                shape = RoundedCornerShape(4.dp),
                            )
                            .border(
                                width = if (slot == 0 && ball != null) 1.5.dp else 1.dp,
                                color = if (ball != null) ballColor else AresBorder,
                                shape = RoundedCornerShape(4.dp),
                            )
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = slotLabel,
                            color = if (ball != null) AresTextPrimary else AresTextSecondary,
                            fontSize = 9.sp,
                            fontWeight = if (slot == 0) FontWeight.Bold else FontWeight.Normal,
                        )
                    }
                }
            }
        }

        // Middle Row: Red & Blue Hive Detent Tipping Gauges + Reticle Lock / Flower Blocker Status
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (hiveSummary in hud.hiveSummaries) {
                    val hiveLabel = if (hiveSummary.red) "Red Hive" else "Blue Hive"
                    val hiveColor = if (hiveSummary.red) AresRed else AresCyan
                    Text(
                        text = "$hiveLabel C${hiveSummary.upwardCellIndex + 1}: ${hiveSummary.statusBadge}",
                        color = if (hiveSummary.tipping) AresGreen else hiveColor,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            val lockBadge = hud.hiveReticle?.takeIf { it.isAlignedWithReceiver }?.label
                ?: hud.flowerReticle?.takeIf { it.isAlignedWithReceiver }?.label
            if (lockBadge != null) {
                Text(
                    text = "● $lockBadge",
                    color = AresGreen,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                )
            } else if (score.blockedFlowerIndices.isNotEmpty()) {
                val blockedNames = score.blockedFlowerIndices.joinToString(",") { "F${it + 1}" }
                Text(
                    text = "⚠ Bottom Blocked: $blockedNames",
                    color = AresAmber,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            } else {
                Text(
                    text = "HP Reserve: Q Red (${state.redReserve}) · E Blue (${state.blueReserve})",
                    color = AresTextSecondary,
                    fontSize = 10.sp,
                )
            }
        }

        Text(
            text = "J/A: Intake · L/B: Hive Shot · U/X: Flower Shot · LB/RB: Auto-Aim Hive/Flower · Shift/RT: Feed",
            color = AresTextSecondary,
            fontSize = 9.sp,
        )
    }
}
