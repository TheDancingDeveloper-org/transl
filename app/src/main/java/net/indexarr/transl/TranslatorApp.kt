package net.indexarr.transl

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TranslatorApp(viewModel: TranslatorViewModel) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val view = LocalView.current
    val listState = rememberLazyListState()
    val microphoneInteraction = remember { MutableInteractionSource() }
    val microphonePressed by microphoneInteraction.collectIsPressedAsState()
    var wasMicrophonePressed by remember { mutableStateOf(false) }
    var renamingSpeaker by remember { mutableStateOf<SpeakerProfile?>(null) }

    DisposableEffect(view, viewModel.liveMode) {
        view.keepScreenOn = viewModel.liveMode
        onDispose { view.keepScreenOn = false }
    }

    LaunchedEffect(microphonePressed, viewModel.liveMode) {
        if (!viewModel.liveMode) {
            if (microphonePressed && !wasMicrophonePressed) {
                viewModel.beginListening()
            } else if (!microphonePressed && wasMicrophonePressed) {
                viewModel.stopListening()
            }
        }
        wasMicrophonePressed = microphonePressed
    }
    LaunchedEffect(viewModel.history.size) {
        if (viewModel.history.isNotEmpty()) listState.animateScrollToItem(viewModel.history.lastIndex)
    }

    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Transl") },
            actions = { TextButton(onClick = viewModel::openSettings) { Text("Settings") } },
        )

        ConversationControls(
            viewModel = viewModel,
            onStartLive = {
                viewModel.startLiveMode(
                    onTranscript = { scope.launch { viewModel.translateLiveTranscript() } },
                    onAudioClip = { clip -> scope.launch { viewModel.translateLiveAudioClip(clip) } },
                    onSpeechSegment = { entryId, segment ->
                        scope.launch { viewModel.translateLiveSpeechSegment(entryId, segment) }
                    },
                )
            },
            onDownloadLocalModel = {
                scope.launch { viewModel.downloadLocalSpeechModel() }
            },
            onSpeakerClick = { speaker -> renamingSpeaker = speaker },
        )

        if (viewModel.history.isEmpty()) {
            EmptyConversation(
                liveMode = viewModel.liveMode,
                localSherpaMode = viewModel.isLocalSherpaLiveAvailable,
                roomAudioMode = viewModel.isNativeAudioLiveAvailable,
                modifier = Modifier.weight(1f),
            )
        } else {
            val speakerIndexById = remember(viewModel.speakers) {
                viewModel.speakers.mapIndexed { idx, sp -> sp.id to idx }.toMap()
            }
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item { Spacer(Modifier.height(2.dp)) }
                items(viewModel.history) { entry ->
                    val linkedSpeaker = entry.speakerId?.let { id ->
                        viewModel.speakers.firstOrNull { it.id == id }
                    }
                    ConversationTurn(
                        entry = entry,
                        speakerIndex = entry.speakerId?.let { speakerIndexById[it] } ?: 0,
                        onSpeak = { viewModel.speakTranslation(entry) },
                        onCopy = { clipboard.setText(AnnotatedString(entry.translatedText)) },
                        onRenameSpeaker = linkedSpeaker?.let { sp -> { renamingSpeaker = sp } },
                    )
                }
                item { Spacer(Modifier.height(4.dp)) }
            }
        }

        Composer(
            viewModel = viewModel,
            microphoneInteraction = microphoneInteraction,
            onTranslate = { scope.launch { viewModel.translateDraft() } },
        )
    }

    renamingSpeaker?.let { speaker ->
        RenameSpeakerDialog(
            speaker = speaker,
            onDismiss = { renamingSpeaker = null },
            onSave = { newName ->
                viewModel.renameSpeaker(speaker.id, newName)
                renamingSpeaker = null
            },
        )
    }

    if (viewModel.showSettings) {
        OnlineSettingsDialog(
            settings = viewModel.onlineSettings,
            onDismiss = viewModel::closeSettings,
            onSave = viewModel::saveOnlineSettings,
            onTestConnection = { baseUrl, apiKey, model ->
                viewModel.testOnlineConnection(baseUrl, apiKey, model)
            },
            onDeleteLocalData = viewModel::deleteLocalData,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConversationControls(
    viewModel: TranslatorViewModel,
    onStartLive: () -> Unit,
    onDownloadLocalModel: () -> Unit,
    onSpeakerClick: (SpeakerProfile) -> Unit,
) {
    val activeProvider = TranslationProviderPreset.matching(viewModel.onlineSettings.baseUrl)
    val inLocalSherpaLive = viewModel.liveMode && viewModel.activeLiveCaptureMode == LiveCaptureMode.LOCAL_SHERPA_ASR
    val inRoomAudioLive = viewModel.liveMode && viewModel.activeLiveCaptureMode == LiveCaptureMode.ROOM_AUDIO
    val inContinuousRoom = inLocalSherpaLive || inRoomAudioLive
    val localSherpaReady = viewModel.isLocalSherpaLiveAvailable
    val roomAudioReady = viewModel.isNativeAudioLiveAvailable

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        when {
                            inLocalSherpaLive || localSherpaReady -> "Fast local room mode"
                            inRoomAudioLive || roomAudioReady -> "Multi-speaker room"
                            else -> viewModel.currentSpeakerName()
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        when {
                            inLocalSherpaLive || localSherpaReady ->
                                "Silero VAD + Parakeet DE ↔ EN · neural speakers"
                            inRoomAudioLive || roomAudioReady ->
                                "Auto DE ↔ EN · silent room mic"
                            else ->
                                "${viewModel.direction.source.label} → ${viewModel.direction.target.label}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (!inContinuousRoom) {
                    OutlinedButton(
                        onClick = viewModel::reverseDirection,
                        enabled = viewModel.state != ConversationState.Translating &&
                            viewModel.state != ConversationState.Speaking,
                    ) {
                        Text(
                            if (localSherpaReady || roomAudioReady) {
                                "${viewModel.direction.source.code.uppercase()} → ${viewModel.direction.target.code.uppercase()}"
                            } else {
                                "Swap speaker"
                            },
                        )
                    }
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = viewModel.mode == ProcessingMode.CLOUD_PREFERRED,
                    onClick = viewModel::toggleMode,
                    label = {
                        Text(
                            if (viewModel.mode == ProcessingMode.CLOUD_PREFERRED) {
                                "Online · ${activeProvider.label}"
                            } else {
                                "Offline only"
                            },
                        )
                    },
                )
                FilterChip(
                    selected = viewModel.onlineSettings.autoSpeak,
                    onClick = viewModel::toggleAutoSpeak,
                    label = { Text("Auto voice") },
                )
            }
            when (val modelStatus = viewModel.sherpaModelStatus) {
                SherpaModelStatus.Ready -> Unit
                is SherpaModelStatus.Downloading -> {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            modelStatus.stage,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        LinearProgressIndicator(
                            progress = { modelStatus.percent.coerceIn(0, 100) / 100f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                SherpaModelStatus.NotDownloaded,
                is SherpaModelStatus.Error,
                -> {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        OutlinedButton(
                            onClick = onDownloadLocalModel,
                            enabled = !viewModel.liveMode,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Download fast on-device speech model (~464 MB)")
                        }
                        if (modelStatus is SherpaModelStatus.Error) {
                            Text(
                                modelStatus.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        } else {
                            Text(
                                "Adds ~400 ms on-device DE ↔ EN transcription + neural speakers for OpenRouter, DeepSeek, Custom & Offline.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            if (viewModel.speakers.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "Speakers (tap to rename)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        viewModel.speakers.forEach { speaker ->
                            AssistChip(
                                onClick = { onSpeakerClick(speaker) },
                                label = {
                                    val langBadge = speaker.primaryLanguage?.code?.uppercase()?.let { " · $it" }.orEmpty()
                                    Text("${speaker.displayName}$langBadge")
                                },
                            )
                        }
                    }
                }
            }
            Button(
                onClick = if (viewModel.liveMode) viewModel::stopLiveMode else onStartLive,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (viewModel.liveMode) "Stop live conversation" else "Start live conversation")
            }
            if (viewModel.mode == ProcessingMode.CLOUD_PREFERRED && !viewModel.onlineSettings.isComplete) {
                Text(
                    "Add a ${activeProvider.label} API key in Settings, or switch to Offline only.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun EmptyConversation(
    liveMode: Boolean,
    localSherpaMode: Boolean,
    roomAudioMode: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxWidth().padding(28.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                if (liveMode) "The conversation is live" else "Ready for a conversation",
                style = MaterialTheme.typography.titleLarge,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                when {
                    liveMode && localSherpaMode ->
                        "Listening locally with Silero VAD, neural speaker tracking, and Parakeet DE ↔ EN. Transcripts appear instantly while translations stream in."
                    liveMode && roomAudioMode ->
                        "Listening silently to the room. German and English speakers will be detected and translated automatically."
                    liveMode ->
                        "Speak naturally. Each translated turn will appear here."
                    localSherpaMode ->
                        "Start live conversation for fast on-device DE ↔ EN transcription and automatic multi-speaker translation."
                    roomAudioMode ->
                        "Start live conversation for automatic DE ↔ EN multi-speaker translation, or hold the microphone for a single turn."
                    else ->
                        "Start live mode for hands-free turns, or hold the microphone for one translation."
                },
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun ConversationTurn(
    entry: TranslationResult,
    speakerIndex: Int,
    onSpeak: () -> Unit,
    onCopy: () -> Unit,
    onRenameSpeaker: (() -> Unit)? = null,
) {
    val alignRight = entry.direction.source == Language.ENGLISH
    val containerColor = when {
        alignRight -> MaterialTheme.colorScheme.secondaryContainer
        entry.speakerId != null && speakerIndex % 2 == 1 -> MaterialTheme.colorScheme.tertiaryContainer
        else -> MaterialTheme.colorScheme.primaryContainer
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (alignRight) Arrangement.End else Arrangement.Start,
    ) {
        Card(
            modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(0.9f),
            colors = CardDefaults.cardColors(containerColor = containerColor),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                val headerModifier = if (onRenameSpeaker != null) {
                    Modifier.clickable(onClick = onRenameSpeaker)
                } else {
                    Modifier
                }
                Text(
                    "${entry.speakerName} · ${entry.direction.source.label} → ${entry.direction.target.label}",
                    modifier = headerModifier,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(entry.sourceText, style = MaterialTheme.typography.bodyMedium)
                HorizontalDivider()
                if (entry.isPendingTranslation) {
                    Text(
                        "Translating…",
                        style = MaterialTheme.typography.titleMedium,
                        fontStyle = FontStyle.Italic,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(entry.translatedText, style = MaterialTheme.typography.titleMedium)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (entry.isPendingTranslation) {
                            "On-device transcript · translating…"
                        } else {
                            entry.origin.label(entry.offlineFallbackReason)
                        },
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.labelSmall,
                    )
                    TextButton(
                        onClick = onSpeak,
                        enabled = !entry.isPendingTranslation && entry.translatedText.isNotBlank(),
                    ) { Text("Speak") }
                    TextButton(
                        onClick = onCopy,
                        enabled = !entry.isPendingTranslation && entry.translatedText.isNotBlank(),
                    ) { Text("Copy") }
                }
            }
        }
    }
}

@Composable
private fun Composer(
    viewModel: TranslatorViewModel,
    microphoneInteraction: MutableInteractionSource,
    onTranslate: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (viewModel.liveMode) {
            Card(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val inRoomPipeline = viewModel.activeLiveCaptureMode == LiveCaptureMode.LOCAL_SHERPA_ASR ||
                        viewModel.activeLiveCaptureMode == LiveCaptureMode.ROOM_AUDIO
                    if (inRoomPipeline) {
                        val isLocalSherpa = viewModel.activeLiveCaptureMode == LiveCaptureMode.LOCAL_SHERPA_ASR
                        val metricsSuffix = buildString {
                            if (viewModel.pendingAudioClips > 0) {
                                append(" · ${viewModel.pendingAudioClips} translating")
                            }
                            if (viewModel.roomClipsSent > 0) {
                                append(" · ${viewModel.roomClipsSent} clip")
                                if (viewModel.roomClipsSent != 1) append("s")
                            }
                            if (isLocalSherpa) {
                                viewModel.lastAsrLatencyMs?.let { ms ->
                                    append(" · ASR ${ms}ms")
                                }
                                viewModel.lastClipLatencyMs?.let { ms ->
                                    append(" · API ${ms}ms")
                                }
                            } else {
                                viewModel.lastClipLatencyMs?.let { ms ->
                                    append(" · ${ms}ms")
                                }
                            }
                        }
                        val statusLabel = when {
                            viewModel.state == ConversationState.Speaking -> "Speaking translation…$metricsSuffix"
                            viewModel.roomSpeechDetected -> "Hearing speech…$metricsSuffix"
                            viewModel.state == ConversationState.Translating ->
                                if (isLocalSherpa) "Translating…$metricsSuffix" else "Translating room clip…$metricsSuffix"
                            isLocalSherpa -> "Listening locally (DE ↔ EN)…$metricsSuffix"
                            else -> "Listening silently to room (DE ↔ EN)…$metricsSuffix"
                        }
                        Text(statusLabel, style = MaterialTheme.typography.labelLarge)
                        LinearProgressIndicator(
                            progress = { viewModel.roomAudioLevel.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        viewModel.lastLiveNotice?.let { notice ->
                            Text(
                                notice,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    } else {
                        Text(viewModel.state.statusText(true), style = MaterialTheme.typography.labelLarge)
                        if (viewModel.draft.isNotBlank()) {
                            Text(viewModel.draft, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            }
        } else {
            OutlinedTextField(
                value = viewModel.draft,
                onValueChange = viewModel::updateDraft,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Say or type the next turn") },
                minLines = 2,
                maxLines = 4,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = {},
                    interactionSource = microphoneInteraction,
                    enabled = viewModel.state != ConversationState.Translating &&
                        viewModel.state != ConversationState.Speaking,
                    modifier = Modifier.weight(1f),
                ) { Text(if (viewModel.state == ConversationState.Listening) "Listening…" else "Hold to speak") }
                Button(
                    onClick = onTranslate,
                    enabled = viewModel.draft.isNotBlank() &&
                        viewModel.state != ConversationState.Translating &&
                        viewModel.state != ConversationState.Speaking,
                    modifier = Modifier.weight(1f),
                ) { Text("Translate") }
            }
            val status = viewModel.state.statusText(false)
            if (status.isNotEmpty()) {
                Text(
                    status,
                    color = if (viewModel.state is ConversationState.Failure) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        if (viewModel.history.isNotEmpty()) {
            TextButton(onClick = viewModel::clearConversation, modifier = Modifier.align(Alignment.End)) {
                Text("Clear conversation")
            }
        }
    }
}

@Composable
private fun RenameSpeakerDialog(
    speaker: SpeakerProfile,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var name by remember(speaker.id, speaker.displayName) { mutableStateOf(speaker.displayName) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename speaker") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (speaker.voiceSummary.isNotBlank()) {
                    Text(
                        "Voice cue: ${speaker.voiceSummary}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Speaker name") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(name) },
                enabled = name.isNotBlank(),
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OnlineSettingsDialog(
    settings: OnlineTranslationSettings,
    onDismiss: () -> Unit,
    onSave: (
        apiKey: String,
        model: String,
        speechRate: Float,
        allowDeviceSpeechService: Boolean,
        autoSpeak: Boolean,
        germanSpeakerName: String,
        englishSpeakerName: String,
        baseUrl: String,
    ) -> Unit,
    onTestConnection: suspend (baseUrl: String, apiKey: String, model: String) -> CloudTranslationResult,
    onDeleteLocalData: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var baseUrl by remember(settings.baseUrl) { mutableStateOf(settings.baseUrl) }
    var apiKey by remember(settings.apiKey) { mutableStateOf(settings.apiKey) }
    var model by remember(settings.model) { mutableStateOf(settings.model) }
    var speechRateText by remember(settings.speechRate) { mutableStateOf(settings.speechRate.toString()) }
    var allowDeviceSpeechService by remember(settings.allowDeviceSpeechService) {
        mutableStateOf(settings.allowDeviceSpeechService)
    }
    var autoSpeak by remember(settings.autoSpeak) { mutableStateOf(settings.autoSpeak) }
    var germanSpeakerName by remember(settings.germanSpeakerName) { mutableStateOf(settings.germanSpeakerName) }
    var englishSpeakerName by remember(settings.englishSpeakerName) { mutableStateOf(settings.englishSpeakerName) }
    var testingConnection by remember { mutableStateOf(false) }
    var testStatus by remember { mutableStateOf<String?>(null) }
    var testFailed by remember { mutableStateOf(false) }

    val selectedPreset = TranslationProviderPreset.matching(baseUrl)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Conversation settings") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "Speaker labels (single-turn / text mode)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "In local Parakeet or OpenRouter room mode, speakers are tracked as Speaker 1, Speaker 2, … and can be renamed by tapping their chip.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = germanSpeakerName,
                    onValueChange = { germanSpeakerName = it },
                    label = { Text("German speaker name") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = englishSpeakerName,
                    onValueChange = { englishSpeakerName = it },
                    label = { Text("English speaker name") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                SettingCheckbox(
                    checked = autoSpeak,
                    onCheckedChange = { autoSpeak = it },
                    title = "Speak translations automatically",
                    description = "Live mode pauses listening until the phone finishes speaking.",
                )
                HorizontalDivider()
                Text(
                    "Online translation",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    TranslationProviderPreset.entries.forEach { preset ->
                        FilterChip(
                            selected = selectedPreset == preset,
                            onClick = {
                                testStatus = null
                                if (preset != TranslationProviderPreset.CUSTOM) {
                                    val previousPreset = TranslationProviderPreset.matching(baseUrl)
                                    baseUrl = preset.baseUrl
                                    if (model.isBlank() || model.trim() == previousPreset.defaultModel) {
                                        model = preset.defaultModel
                                    }
                                }
                            },
                            label = { Text(preset.label) },
                        )
                    }
                }
                Text(
                    selectedPreset.helperText,
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = {
                        baseUrl = it
                        testStatus = null
                    },
                    label = { Text("API base URL") },
                    placeholder = { Text("https://openrouter.ai/api/v1") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = {
                        apiKey = it
                        testStatus = null
                    },
                    label = { Text("API key") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
                Text(
                    "Encrypted with Android Keystore on this device and never packaged with the app.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = {
                        model = it
                        testStatus = null
                    },
                    label = { Text("Model") },
                    placeholder = { Text(selectedPreset.defaultModel.ifBlank { "Model ID" }) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                if (supportsNativeAudioInput(baseUrl, model)) {
                    Text(
                        "Native room audio enabled: live conversation sends short spoken WAV clips to this endpoint for automatic DE ↔ EN translation and speaker attribution.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                OutlinedButton(
                    onClick = {
                        testingConnection = true
                        testStatus = "Testing connection…"
                        testFailed = false
                        scope.launch {
                            val startedAt = System.currentTimeMillis()
                            when (val outcome = onTestConnection(baseUrl, apiKey, model)) {
                                is CloudTranslationResult.Success -> {
                                    val elapsedMs = System.currentTimeMillis() - startedAt
                                    testFailed = false
                                    testStatus = "OK (${elapsedMs}ms): \"Hallo\" → \"${outcome.translatedText}\""
                                }
                                CloudTranslationResult.Timeout -> {
                                    testFailed = true
                                    testStatus = "Timed out waiting for the API"
                                }
                                is CloudTranslationResult.Failure -> {
                                    testFailed = true
                                    testStatus = outcome.message
                                }
                            }
                            testingConnection = false
                        }
                    },
                    enabled = !testingConnection,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (testingConnection) "Testing…" else "Test connection")
                }
                testStatus?.let { status ->
                    Text(
                        status,
                        color = if (testFailed) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                HorizontalDivider()
                SettingCheckbox(
                    checked = allowDeviceSpeechService,
                    onCheckedChange = { allowDeviceSpeechService = it },
                    title = "Use phone speech service",
                    description = "Used for Hold to speak and DeepSeek/offline live mode if on-device recognition fails. Audio may be sent to the phone's speech provider.",
                )
                OutlinedTextField(
                    value = speechRateText,
                    onValueChange = { speechRateText = it },
                    label = { Text("Speech rate (0.5–2.0)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                TextButton(onClick = onDeleteLocalData) {
                    Text("Delete all local app data & speech models")
                }
                Text(
                    "Transl v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        apiKey,
                        model,
                        speechRateText.toFloatOrNull()?.coerceIn(0.5f, 2.0f) ?: settings.speechRate,
                        allowDeviceSpeechService,
                        autoSpeak,
                        germanSpeakerName,
                        englishSpeakerName,
                        baseUrl,
                    )
                },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun SettingCheckbox(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    title: String,
    description: String,
) {
    Row(verticalAlignment = Alignment.Top) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Column(Modifier.padding(top = 10.dp)) {
            Text(title)
            Text(description, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun TranslatorViewModel.currentSpeakerName(): String = when (direction.source) {
    Language.GERMAN -> onlineSettings.germanSpeakerName
    Language.ENGLISH -> onlineSettings.englishSpeakerName
}

private fun ConversationState.statusText(liveMode: Boolean): String = when (this) {
    ConversationState.Ready -> if (liveMode) "Preparing to listen…" else ""
    ConversationState.Listening -> if (liveMode) "Listening — pause when your turn is finished" else "Listening… release when finished"
    ConversationState.Transcribing -> "Finishing transcription…"
    ConversationState.Translating -> "Translating this turn…"
    ConversationState.Speaking -> "Speaking translation…"
    is ConversationState.Failure -> message
}

private fun TranslationOrigin.label(fallbackReason: String?): String = when (this) {
    TranslationOrigin.ONLINE -> "Online translation"
    TranslationOrigin.OFFLINE -> "Offline translation"
    TranslationOrigin.OFFLINE_BACKUP -> "Offline backup · ${fallbackReason.orEmpty()}"
}
