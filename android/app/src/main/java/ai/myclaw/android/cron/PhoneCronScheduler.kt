package ai.myclaw.android.cron

import ai.myclaw.android.MyClawApplication
import ai.myclaw.android.agent.CronWorkScheduler
import ai.myclaw.android.data.MyClawDatabase
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

class PhoneCronWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val jobId = inputData.getString("job_id") ?: return Result.failure()
        val app = applicationContext as? MyClawApplication ?: return Result.retry()
        if (!app.isContainerReady) return Result.retry()

        val container = app.container
        val job = container.db.listCronJobs().firstOrNull { it.id == jobId } ?: return Result.success()

        val cronSession = container.db.createSession(
            title = "[Cron] ${job.name}",
            model = container.llm.resolveActiveLabel(),
            explicitId = "cron_${job.id}"
        )

        val outcome = container.runner.runTurn(
            sessionId = cronSession.id,
            userMessage = job.prompt
        )
        container.db.updateCronJobResult(job.id, outcome.status.wire, outcome.finalResponse)
        postCronNotification(applicationContext, job.name, outcome.finalResponse)
        return Result.success()
    }

    companion object {
        const val CHANNEL_ID = "myclaw_automations"

        fun ensureNotificationChannel(context: Context) {
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "MyClaw Scheduled Automations",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Results from recurring MyClaw background agent routines"
                }
                nm.createNotificationChannel(channel)
            }
        }

        fun postCronNotification(context: Context, title: String, body: String) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }
            ensureNotificationChannel(context)
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle("MyClaw · $title")
                .setContentText(body.replace(Regex("\\s+"), " ").take(140))
                .setStyle(NotificationCompat.BigTextStyle().bigText(body.take(800)))
                .setAutoCancel(true)
                .build()
            nm.notify(title.hashCode(), notif)
        }
    }
}

class WorkManagerCronScheduler(
    context: Context,
    private val db: MyClawDatabase
) : CronWorkScheduler {
    private val appContext = context.applicationContext

    override fun syncAllJobs() {
        val wm = runCatching { WorkManager.getInstance(appContext) }.getOrNull() ?: return
        val jobs = db.listCronJobs()

        for (job in jobs) {
            val uniqueName = "myclaw_cron_${job.id}"
            if (!job.enabled) {
                wm.cancelUniqueWork(uniqueName)
                continue
            }
            val req = PeriodicWorkRequestBuilder<PhoneCronWorker>(
                job.intervalMinutes.coerceAtLeast(15L),
                TimeUnit.MINUTES
            )
                .setInputData(workDataOf("job_id" to job.id))
                .build()
            wm.enqueueUniquePeriodicWork(uniqueName, ExistingPeriodicWorkPolicy.UPDATE, req)
        }
    }

    fun runNow(jobId: String) {
        val wm = runCatching { WorkManager.getInstance(appContext) }.getOrNull() ?: return
        val req = OneTimeWorkRequestBuilder<PhoneCronWorker>()
            .setInputData(workDataOf("job_id" to jobId))
            .build()
        wm.enqueue(req)
    }
}
