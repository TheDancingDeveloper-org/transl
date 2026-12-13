package net.indexarr.transl

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider

class MainActivity : ComponentActivity() {
    private lateinit var translatorViewModel: TranslatorViewModel

    private val requestMicrophone = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> translatorViewModel.onMicrophonePermissionResult(granted) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        translatorViewModel = ViewModelProvider(
            this,
            TranslatorViewModelFactory(applicationContext),
        )[TranslatorViewModel::class.java]

        val microphoneGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        translatorViewModel.onMicrophonePermissionResult(microphoneGranted)
        if (!microphoneGranted) {
            requestMicrophone.launch(Manifest.permission.RECORD_AUDIO)
        }
        setContent {
            MaterialTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    TranslatorApp(viewModel = translatorViewModel)
                }
            }
        }
    }

    override fun onStop() {
        if (::translatorViewModel.isInitialized && !isChangingConfigurations) {
            translatorViewModel.onBackground()
        }
        super.onStop()
    }
}

private class TranslatorViewModelFactory(
    private val appContext: Context,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        val settingsStore = EncryptedOnlineTranslationSettingsStore(appContext)
        return TranslatorViewModel(
            localEngine = MlKitLocalTranslationEngine(),
            cloudService = OpenAiCompatibleTranslationService(settingsStore),
            speechSynthesizer = AndroidSpeechSynthesizer(appContext),
            speechRecognizer = AndroidSpeechRecognizer(appContext),
            onlineSettingsStore = settingsStore,
            roomAudioCapture = AndroidRoomAudioCapture(),
            liveSpeechPipeline = SherpaLiveRoomEngine(appContext),
            micSensitivityStore = SharedPrefsMicSensitivityStore(appContext),
            recorder = ConversationRecordingRuntime.get(appContext),
        ) as T
    }
}
