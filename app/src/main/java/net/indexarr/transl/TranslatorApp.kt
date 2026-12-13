package net.indexarr.transl

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.abs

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
    var liveControlsExpanded by remember { mutableStateOf(false) }
    var composerExpanded by remember { mutableStateOf(false) }
    val darkTheme = isSystemInDarkTheme()
    val speakerIndexById = remember(viewModel.speakers) {
        viewModel.speakers.mapIndexed { idx, sp -> sp.id to idx }.toMap()
    }

    DisposableEffect(view, viewModel.liveMode) {
        view.keepScreenOn = viewModel.liveMode
        onDispose { view.keepScreenOn = false }
    }

    LaunchedEffect(viewModel.liveMode) {
        if (viewModel.liveMode) {
            liveControlsExpanded = false
            composerExpanded = false
        }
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
    LaunchedEffect(viewModel.history.size, viewModel.history.lastOrNull()?.sourceText?.length) {
        if (viewModel.history.isNotEmpty()) listState.animateScrollToItem(viewModel.history.lastIndex)
    }

    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Transl") },
            actions = {
                if (viewModel.history.isNotEmpty()) {
                    TextButton(onClick = viewModel::clearConversation) { Text("Clear") }
                }
                TextButton(onClick = viewModel::openSettings) { Text("Settings") }
            },
        )

        AnimatedVisibility(
            visible = viewModel.liveMode,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            CompactLiveBar(
                viewModel = viewModel,
                expanded = liveControlsExpanded,
                speakerIndexById = speakerIndexById,
                darkTheme = darkTheme,
                onToggleExpanded = { liveControlsExpanded = !liveControlsExpanded },
                onStopLive = viewModel::stopLiveMode,
                onSpeakerClick = { speaker -> renamingSpeaker = speaker },
            )
        }

        AnimatedVisibility(
            visible = !viewModel.liveMode,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            ConversationControls(
                viewModel = viewModel,
                speakerIndexById = speakerIndexById,
                darkTheme = darkTheme,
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
        }

        if (viewModel.history.isEmpty()) {
            EmptyConversation(
                liveMode = viewModel.liveMode,
                localSherpaMode = viewModel.isLocalSherpaLiveAvailable,
                roomAudioMode = viewModel.isNativeAudioLiveAvailable,
                modifier = Modifier.weight(1f),
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item { Spacer(Modifier.height(2.dp)) }
                items(viewModel.history) { entry ->
                    val linkedSpeaker = entry.speakerId?.let { id ->
                        viewModel.speakers.firstOrNull { it.id == id }
                    }
                    ConversationTurn(
                        entry = entry,
                        speakerColorIndex = entry.speakerId?.let { speakerPaletteIndex(it, speakerIndexById) },
                        darkTheme = darkTheme,
                        onSpeak = { viewModel.speakTranslation(entry) },
                        onCopy = { clipboard.setText(AnnotatedString(entry.translatedText)) },
                        onRenameSpeaker = linkedSpeaker?.let { sp -> { renamingSpeaker = sp } },
                    )
                }
                item { Spacer(Modifier.height(6.dp)) }
            }
        }

        Composer(
            viewModel = viewModel,
            expanded = composerExpanded,
            onToggleExpanded = { composerExpanded = !composerExpanded },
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
            micSensitivity = viewModel.micSensitivity,
            onMicSensitivityChange = viewModel::updateMicSensitivity,
            recordingSection = { RecordingSettingsSection(viewModel) },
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
private fun CompactLiveBar(
    viewModel: TranslatorViewModel,
    expanded: Boolean,
    speakerIndexById: Map<String, Int>,
    darkTheme: Boolean,
    onToggleExpanded: () -> Unit,
    onStopLive: () -> Unit,
    onSpeakerClick: (SpeakerProfile) -> Unit,
) {
    val activeProvider = TranslationProviderPreset.matching(viewModel.onlineSettings.baseUrl)
    val inRoomPipeline = viewModel.activeLiveCaptureMode == LiveCaptureMode.LOCAL_SHERPA_ASR ||
        viewModel.activeLiveCaptureMode == LiveCaptureMode.ROOM_AUDIO
    val isLocalSherpa = viewModel.activeLiveCaptureMode == LiveCaptureMode.LOCAL_SHERPA_ASR

    val recording by viewModel.recordingStatus.collectAsState()
    val metricsSuffix = buildString {
        if (recording.activeConversationId != null) {
            append(" · ● REC")
            if (recording.queuedItems > 0) append(" (${recording.queuedItems} queued)")
        }
        if (viewModel.pendingAudioClips > 0) {
            append(" · ${viewModel.pendingAudioClips} pending")
        }
        if (isLocalSherpa) {
            viewModel.lastAsrLatencyMs?.let { append(" · ASR ${it}ms") }
            viewModel.lastClipLatencyMs?.let { append(" · API ${it}ms") }
        } else {
            viewModel.lastClipLatencyMs?.let { append(" · ${it}ms") }
        }
    }
    val statusLabel = if (inRoomPipeline) {
        when {
            viewModel.state == ConversationState.Speaking -> "Speaking…$metricsSuffix"
            viewModel.roomSpeechDetected -> "Hearing speech…$metricsSuffix"
            viewModel.state == ConversationState.Translating -> "Translating…$metricsSuffix"
            isLocalSherpa -> "Listening (local)$metricsSuffix"
            else -> "Listening (room)$metricsSuffix"
        }
    } else {
        viewModel.state.statusText(true)
    }
    val dotColor = when {
        viewModel.roomSpeechDetected -> MaterialTheme.colorScheme.error
        viewModel.state == ConversationState.Speaking || viewModel.state == ConversationState.Translating ->
            MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        tonalElevation = 2.dp,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
                        .size(8.dp)
                        .background(dotColor, CircleShape),
                )
                Text(
                    statusLabel,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(
                    onClick = onToggleExpanded,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.heightIn(min = 32.dp),
                ) {
                    Text(if (expanded) "Hide ▴" else "Controls ▾", style = MaterialTheme.typography.labelMedium)
                }
                Button(
                    onClick = onStopLive,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.heightIn(min = 32.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) {
                    Text("Stop", style = MaterialTheme.typography.labelMedium)
                }
            }
            if (inRoomPipeline) {
                LinearProgressIndicator(
                    progress = { viewModel.roomAudioLevel.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp),
                )
            } else if (viewModel.draft.isNotBlank()) {
                Text(
                    viewModel.draft,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            viewModel.lastLiveNotice?.let { notice ->
                Text(
                    notice,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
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
                    if (viewModel.speakers.isNotEmpty()) {
                        SpeakerChipRow(
                            speakers = viewModel.speakers,
                            speakerIndexById = speakerIndexById,
                            darkTheme = darkTheme,
                            onSpeakerClick = onSpeakerClick,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpeakerChipRow(
    speakers: List<SpeakerProfile>,
    speakerIndexById: Map<String, Int>,
    darkTheme: Boolean,
    onSpeakerClick: (SpeakerProfile) -> Unit,
) {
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
            speakers.forEach { speaker ->
                val colorStyle = speakerColorStyle(speakerPaletteIndex(speaker.id, speakerIndexById), darkTheme)
                AssistChip(
                    onClick = { onSpeakerClick(speaker) },
                    leadingIcon = {
                        Box(
                            Modifier
                                .size(8.dp)
                                .background(colorStyle.accent, CircleShape),
                        )
                    },
                    label = {
                        val langBadge = speaker.primaryLanguage?.code?.uppercase()?.let { " · $it" }.orEmpty()
                        Text("${speaker.displayName}$langBadge")
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConversationControls(
    viewModel: TranslatorViewModel,
    speakerIndexById: Map<String, Int>,
    darkTheme: Boolean,
    onStartLive: () -> Unit,
    onDownloadLocalModel: () -> Unit,
    onSpeakerClick: (SpeakerProfile) -> Unit,
) {
    val activeProvider = TranslationProviderPreset.matching(viewModel.onlineSettings.baseUrl)
    val localSherpaReady = viewModel.isLocalSherpaLiveAvailable
    val roomAudioReady = viewModel.isNativeAudioLiveAvailable

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        when {
                            localSherpaReady -> "Fast local room mode"
                            roomAudioReady -> "Multi-speaker room"
                            else -> viewModel.currentSpeakerName()
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        when {
                            localSherpaReady ->
                                "Silero VAD + Parakeet DE ↔ EN · neural speakers"
                            roomAudioReady ->
                                "Auto DE ↔ EN · silent room mic"
                            else ->
                                "${viewModel.direction.source.label} → ${viewModel.direction.target.label}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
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
                SpeakerChipRow(
                    speakers = viewModel.speakers,
                    speakerIndexById = speakerIndexById,
                    darkTheme = darkTheme,
                    onSpeakerClick = onSpeakerClick,
                )
            }
            Button(
                onClick = onStartLive,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Start live conversation")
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
    speakerColorIndex: Int?,
    darkTheme: Boolean,
    onSpeak: () -> Unit,
    onCopy: () -> Unit,
    onRenameSpeaker: (() -> Unit)? = null,
) {
    val alignRight = entry.direction.source == Language.ENGLISH
    val speakerStyle = speakerColorIndex?.let { speakerColorStyle(it, darkTheme) }
    val containerColor = speakerStyle?.container ?: if (alignRight) {
        MaterialTheme.colorScheme.secondaryContainer
    } else {
        MaterialTheme.colorScheme.primaryContainer
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (alignRight) Arrangement.End else Arrangement.Start,
    ) {
        Card(
            modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(0.92f),
            colors = CardDefaults.cardColors(
                containerColor = containerColor,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
        ) {
            Column(Modifier.padding(horizontal = 11.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val headerModifier = if (onRenameSpeaker != null) {
                    Modifier.clickable(onClick = onRenameSpeaker)
                } else {
                    Modifier
                }
                Row(
                    modifier = headerModifier,
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (speakerStyle != null) {
                        Box(
                            Modifier
                                .size(8.dp)
                                .background(speakerStyle.accent, CircleShape),
                        )
                    }
                    Text(
                        "${entry.speakerName} · ${entry.direction.source.label} → ${entry.direction.target.label}",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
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
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(
                        onClick = onSpeak,
                        enabled = !entry.isPendingTranslation && entry.translatedText.isNotBlank(),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.heightIn(min = 28.dp),
                    ) { Text("Speak", style = MaterialTheme.typography.labelMedium) }
                    TextButton(
                        onClick = onCopy,
                        enabled = !entry.isPendingTranslation && entry.translatedText.isNotBlank(),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        modifier = Modifier.heightIn(min = 28.dp),
                    ) { Text("Copy", style = MaterialTheme.typography.labelMedium) }
                }
            }
        }
    }
}

@Composable
private fun Composer(
    viewModel: TranslatorViewModel,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    microphoneInteraction: MutableInteractionSource,
    onTranslate: () -> Unit,
) {
    if (viewModel.liveMode) {
        Spacer(Modifier.navigationBarsPadding())
        return
    }

    val showInputs = expanded ||
        viewModel.draft.isNotBlank() ||
        viewModel.state == ConversationState.Listening ||
        viewModel.state == ConversationState.Transcribing ||
        viewModel.state == ConversationState.Translating
    val status = viewModel.state.statusText(false)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding(),
        tonalElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onToggleExpanded,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.heightIn(min = 32.dp),
                ) {
                    Text(
                        if (showInputs) "Hide text & hold-to-speak ▾" else "Type or hold to speak ▴",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                if (status.isNotEmpty() && !showInputs) {
                    Text(
                        status,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 8.dp),
                        color = if (viewModel.state is ConversationState.Failure) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            AnimatedVisibility(visible = showInputs) {
                Column(
                    modifier = Modifier.padding(bottom = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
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
    micSensitivity: Float,
    onMicSensitivityChange: (Float) -> Unit,
    recordingSection: @Composable () -> Unit,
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
                    "Microphone sensitivity",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "Raise this if quiet or distant conversations are missed; lower it if background noise triggers false captions. Applies immediately.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Slider(
                    value = micSensitivity,
                    onValueChange = onMicSensitivityChange,
                    valueRange = MicSensitivity.MIN..MicSensitivity.MAX,
                )
                Text(
                    "Input boost +${"%.0f".format(20.0 * kotlin.math.log10(MicSensitivity.inputGain(micSensitivity).toDouble()))} dB · speech threshold ${"%.2f".format(MicSensitivity.vadThreshold(micSensitivity))}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                recordingSection()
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

internal const val SPEAKER_PALETTE_SIZE = 8

private data class SpeakerColorStyle(
    val container: Color,
    val accent: Color,
)

private val LIGHT_SPEAKER_PALETTE = listOf(
    SpeakerColorStyle(container = Color(0xFFDCEBFF), accent = Color(0xFF1A66CC)), // 1: Blue
    SpeakerColorStyle(container = Color(0xFFD5F3EA), accent = Color(0xFF0E7C66)), // 2: Teal
    SpeakerColorStyle(container = Color(0xFFFDEBD0), accent = Color(0xFFB36200)), // 3: Amber
    SpeakerColorStyle(container = Color(0xFFEBE0FF), accent = Color(0xFF6B3EC4)), // 4: Lavender
    SpeakerColorStyle(container = Color(0xFFFCE0E6), accent = Color(0xFFB83254)), // 5: Rose
    SpeakerColorStyle(container = Color(0xFFE3F2D2), accent = Color(0xFF467A1E)), // 6: Sage
    SpeakerColorStyle(container = Color(0xFFD4F1F9), accent = Color(0xFF0B7292)), // 7: Cyan
    SpeakerColorStyle(container = Color(0xFFF7E2D6), accent = Color(0xFFA84C24)), // 8: Terracotta
)

private val DARK_SPEAKER_PALETTE = listOf(
    SpeakerColorStyle(container = Color(0xFF1B3350), accent = Color(0xFF7CB4FF)), // 1: Blue
    SpeakerColorStyle(container = Color(0xFF153B34), accent = Color(0xFF63D9BE)), // 2: Teal
    SpeakerColorStyle(container = Color(0xFF4A3214), accent = Color(0xFFFFBC6B)), // 3: Amber
    SpeakerColorStyle(container = Color(0xFF352456), accent = Color(0xFFC5A3FF)), // 4: Lavender
    SpeakerColorStyle(container = Color(0xFF4D1F2B), accent = Color(0xFFFF8CA6)), // 5: Rose
    SpeakerColorStyle(container = Color(0xFF283E1A), accent = Color(0xFFA2DB74)), // 6: Sage
    SpeakerColorStyle(container = Color(0xFF153A46), accent = Color(0xFF6CD6F0)), // 7: Cyan
    SpeakerColorStyle(container = Color(0xFF4A2B1E), accent = Color(0xFFF7A683)), // 8: Terracotta
)

private val SPEAKER_TRAILING_DIGITS = Regex("(\\d+)$")

internal fun speakerPaletteIndex(
    speakerId: String,
    speakerIndexById: Map<String, Int>,
    paletteSize: Int = SPEAKER_PALETTE_SIZE,
): Int {
    val raw = speakerIndexById[speakerId]
        ?: SPEAKER_TRAILING_DIGITS.find(speakerId)?.groupValues?.get(1)?.toIntOrNull()?.minus(1)?.coerceAtLeast(0)
        ?: abs(speakerId.hashCode())
    return Math.floorMod(raw, paletteSize)
}

private fun speakerColorStyle(index: Int, darkTheme: Boolean): SpeakerColorStyle {
    val palette = if (darkTheme) DARK_SPEAKER_PALETTE else LIGHT_SPEAKER_PALETTE
    return palette[Math.floorMod(index, palette.size)]
}

@Composable
private fun RecordingSettingsSection(viewModel: TranslatorViewModel) {
    val saved = viewModel.recordingSettings
    val status by viewModel.recordingStatus.collectAsState()
    var recordingEnabled by remember(saved) { mutableStateOf(saved.recordingEnabled) }
    var uploadEnabled by remember(saved) { mutableStateOf(saved.uploadEnabled) }
    var endpoint by remember(saved) { mutableStateOf(saved.endpoint) }
    var bucket by remember(saved) { mutableStateOf(saved.bucket) }
    var prefix by remember(saved) { mutableStateOf(saved.prefix) }
    var region by remember(saved) { mutableStateOf(saved.region) }
    var accessKeyId by remember(saved) { mutableStateOf(saved.accessKeyId) }
    var secretAccessKey by remember(saved) { mutableStateOf(saved.secretAccessKey) }
    var pathStyle by remember(saved) { mutableStateOf(saved.pathStyle) }
    var deleteAfterUpload by remember(saved) { mutableStateOf(saved.deleteAfterUpload) }
    val edited = RecordingSettings(
        recordingEnabled, uploadEnabled, endpoint, bucket, prefix, region,
        accessKeyId, secretAccessKey, pathStyle, deleteAfterUpload,
    )

    Text("Conversation recording", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    Text(
        "Saves each live utterance as a WAV with a JSON sidecar (transcript, translation, languages, mic and model settings) " +
            "so translation and speech recognition can be tuned. Only record people who have agreed to it.",
        style = MaterialTheme.typography.bodySmall,
    )
    SettingCheckbox(
        checked = recordingEnabled,
        onCheckedChange = { recordingEnabled = it },
        title = "Record conversations",
        description = "Shows ● REC in the live bar while recording.",
    )
    SettingCheckbox(
        checked = uploadEnabled,
        onCheckedChange = { uploadEnabled = it },
        title = "Upload to S3 storage",
        description = "Queued on the phone and uploaded in the background when the endpoint is reachable (e.g. on Tailscale).",
    )
    if (uploadEnabled) {
        OutlinedTextField(endpoint, { endpoint = it }, label = { Text("S3 endpoint") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(bucket, { bucket = it }, label = { Text("Bucket") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(prefix, { prefix = it }, label = { Text("Key prefix") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(region, { region = it }, label = { Text("Region") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(accessKeyId, { accessKeyId = it }, label = { Text("Access key ID") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(
            secretAccessKey,
            { secretAccessKey = it },
            label = { Text("Secret access key") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
        )
        SettingCheckbox(pathStyle, { pathStyle = it }, "Path-style addressing", "Required for Garage and MinIO.")
        SettingCheckbox(
            deleteAfterUpload,
            { deleteAfterUpload = it },
            "Delete from phone after upload",
            "Off keeps an archived copy on the phone after each confirmed upload.",
        )
    }
    val statusText = buildString {
        append(if (status.recordingEnabled) "Recording on" else "Recording off")
        append(" · ${status.queuedItems} queued (${status.queuedBytes / 1024} KB)")
        if (status.uploading) append(" · uploading…")
        if (status.uploadedThisRun > 0) append(" · ${status.uploadedThisRun} uploaded")
        status.lastError?.let { append("\n$it") }
        status.nextRetryAtMs?.let {
            val secs = ((it - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
            append(" · retry in ${secs}s")
        }
    }
    Text(
        statusText,
        style = MaterialTheme.typography.bodySmall,
        color = if (status.lastError != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { viewModel.saveRecordingSettings(edited) }, enabled = edited != saved) { Text("Save recording") }
        OutlinedButton(onClick = viewModel::uploadRecordingsNow, enabled = status.uploadEnabled && status.queuedItems > 0) {
            Text("Upload now")
        }
    }
}
