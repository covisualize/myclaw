package ai.myclaw.android

import ai.myclaw.android.agent.LlmProviderClient
import ai.myclaw.android.agent.OnDeviceAgentRunner
import ai.myclaw.android.agent.PhoneToolRegistry
import ai.myclaw.android.auth.SubscriptionAuthManager
import ai.myclaw.android.cron.PhoneCronWorker
import ai.myclaw.android.cron.WorkManagerCronScheduler
import ai.myclaw.android.data.MyClawDatabase
import ai.myclaw.android.data.SecureSettingsStore
import ai.myclaw.android.gateway.GatewaySyncClient
import ai.myclaw.android.model.ApprovalDecision
import ai.myclaw.android.model.PendingApproval
import ai.myclaw.android.skills.PhoneSkillManager
import android.app.Application
import androidx.work.Configuration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap

class AppContainer(app: Application) {
    val appContext = app.applicationContext
    val settings = SecureSettingsStore(app)
    val authManager = SubscriptionAuthManager(settings)
    val db = MyClawDatabase(app)
    val skills = PhoneSkillManager(app.filesDir, db)
    val llm = LlmProviderClient(settings, authManager)
    val gatewayClient = GatewaySyncClient()
    // Pass `db` directly so `WorkManagerCronScheduler` never reaches back into `MyClawApplication.container`
    // while `AppContainer` is still under construction.
    val cronScheduler = WorkManagerCronScheduler(app, db)

    private val pendingDeferred = ConcurrentHashMap<String, CompletableDeferred<ApprovalDecision>>()
    private val _localApprovals = MutableStateFlow<List<PendingApproval>>(emptyList())
    val localApprovals: StateFlow<List<PendingApproval>> = _localApprovals.asStateFlow()

    lateinit var runner: OnDeviceAgentRunner
        private set

    val tools = PhoneToolRegistry(
        context = app,
        db = db,
        skills = skills,
        settings = settings,
        requestApproval = { req ->
            val deferred = CompletableDeferred<ApprovalDecision>()
            pendingDeferred[req.id] = deferred
            _localApprovals.value = _localApprovals.value + req
            try {
                deferred.await()
            } finally {
                pendingDeferred.remove(req.id)
                _localApprovals.value = _localApprovals.value.filterNot { it.id == req.id }
            }
        },
        cronSchedulerProvider = { cronScheduler },
        subagentExecutorProvider = { runner }
    )

    init {
        runner = OnDeviceAgentRunner(db, skills, llm, tools)
        PhoneCronWorker.ensureNotificationChannel(app)
        db.ensureDefaultSession(llm.resolveActiveLabel())
    }

    fun resolveLocalApproval(id: String, decision: ApprovalDecision) {
        pendingDeferred[id]?.complete(decision)
    }
}

class MyClawApplication : Application(), Configuration.Provider {
    lateinit var container: AppContainer
        private set

    val isContainerReady: Boolean
        get() = ::container.isInitialized

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.cronScheduler.syncAllJobs()
    }
}
