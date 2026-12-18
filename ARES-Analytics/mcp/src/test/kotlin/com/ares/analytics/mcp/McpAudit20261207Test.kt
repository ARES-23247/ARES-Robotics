package com.ares.analytics.mcp

import com.ares.analytics.mcp.audit.KotlinInvariantAuditor
import com.ares.analytics.mcp.engine.JGitSnapshotSafety
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class McpAudit20261207Test {

    @Test
    fun `safeResolveChild rejects path traversal, invalid snapshot refs, and symlink escapes`() {
        val tempRoot = Files.createTempDirectory("ares-mcp-safety-audit-").toFile()
        val projectRoot = File(tempRoot, "project").apply { mkdirs() }
        val outsideDir = File(tempRoot, "outside").apply { mkdirs() }
        val outsideFile = File(outsideDir, "secret.json").apply { writeText("""{"secret":true}""") }
        val vendordepsDir = File(projectRoot, "vendordeps").apply { mkdirs() }
        try {
            assertFailsWith<IllegalArgumentException> {
                JGitSnapshotSafety.safeResolveChild(projectRoot, "../outside/secret.json")
            }
            assertFailsWith<IllegalArgumentException> {
                JGitSnapshotSafety.safeResolveChild(projectRoot, "vendordeps/../.ares/project.json", requiredSubdir = "vendordeps")
            }
            assertFailsWith<IllegalArgumentException> {
                JGitSnapshotSafety.restoreSnapshot(projectRoot, "refs/ares-mcp/snapshots/../../HEAD")
            }

            // Verify symlink containment when OS permits symlink creation.
            val symlinkEscape = File(vendordepsDir, "escape-link")
            val createdLink = runCatching {
                Files.createSymbolicLink(symlinkEscape.toPath(), outsideDir.toPath())
                true
            }.getOrDefault(false)
            if (createdLink) {
                assertFailsWith<IllegalArgumentException> {
                    JGitSnapshotSafety.safeResolveChild(projectRoot, "vendordeps/escape-link/secret.json", requiredSubdir = "vendordeps")
                }
                assertFailsWith<IllegalArgumentException> {
                    JGitSnapshotSafety.safeResolveChild(projectRoot, "vendordeps/escape-link/new-file.json", requiredSubdir = "vendordeps")
                }
            }
            val danglingLink = File(projectRoot, "dangling.xml")
            val createdDangling = runCatching {
                Files.createSymbolicLink(danglingLink.toPath(), File(outsideDir, "does-not-exist.xml").toPath())
                true
            }.getOrDefault(false)
            if (createdDangling) {
                assertFailsWith<IllegalArgumentException> {
                    JGitSnapshotSafety.safeResolveChild(projectRoot, "dangling.xml")
                }
            }
            assertTrue(outsideFile.isFile)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `ARES-SAF-004 requires neutral reset inside disable or stop method body`() {
        val tempRoot = Files.createTempDirectory("ares-mcp-saf004-").toFile()
        try {
            val srcDir = File(tempRoot, "src/main/kotlin/robot").apply { mkdirs() }
            File(srcDir, "BadShooterIO.kt").writeText(
                """
                package robot

                class BadShooterIO {
                    private val defaultTarget = 0.0
                    fun setSpeed(v: Double) {
                        motor.setPower(v)
                    }
                    fun disable() {
                        // Missing zero command despite 0.0 elsewhere in file!
                    }
                }
                """.trimIndent(),
            )
            File(srcDir, "GoodShooterIO.kt").writeText(
                """
                package robot

                class GoodShooterIO {
                    fun setSpeed(v: Double) {
                        motor.setPower(v)
                    }
                    fun disable() {
                        motor.setPower(0.0)
                    }
                }
                """.trimIndent(),
            )

            val report = KotlinInvariantAuditor.auditProject(tempRoot)
            val saf004 = report.findings.filter { it.ruleId == "ARES-SAF-004" }
            assertEquals(1, saf004.size, "Expected exactly BadShooterIO to trigger ARES-SAF-004, got: $saf004")
            assertTrue(saf004.single().file.endsWith("BadShooterIO.kt"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `pruneOldMcpLogs retains only newest maxRetained files`() {
        val logDir = Files.createTempDirectory("ares-mcp-logs-").toFile()
        try {
            val baseTime = 1_700_000_000_000L
            for (i in 1..15) {
                val f = File(logDir, "mcp-$i.log")
                f.writeText("log $i")
                f.setLastModified(baseTime + i * 1_000L)
            }
            AresMcpMain.pruneOldMcpLogs(logDir, currentLogName = "mcp-999.log", maxRetained = 10)
            val remaining = logDir.listFiles()?.map { it.name }?.sorted().orEmpty()
            assertEquals(9, remaining.size, "Expected 9 old logs retained alongside current log")
            assertTrue("mcp-15.log" in remaining)
            assertTrue("mcp-7.log" in remaining)
            assertTrue("mcp-6.log" !in remaining)
        } finally {
            logDir.deleteRecursively()
        }
    }
}
