package com.ares.analytics.service

import com.ares.analytics.ui.screens.isXrpHostConnectedForMode
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.nio.file.Files
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class XrpAudit20261207Test {

    @Test
    fun `dashboard XRP host mode matching allows physical Wi-Fi host and prevents cross-mode bleed`() {
        assertTrue(isXrpHostConnectedForMode(isRobotLinkConnected = true, isLocalSimulator = false, xrpServerHost = "192.168.4.1"))
        assertFalse(isXrpHostConnectedForMode(isRobotLinkConnected = true, isLocalSimulator = true, xrpServerHost = "192.168.4.1"))
        assertTrue(isXrpHostConnectedForMode(isRobotLinkConnected = true, isLocalSimulator = true, xrpServerHost = "127.0.0.1"))
        assertFalse(isXrpHostConnectedForMode(isRobotLinkConnected = true, isLocalSimulator = false, xrpServerHost = "127.0.0.1"))
        assertFalse(isXrpHostConnectedForMode(isRobotLinkConnected = false, isLocalSimulator = false, xrpServerHost = "192.168.4.1"))
    }

    @Test
    fun `concurrent requestStop after disarmLiveControl does not drop STOP frame and stop flushes STOP`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("ares-xrp-audit-20261207-")
        val database = DatabaseService(tempDir.resolve("disarm-race-xrp.duckdb").toString())
        val telemetry = Nt4ClientService(database)
        val server = ServerSocket(0)
        val service = XrpLinkService(telemetry) {
            object : Socket() {
                override fun connect(endpoint: SocketAddress, timeout: Int) {
                    super.connect(InetSocketAddress("127.0.0.1", server.localPort), timeout)
                }
            }
        }
        val received = Collections.synchronizedList(mutableListOf<String>())
        val holdPeer = CompletableDeferred<Unit>()
        val serverJob = launch(Dispatchers.IO) {
            server.accept().use { socket ->
                val writer = socket.getOutputStream().bufferedWriter()
                writer.write(
                    "{\"protocol\":\"ares-xrp/1\",\"type\":\"hello\",\"role\":\"robot\"," +
                        "\"projectId\":\"remote-project\",\"canonicalContentSha256\":\"${"a".repeat(64)}\"," +
                        "\"contentSha256\":\"${"a".repeat(64)}\",\"drivetrainType\":\"differential\"}\n",
                )
                writer.flush()
                val reader = socket.getInputStream().bufferedReader()
                while (!holdPeer.isCompleted) {
                    socket.soTimeout = 100
                    val line = runCatching { reader.readLine() }.getOrNull()
                    if (line != null) {
                        received.add(line)
                    } else if (socket.isClosed) {
                        break
                    }
                }
            }
        }
        try {
            service.start("192.168.4.1", server.localPort, "remote-project", "a".repeat(64))
            withTimeout(3_000) {
                while (!service.isConnected.value) delay(10)
            }
            assertTrue(service.authorizeLiveControl())
            service.requestTeleOp()

            // Race disarmLiveControl() with an immediate requestStop() revision bump.
            service.disarmLiveControl()
            service.requestStop()

            withTimeout(3_000) {
                while (received.isEmpty()) delay(10)
            }
            val firstCmd = JsonParser.parseString(received.first()).asJsonObject
            assertEquals("STOP", firstCmd["command"].asString)
            assertFalse(firstCmd["armed"].asBoolean)

            // Re-authorize and verify stop() flushes a STOP frame before tearing down the socket.
            assertTrue(service.authorizeLiveControl())
            service.requestTeleOp()
            val countBeforeStop = received.size
            service.stop()

            withTimeout(3_000) {
                while (received.size <= countBeforeStop) delay(10)
            }
            val shutdownCmd = JsonParser.parseString(received.last()).asJsonObject
            assertEquals("STOP", shutdownCmd["command"].asString)
            assertFalse(shutdownCmd["armed"].asBoolean)
        } finally {
            holdPeer.complete(Unit)
            service.disposeAndJoin()
            telemetry.disposeAndJoin()
            database.closeAndJoin()
            withContext(Dispatchers.IO) { server.close() }
            serverJob.join()
            tempDir.toFile().deleteRecursively()
        }
    }
}
