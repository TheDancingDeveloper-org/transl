package net.indexarr.transl

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TextButton
import androidx.compose.material3.Checkbox
import androidx.compose.runtime.Composable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TranslatorApp(viewModel: TranslatorViewModel) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val microphoneInteraction = remember { MutableInteractionSource() }
    val microphonePressed by microphoneInteraction.collectIsPressedAsState()
    var wasMicrophonePressed by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(microphonePressed) {
        if (microphonePressed && !wasMicrophonePressed) {
            viewModel.beginListening()
        } else if (!microphonePressed && wasMicrophonePressed) {
            viewModel.stopListening()
        }
        wasMicrophonePressed = microphonePressed
    }
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Transl") },
            actions = { TextButton(onClick = viewModel::openSettings) { Text("Settings") } },
        )
        Column(
            modifier = Modifier.padding(PaddingValues(horizontal = 20.dp, vertical = 12.dp)),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("${viewModel.direction.source.label} → ${viewModel.direction.target.label}",
                    modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Button(onClick = viewModel::reverseDirection) { Text("Swap") }
            }
            FilterChip(
                selected = viewModel.mode == ProcessingMode.CLOUD_PREFERRED,
                onClick = viewModel::toggleMode,
                label = {
                    Text(
                        if (viewModel.mode == ProcessingMode.CLOUD_PREFERRED) {
                            "Online first (offline backup)"
                        } else {
                            "Offline only"
                        },
                    )
                },
            )
            if (viewModel.mode == ProcessingMode.CLOUD_PREFERRED && !viewModel.onlineSettings.isComplete) {
                Text(
                    "Add an API key in Settings. Until then, translations use the offline backup.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            OutlinedTextField(
                value = viewModel.draft,
                onValueChange = viewModel::updateDraft,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Say or type something") },
                minLines = 4,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = {},
                    interactionSource = microphoneInteraction,
                ) { Text("Hold to speak") }
                Button(onClick = { scope.launch { viewModel.translateDraft() } }) { Text("Translate") }
            }
            when (val state = viewModel.state) {
                ConversationState.Listening -> Text("Listening… release when you finish speaking.")
                ConversationState.Transcribing -> Text("Finishing transcription…")
                is ConversationState.Failure -> Text(state.message, color = MaterialTheme.colorScheme.error)
                ConversationState.Ready -> Unit
            }
            viewModel.result?.let { result ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(result.translatedText, style = MaterialTheme.typography.headlineSmall)
                        Text(
                            when (result.origin) {
                                TranslationOrigin.ONLINE -> "Online result"
                                TranslationOrigin.OFFLINE -> "Offline result"
                                TranslationOrigin.OFFLINE_BACKUP -> "Offline backup — ${result.offlineFallbackReason}"
                            },
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = viewModel::speakResult) { Text("Speak translation") }
                            Button(onClick = viewModel::stopSpeaking) { Text("Stop") }
                            TextButton(onClick = { clipboard.setText(AnnotatedString(result.translatedText)) }) {
                                Text("Copy")
                            }
                        }
                    }
                }
            }
            if (viewModel.history.isNotEmpty()) {
                Text("Recent translations", style = MaterialTheme.typography.titleSmall)
                Column(
                    modifier = Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    viewModel.history.forEach { entry ->
                        Text(
                            "${entry.sourceText} → ${entry.translatedText}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
    if (viewModel.showSettings) {
        OnlineSettingsDialog(
            settings = viewModel.onlineSettings,
            onDismiss = viewModel::closeSettings,
            onSave = viewModel::saveOnlineSettings,
            onDeleteLocalData = viewModel::deleteLocalData,
        )
    }
}

@Composable
private fun OnlineSettingsDialog(
    settings: OnlineTranslationSettings,
    onDismiss: () -> Unit,
    onSave: (apiKey: String, model: String, speechRate: Float, allowDeviceSpeechService: Boolean) -> Unit,
    onDeleteLocalData: () -> Unit,
) {
    var apiKey by remember(settings.apiKey) { mutableStateOf(settings.apiKey) }
    var model by remember(settings.model) { mutableStateOf(settings.model) }
    var speechRate by remember(settings.speechRate) { mutableStateOf(settings.speechRate) }
    var allowDeviceSpeechService by remember(settings.allowDeviceSpeechService) {
        mutableStateOf(settings.allowDeviceSpeechService)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Online translation") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("The API key is encrypted with Android Keystore on this device. It is never packaged with the app.")
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("API key") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("Model") },
                    placeholder = { Text("Your gateway model ID") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Row {
                    Checkbox(
                        checked = allowDeviceSpeechService,
                        onCheckedChange = { allowDeviceSpeechService = it },
                    )
                    Column {
                        Text("Use phone speech service instead of on-device recognition")
                        Text(
                            "Use this if on-device recognition fails. It may send microphone audio to your phone's speech provider.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                OutlinedTextField(
                    value = speechRate.toString(),
                    onValueChange = { speechRate = it.toFloatOrNull()?.coerceIn(0.5f, 2.0f) ?: speechRate },
                    label = { Text("Speech rate (0.5–2.0)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                TextButton(onClick = onDeleteLocalData) {
                    Text("Delete all local app data")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(apiKey, model, speechRate, allowDeviceSpeechService)
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
