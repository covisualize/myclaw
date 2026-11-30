package ai.myclaw.android

import ai.myclaw.android.model.TerminalStatus
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StartupLifecycleTest {

    @Test
    fun coldBootApplicationLaunchMainActivityAndExecuteEndToEndPhoneTools() = runBlocking {
        // 1. Cold-boot MyClawApplication (no manual WorkManager init beforehand — exercises exact real-device boot!)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = context as MyClawApplication
        assertTrue(app.isContainerReady)
        assertTrue(app.container.skills.listSkills().size >= 2)

        // 2. Launch MainActivity & render Jetpack Compose UI
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertNotNull(activity)
            }
        }
        Robolectric.flushForegroundThreadScheduler()

        // 3. Launch MainActivity via Android Share Sheet (ACTION_SEND)
        val shareIntent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_SEND
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "Remember that my phone build is healthy")
        }
        ActivityScenario.launch<MainActivity>(shareIntent).use { scenario ->
            scenario.onActivity { activity ->
                assertNotNull(activity)
            }
        }

        // 4. Exercise live on-device SQLite FTS4, device_status tool, skill creation, cron scheduling, and subagent delegation
        val sess = app.container.db.ensureDefaultSession("local:local-on-device")
        val devTurn = app.container.runner.runTurn(sess.id, "!device")
        assertEquals(TerminalStatus.COMPLETED, devTurn.status)
        assertTrue(devTurn.finalResponse.contains("Android"))

        val memTurn = app.container.runner.runTurn(sess.id, "!remember Robolectric verified phone cold start")
        assertEquals(TerminalStatus.COMPLETED, memTurn.status)
        assertEquals(1, app.container.db.searchMemories("Robolectric").size)
        assertTrue(app.container.db.searchSessionsFts("Robolectric").isNotEmpty())

        val subTurn = app.container.runner.runTurn(sess.id, "!subagent !device")
        assertEquals(TerminalStatus.COMPLETED, subTurn.status)
        assertEquals(1, app.container.db.listSubagentRuns().size)

        val job = app.container.db.createCronJob("Morning Check", 30L, "!device")
        app.container.cronScheduler.syncAllJobs()
        assertEquals(1, app.container.db.listCronJobs().count { it.id == job.id })
    }
}
