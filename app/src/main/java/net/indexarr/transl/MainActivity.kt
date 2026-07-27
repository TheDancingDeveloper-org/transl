package net.indexarr.transl

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private lateinit var translatorViewModel: TranslatorViewModel
    private lateinit var speechSynthesizer: SpeechSynthesizer
    private lateinit var speechRecognizer: SpeechRecognizerPort

    private val requestMicrophone = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> translatorViewModel.onMicrophonePermissionResult(granted) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        speechSynthesizer = AndroidSpeechSynthesizer(this)
        speechRecognizer = AndroidSpeechRecognizer(this)
        val settingsStore = EncryptedOnlineTranslationSettingsStore(this)
        translatorViewModel = TranslatorViewModel(
            localEngine = MlKitLocalTranslationEngine(),
            cloudService = OpenAiCompatibleTranslationService(settingsStore),
            speechSynthesizer = speechSynthesizer,
            speechRecognizer = speechRecognizer,
            onlineSettingsStore = settingsStore,
        )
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

    override fun onDestroy() {
        if (::speechSynthesizer.isInitialized) speechSynthesizer.shutdown()
        if (::speechRecognizer.isInitialized) speechRecognizer.destroy()
        super.onDestroy()
    }
}
