package ai.myclaw.android

import ai.myclaw.android.ui.MyClawApp
import ai.myclaw.android.ui.MyClawViewModel
import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import java.util.Locale

class MainActivity : ComponentActivity() {

    private var tts: TextToSpeech? = null
    private var voiceCallback: ((String) -> Unit)? = null
    private var sharedIncomingText by mutableStateOf("")

    private val speechLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                .orEmpty()
            if (spoken.isNotBlank()) {
                voiceCallback?.invoke(spoken)
            }
        }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                runCatching { notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
            }
        }

        val app = application as MyClawApplication
        val vm = ViewModelProvider(this, MyClawViewModel.factory(app.container))[MyClawViewModel::class.java]

        runCatching {
            tts = TextToSpeech(this) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.language = Locale.getDefault()
                }
            }
        }
        vm.onSpeakReply = { reply ->
            val plain = reply.replace(Regex("[*`#_]+"), "")
            runCatching { tts?.speak(plain.take(500), TextToSpeech.QUEUE_FLUSH, null, "myclaw_reply") }
        }

        extractSharedIntent(intent)?.let { sharedIncomingText = it }
        extractOAuthCallbackUri(intent)?.let { vm.handleOAuthReturnIntent(it) }

        setContent {
            MyClawApp(
                vm = vm,
                initialDraft = sharedIncomingText,
                onConsumeInitialDraft = { sharedIncomingText = "" },
                onLaunchVoiceInput = { cb ->
                    voiceCallback = cb
                    val speechIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak to MyClaw…")
                    }
                    runCatching { speechLauncher.launch(speechIntent) }
                }
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractSharedIntent(intent)?.let { sharedIncomingText = it }
        extractOAuthCallbackUri(intent)?.let { uriStr ->
            val app = application as MyClawApplication
            val vm = ViewModelProvider(this, MyClawViewModel.factory(app.container))[MyClawViewModel::class.java]
            vm.handleOAuthReturnIntent(uriStr)
        }
    }

    override fun onDestroy() {
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        super.onDestroy()
    }

    private fun extractSharedIntent(intent: Intent?): String? {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            return intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()?.takeIf { it.isNotEmpty() }
        }
        return null
    }

    private fun extractOAuthCallbackUri(intent: Intent?): String? {
        if (intent?.action == Intent.ACTION_VIEW) {
            val data = intent.data ?: return null
            if (data.scheme.equals(BuildConfig.OAUTH_RETURN_SCHEME, ignoreCase = true) &&
                data.host.equals("oauth", ignoreCase = true)
            ) {
                return data.toString()
            }
        }
        return null
    }
}
