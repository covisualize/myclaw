package ai.myclaw.android

import ai.myclaw.android.agent.PhoneToolRegistry
import ai.myclaw.android.data.MyClawDatabase
import ai.myclaw.android.model.TerminalStatus
import ai.myclaw.android.model.normalizeTerminalOutcome
import ai.myclaw.android.skills.PhoneSkillManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class MyClawCoreUnitTest {

    @Test
    fun terminalOutcomePrecedenceFollowsCancelledOverTimedOutOverError() {
        val started = System.currentTimeMillis() - 50
        val out1 = normalizeTerminalOutcome(
            cancelled = true,
            timedOut = true,
            error = RuntimeException("boom"),
            iterationsUsed = 2,
            toolCallsExecuted = 1,
            startedAtMs = started
        )
        assertEquals(TerminalStatus.CANCELLED, out1.status)

        val out2 = normalizeTerminalOutcome(
            cancelled = false,
            timedOut = true,
            error = RuntimeException("boom"),
            iterationsUsed = 4,
            toolCallsExecuted = 3,
            startedAtMs = started
        )
        assertEquals(TerminalStatus.TIMED_OUT, out2.status)
    }

    @Test
    fun ftsQuerySanitizerStripsPunctuationAndBuildsPrefixTokens() {
        val q = MyClawDatabase.sanitizeFtsQuery("SQLite + WAL (mode)?")
        assertEquals("SQLite* OR WAL* OR mode*", q)
    }

    @Test
    fun skillMarkdownFrontmatterRoundTripsCleanly() {
        val serialized = PhoneSkillManager.serializeSkillMd(
            "phone-briefing",
            "Morning summary workflow",
            "# Steps\n1. Check battery"
        )
        val (name, desc, body) = PhoneSkillManager.parseSkillMd(serialized, "fallback")
        assertEquals("phone-briefing", name)
        assertEquals("Morning summary workflow", desc)
        assertTrue(body.contains("Check battery"))
    }

    @Test
    fun workspacePathAndSsrfGuardsBlockUnsafeTargets() {
        val root = Files.createTempDirectory("myclaw-ws").toFile()
        try {
            val safe = PhoneToolRegistry.resolveSafeWorkspaceFile(root, "notes/todo.md")
            assertTrue(safe.path.startsWith(root.canonicalPath))

            assertThrows(IllegalArgumentException::class.java) {
                PhoneToolRegistry.resolveSafeWorkspaceFile(root, "../../etc/passwd")
            }

            PhoneToolRegistry.assertSafePublicUrl("https://docs.openclaw.ai/start/getting-started")

            assertThrows(IllegalArgumentException::class.java) {
                PhoneToolRegistry.assertSafePublicUrl("http://127.0.0.1:18789/api/snapshot")
            }
            assertThrows(IllegalArgumentException::class.java) {
                PhoneToolRegistry.assertSafePublicUrl("http://192.168.1.5/admin")
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
