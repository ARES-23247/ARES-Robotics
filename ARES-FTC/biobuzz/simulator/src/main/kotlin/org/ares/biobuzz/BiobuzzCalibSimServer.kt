package org.ares.biobuzz

import com.areslib.networktables.NT4Server
import com.areslib.telemetry.schema.ShotCalibProtocol

/**
 * Headless NT4 desktop server running [BiobuzzCalibSimWorld] for end-to-end closed-loop
 * verification of the Python AI shot auto-calibrator over real NT4 WebSockets (`:5810`).
 *
 * Usage:
 *   `--port=5810`   NT4 WebSocket port (default `5810`)
 *   `--tick-ms=20`  Wall-clock sleep per 20 ms simulated tick (`--tick-ms=5` runs 4x faster)
 *   `--batch=10`    Initial balls per batch (default `10`)
 */
object BiobuzzCalibSimServer {
    const val SIM_CONTROL_TOPIC: String = "ARES/Calib/simControl"

    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.firstOrNull { it.startsWith("--port=") }?.substringAfter("=")?.toIntOrNull() ?: 5810
        val wallTickMs = args.firstOrNull { it.startsWith("--tick-ms=") }?.substringAfter("=")?.toLongOrNull() ?: 20L
        val batchSize = args.firstOrNull { it.startsWith("--batch=") }?.substringAfter("=")?.toIntOrNull() ?: 10

        val server = NT4Server.createInstance("127.0.0.1", port)
        val world = BiobuzzCalibSimWorld(initialBatchSize = batchSize)
        val commandBuffer = DoubleArray(ShotCalibProtocol.COMMAND_VALUE_COUNT)
        var lastControlToken = ""

        println("BIOBUZZ_CALIB_SIM_READY port=$port batch=$batchSize wallTickMs=$wallTickMs")
        System.out.flush()

        Runtime.getRuntime().addShutdownHook(Thread {
            runCatching { server.stop() }
        })

        try {
            while (!Thread.currentThread().isInterrupted) {
                val controlToken = NT4Server.getString(SIM_CONTROL_TOPIC, "")
                if (controlToken.isNotEmpty() && controlToken != lastControlToken) {
                    lastControlToken = controlToken
                    if (controlToken.startsWith("DUMP_BATCH")) {
                        world.resetBatch()
                    }
                }

                val count = NT4Server.copyDoubleArray(ShotCalibProtocol.COMMAND_FRAME_TOPIC, commandBuffer)
                val out = world.step(
                    rawCommandFrame = if (count == ShotCalibProtocol.COMMAND_VALUE_COUNT) commandBuffer else null,
                    dtMs = 20L,
                )

                NT4Server.publishTopic(ShotCalibProtocol.STATUS_FRAME_TOPIC, out.statusFrame)
                NT4Server.publishTopic(ShotCalibProtocol.BALL_SENSOR_TOPIC, out.ballSensorFrame)
                NT4Server.publishTopic(ShotCalibProtocol.HOPPER_HEALTH_TOPIC, out.hopperHealthFrame)
                if (out.shotEventEmitted) {
                    NT4Server.publishTopic(ShotCalibProtocol.SHOT_EVENT_TOPIC, out.shotEventFrame)
                }
                NT4Server.publishTopic(ShotCalibProtocol.SIM_OBSERVATION_TOPIC, world.encodeObservationJson())
                NT4Server.flushServer()

                if (wallTickMs > 0L) {
                    Thread.sleep(wallTickMs)
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            runCatching { server.stop() }
        }
    }
}
