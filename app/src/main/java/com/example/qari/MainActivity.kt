package com.example.qari

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.qari.ui.theme.QariTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private var isDarkMode by mutableStateOf(true)
    private var currentSourceMode by mutableStateOf(SOURCE_MODE_FILES)
    private var audioUri by mutableStateOf("")
    private var textUri by mutableStateOf("")
    private var ankerUri by mutableStateOf("")
    private var youtubeUrlText by mutableStateOf("")
    private var srtUri by mutableStateOf("")
    private var modelName by mutableStateOf("")
    private var savedPositionMs by mutableIntStateOf(0)
    private var playbackSpeed by mutableFloatStateOf(1.0f)
    private var uiErrorMessage by mutableStateOf<String?>(null)
    private var customCommands by mutableStateOf<List<CustomVoiceCommand>>(emptyList())

    private val askPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                uiErrorMessage = null
                startForegroundService(Intent(this, PlayerService::class.java))
            } else {
                uiErrorMessage = "Ohne Mikrofonrecht geht es nicht."
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        refreshFromPrefs()

        setContent {
            QariTheme(darkTheme = isDarkMode) {
                val playerState by PlayerService.state.collectAsState()
                var followText by remember { mutableStateOf(false) }
                var showInfoDialog by remember { mutableStateOf(false) }
                var showCustomCommandsDialog by remember { mutableStateOf(false) }

                var metadataDurationMs by remember { mutableIntStateOf(0) }
                LaunchedEffect(currentSourceMode, audioUri) {
                    metadataDurationMs = if (currentSourceMode == SOURCE_MODE_FILES && audioUri.isNotEmpty()) {
                        withContext(Dispatchers.IO) { readAudioDurationMs(audioUri) }
                    } else 0
                }

                var transcript by remember { mutableStateOf<Transcript?>(null) }
                var transcriptError by remember { mutableStateOf<String?>(null) }
                LaunchedEffect(followText, currentSourceMode, textUri, ankerUri, srtUri) {
                    if (!followText) return@LaunchedEffect
                    if (currentSourceMode == SOURCE_MODE_YOUTUBE) {
                        if (srtUri.isEmpty()) {
                            transcript = null
                            transcriptError = "Bitte eine SRT-Datei in den Einstellungen wählen."
                            return@LaunchedEffect
                        }
                    } else if (textUri.isEmpty() || ankerUri.isEmpty()) {
                        transcript = null
                        transcriptError = "Bitte Text- und Anker-Dateien in den Einstellungen wählen."
                        return@LaunchedEffect
                    }
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            if (currentSourceMode == SOURCE_MODE_YOUTUBE) {
                                val srt = contentResolver.openInputStream(Uri.parse(srtUri))!!
                                    .bufferedReader().use { it.readText() }
                                Transcript.fromSrt(srt)
                            } else {
                                val txt = contentResolver.openInputStream(Uri.parse(textUri))!!
                                    .bufferedReader().use { it.readText() }
                                val json = contentResolver.openInputStream(Uri.parse(ankerUri))!!
                                    .bufferedReader().use { it.readText() }
                                Transcript(txt, json)
                            }
                        }
                    }
                    result.fold(
                        onSuccess = {
                            transcript = it
                            transcriptError = null
                        },
                        onFailure = {
                            transcript = null
                            transcriptError = "Text konnte nicht geladen werden: ${it.message}"
                        }
                    )
                }

                val effectiveDurationMs =
                    if (playerState.prepared && playerState.durationMs > 0) playerState.durationMs
                    else metadataDurationMs
                val effectivePositionMs =
                    if (playerState.prepared) playerState.positionMs
                    else savedPositionMs.coerceIn(0, effectiveDurationMs.coerceAtLeast(0))
                val effectiveSpeed =
                    if (playerState.running) playerState.speed
                    else playbackSpeed

                val hasSource = if (currentSourceMode == SOURCE_MODE_YOUTUBE) {
                    youtubeUrlText.isNotBlank()
                } else {
                    audioUri.isNotEmpty()
                }
                val sourceLabel = if (currentSourceMode == SOURCE_MODE_YOUTUBE) {
                    youtubeUrlText.trim().ifEmpty { "Kein YouTube-Link gewählt" }
                } else {
                    if (audioUri.isEmpty()) "Keine Audio gewählt"
                    else Uri.parse(audioUri).lastPathSegment ?: audioUri
                }
                val posKey = positionKeyForSource(currentSourceMode, audioUri, youtubeUrlText)

                MainScreen(
                    playerState = playerState,
                    uiErrorMessage = uiErrorMessage,
                    sourceLabel = sourceLabel,
                    hasSource = hasSource,
                    effectivePositionMs = effectivePositionMs,
                    effectiveDurationMs = effectiveDurationMs,
                    playbackSpeed = effectiveSpeed,
                    followText = followText,
                    onToggleFollowText = { followText = !followText },
                    onOpenCustomCommands = { showCustomCommandsDialog = true },
                    onOpenInfo = { showInfoDialog = true },
                    transcript = transcript,
                    transcriptError = transcriptError,
                    onOpenSettings = {
                        startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
                    },
                    onPlayPauseOrStart = {
                        if (playerState.running) {
                            PlayerService.togglePlayPause()
                        } else {
                            startPlaybackService()
                        }
                    },
                    onStopService = {
                        stopService(Intent(this@MainActivity, PlayerService::class.java))
                    },
                    onSeekTo = { targetMs ->
                        val clamped = targetMs.coerceIn(0, effectiveDurationMs.coerceAtLeast(0))
                        if (playerState.running && playerState.prepared) {
                            PlayerService.seekTo(clamped)
                        } else if (hasSource) {
                            savedPositionMs = clamped
                            prefs().edit().putInt(posKey, clamped).apply()
                        }
                    },
                    onSeekBy = { deltaMs ->
                        if (playerState.running && playerState.prepared) {
                            PlayerService.seekBy(deltaMs)
                        } else if (hasSource) {
                            val clamped = (savedPositionMs + deltaMs)
                                .coerceIn(0, effectiveDurationMs.coerceAtLeast(0))
                            savedPositionMs = clamped
                            prefs().edit().putInt(posKey, clamped).apply()
                        }
                    },
                    onChangeSpeed = { newSpeed ->
                        val normalized = normalizePlaybackSpeed(newSpeed)
                        playbackSpeed = normalized
                        setPlaybackSpeed(normalized)
                        if (playerState.running) {
                            PlayerService.setSpeed(normalized)
                        }
                    }
                )

                if (showInfoDialog) {
                    CommandsInfoDialog(onDismiss = { showInfoDialog = false })
                }
                if (showCustomCommandsDialog) {
                    CustomCommandsDialog(
                        commands = customCommands,
                        onSaveCommands = { updated ->
                            customCommands = updated
                            setCustomVoiceCommands(updated)
                            PlayerService.reloadCommands()
                        },
                        onDismiss = { showCustomCommandsDialog = false }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshFromPrefs()
    }

    private fun refreshFromPrefs() {
        isDarkMode = darkMode()
        currentSourceMode = sourceMode()
        audioUri = setting("audio")
        textUri = setting("text")
        ankerUri = setting("anker")
        youtubeUrlText = youtubeUrl()
        srtUri = srtUri()
        modelName = setting("model")
        playbackSpeed = playbackSpeed()
        customCommands = customVoiceCommands()
        val key = positionKeyForSource(currentSourceMode, audioUri, youtubeUrlText)
        savedPositionMs = if (
            (currentSourceMode == SOURCE_MODE_YOUTUBE && youtubeUrlText.isNotBlank()) ||
            (currentSourceMode == SOURCE_MODE_FILES && audioUri.isNotEmpty())
        ) prefs().getInt(key, 0) else 0
    }

    private fun startPlaybackService() {
        val missingSource = if (currentSourceMode == SOURCE_MODE_YOUTUBE) {
            youtubeUrlText.isBlank() || srtUri.isEmpty()
        } else {
            audioUri.isEmpty() || textUri.isEmpty() || ankerUri.isEmpty()
        }
        if (missingSource || modelName.isBlank()) {
            uiErrorMessage = if (currentSourceMode == SOURCE_MODE_YOUTUBE) {
                "Bitte YouTube-Link, SRT-Datei und Modell in den Einstellungen eintragen."
            } else {
                "Bitte alle Dateien wählen und ein Modell in den Einstellungen eintragen."
            }
            return
        }
        uiErrorMessage = null
        askPermissions.launch(
            buildList {
                add(Manifest.permission.RECORD_AUDIO)
                add(Manifest.permission.POST_NOTIFICATIONS)
                if (Build.VERSION.SDK_INT >= 37) {
                    add(Manifest.permission.ACCESS_LOCAL_NETWORK)
                }
            }.toTypedArray()
        )
    }

    private fun readAudioDurationMs(uriString: String): Int = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(this, Uri.parse(uriString))
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toIntOrNull() ?: 0
        } finally {
            retriever.release()
        }
    }.getOrDefault(0)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(
    playerState: PlayerService.PlayerState,
    uiErrorMessage: String?,
    sourceLabel: String,
    hasSource: Boolean,
    effectivePositionMs: Int,
    effectiveDurationMs: Int,
    playbackSpeed: Float,
    followText: Boolean,
    onToggleFollowText: () -> Unit,
    onOpenCustomCommands: () -> Unit,
    onOpenInfo: () -> Unit,
    transcript: Transcript?,
    transcriptError: String?,
    onOpenSettings: () -> Unit,
    onPlayPauseOrStart: () -> Unit,
    onStopService: () -> Unit,
    onSeekTo: (Int) -> Unit,
    onSeekBy: (Int) -> Unit,
    onChangeSpeed: (Float) -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Qari") },
                actions = {
                    FilterChip(
                        selected = followText,
                        onClick = onToggleFollowText,
                        label = { Text("Text") },
                        modifier = Modifier.padding(end = 4.dp)
                    )
                    IconButton(onClick = onOpenCustomCommands) {
                        VoiceCommandsIcon(
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    IconButton(onClick = onOpenInfo) {
                        InfoIcon(
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    IconButton(onClick = onOpenSettings) {
                        SettingsGearIcon(
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Status & Service Card
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = uiErrorMessage ?: playerState.status,
                            style = MaterialTheme.typography.titleMedium,
                            color = if (uiErrorMessage != null) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            }
                        )
                        Text(
                            text = sourceLabel,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                    if (playerState.running) {
                        OutlinedButton(onClick = onStopService) {
                            Text("Beenden")
                        }
                    }
                }
            }

            // Optional Transcript Follower
            if (followText) {
                ElevatedCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    TranscriptFollowerView(
                        transcript = transcript,
                        transcriptError = transcriptError,
                        positionMs = effectivePositionMs,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp)
                    )
                }
            } else {
                Spacer(modifier = Modifier.weight(1f))
            }

            // Audio SeekBar + Transport Controls
            PlayerControlsCard(
                running = playerState.running,
                isPlaying = playerState.running && playerState.playWanted,
                positionMs = effectivePositionMs,
                durationMs = effectiveDurationMs,
                speed = playbackSpeed,
                canControlAudio = hasSource,
                onPlayPauseOrStart = onPlayPauseOrStart,
                onSeekTo = onSeekTo,
                onSeekBy = onSeekBy,
                onChangeSpeed = onChangeSpeed
            )
        }
    }
}

@Composable
private fun TranscriptFollowerView(
    transcript: Transcript?,
    transcriptError: String?,
    positionMs: Int,
    modifier: Modifier = Modifier
) {
    if (transcriptError != null) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Text(
                text = transcriptError,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
        return
    }

    if (transcript == null) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    val chunkSize = 35
    val words = transcript.wordList
    val chunkCount = (words.size + chunkSize - 1) / chunkSize
    val currentWordIndex = remember(transcript, positionMs) {
        transcript.indexAt(positionMs / 1000.0).coerceIn(0, (words.size - 1).coerceAtLeast(0))
    }
    val activeChunkIndex = currentWordIndex / chunkSize
    val listState = rememberLazyListState()

    LaunchedEffect(activeChunkIndex) {
        if (activeChunkIndex in 0 until chunkCount) {
            listState.animateScrollToItem(activeChunkIndex)
        }
    }

    val highlightBg = MaterialTheme.colorScheme.primaryContainer
    val highlightFg = MaterialTheme.colorScheme.onPrimaryContainer
    val normalFg = MaterialTheme.colorScheme.onSurface
    val skippedFg = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        LazyColumn(
            state = listState,
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(chunkCount) { chunkIdx ->
                val start = chunkIdx * chunkSize
                val end = minOf(words.size, start + chunkSize)
                val annotated = remember(
                    words,
                    start,
                    end,
                    if (chunkIdx == activeChunkIndex) currentWordIndex else -1,
                    highlightBg,
                    highlightFg,
                    normalFg,
                    skippedFg
                ) {
                    buildAnnotatedString {
                        for (i in start until end) {
                            if (i > start) append(" ")
                            val style = when {
                                i == currentWordIndex -> SpanStyle(
                                    background = highlightBg,
                                    color = highlightFg,
                                    fontWeight = FontWeight.Bold
                                )
                                transcript.isSkipped(i) -> SpanStyle(color = skippedFg)
                                else -> SpanStyle(color = normalFg)
                            }
                            withStyle(style) {
                                append(words[i])
                            }
                        }
                    }
                }
                Text(
                    text = annotated,
                    style = MaterialTheme.typography.titleLarge.copy(
                        lineHeight = 36.sp
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun PlayerControlsCard(
    running: Boolean,
    isPlaying: Boolean,
    positionMs: Int,
    durationMs: Int,
    speed: Float,
    canControlAudio: Boolean,
    onPlayPauseOrStart: () -> Unit,
    onSeekTo: (Int) -> Unit,
    onSeekBy: (Int) -> Unit,
    onChangeSpeed: (Float) -> Unit
) {
    var dragging by remember { mutableStateOf(false) }
    var dragPositionMs by remember { mutableFloatStateOf(0f) }

    val sliderMax = durationMs.coerceAtLeast(1).toFloat()
    val displayPosMs = if (dragging) dragPositionMs.roundToInt() else positionMs

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Slider(
                value = displayPosMs.toFloat().coerceIn(0f, sliderMax),
                onValueChange = { newValue ->
                    dragging = true
                    dragPositionMs = newValue
                },
                onValueChangeFinished = {
                    val target = dragPositionMs.roundToInt()
                    dragging = false
                    onSeekTo(target)
                },
                valueRange = 0f..sliderMax,
                enabled = durationMs > 0,
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = formatDurationMs(displayPosMs),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = formatDurationMs(durationMs),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilledTonalButton(
                    onClick = { onSeekBy(-10_000) },
                    enabled = canControlAudio && durationMs > 0
                ) {
                    Text("◀◀ 10s")
                }

                Button(
                    onClick = onPlayPauseOrStart,
                    shape = CircleShape,
                    modifier = Modifier.size(64.dp),
                    contentPadding = PaddingValues(0.dp)
                ) {
                    if (running && isPlaying) {
                        PauseIcon(
                            color = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(26.dp)
                        )
                    } else {
                        PlayIcon(
                            color = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                }

                FilledTonalButton(
                    onClick = { onSeekBy(10_000) },
                    enabled = canControlAudio && durationMs > 0
                ) {
                    Text("10s ▶▶")
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilledTonalButton(
                    onClick = { onChangeSpeed(speed - PLAYBACK_SPEED_STEP) },
                    enabled = speed > MIN_PLAYBACK_SPEED,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)
                ) {
                    Text("−")
                }
                Text(
                    text = String.format(Locale.GERMAN, "%.1fx", speed),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clickable { onChangeSpeed(1.0f) }
                        .padding(horizontal = 20.dp, vertical = 6.dp)
                )
                FilledTonalButton(
                    onClick = { onChangeSpeed(speed + PLAYBACK_SPEED_STEP) },
                    enabled = speed < MAX_PLAYBACK_SPEED,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)
                ) {
                    Text("+")
                }
            }
        }
    }
}

@Composable
private fun PlayIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val path = Path().apply {
            moveTo(size.width * 0.25f, size.height * 0.15f)
            lineTo(size.width * 0.85f, size.height * 0.5f)
            lineTo(size.width * 0.25f, size.height * 0.85f)
            close()
        }
        drawPath(path = path, color = color)
    }
}

@Composable
private fun PauseIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val barWidth = size.width * 0.24f
        val barHeight = size.height * 0.7f
        val top = size.height * 0.15f
        val radius = CornerRadius(barWidth * 0.25f, barWidth * 0.25f)
        drawRoundRect(
            color = color,
            topLeft = Offset(size.width * 0.22f, top),
            size = Size(barWidth, barHeight),
            cornerRadius = radius
        )
        drawRoundRect(
            color = color,
            topLeft = Offset(size.width * 0.54f, top),
            size = Size(barWidth, barHeight),
            cornerRadius = radius
        )
    }
}

@Composable
private fun SettingsGearIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val stroke = size.minDimension * 0.11f
        val outerR = size.minDimension * 0.34f
        val innerR = size.minDimension * 0.14f
        drawCircle(
            color = color,
            radius = outerR,
            center = center,
            style = Stroke(width = stroke)
        )
        drawCircle(
            color = color,
            radius = innerR,
            center = center
        )
        for (i in 0 until 8) {
            val angle = i * Math.PI / 4.0
            val cos = kotlin.math.cos(angle).toFloat()
            val sin = kotlin.math.sin(angle).toFloat()
            drawLine(
                color = color,
                start = Offset(center.x + cos * (outerR * 0.9f), center.y + sin * (outerR * 0.9f)),
                end = Offset(center.x + cos * (size.minDimension * 0.46f), center.y + sin * (size.minDimension * 0.46f)),
                strokeWidth = stroke,
                cap = StrokeCap.Round
            )
        }
    }
}

@Composable
private fun InfoIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val center = Offset(size.width / 2f, size.height / 2f)
        val stroke = size.minDimension * 0.09f
        drawCircle(
            color = color,
            radius = size.minDimension * 0.42f,
            center = center,
            style = Stroke(width = stroke)
        )
        drawCircle(
            color = color,
            radius = size.minDimension * 0.065f,
            center = Offset(center.x, size.height * 0.30f)
        )
        drawLine(
            color = color,
            start = Offset(center.x, size.height * 0.44f),
            end = Offset(center.x, size.height * 0.72f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
    }
}

@Composable
private fun VoiceCommandsIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.095f
        val capsuleWidth = w * 0.34f
        val capsuleHeight = h * 0.44f
        val capsuleLeft = (w - capsuleWidth) / 2f
        val capsuleTop = h * 0.10f
        drawRoundRect(
            color = color,
            topLeft = Offset(capsuleLeft, capsuleTop),
            size = Size(capsuleWidth, capsuleHeight),
            cornerRadius = CornerRadius(capsuleWidth / 2f, capsuleWidth / 2f),
            style = Stroke(width = stroke)
        )
        drawArc(
            color = color,
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(w * 0.22f, h * 0.28f),
            size = Size(w * 0.56f, h * 0.42f),
            style = Stroke(width = stroke, cap = StrokeCap.Round)
        )
        drawLine(
            color = color,
            start = Offset(w * 0.5f, h * 0.70f),
            end = Offset(w * 0.5f, h * 0.87f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawLine(
            color = color,
            start = Offset(w * 0.32f, h * 0.87f),
            end = Offset(w * 0.68f, h * 0.87f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
    }
}

@Composable
private fun CustomCommandsDialog(
    commands: List<CustomVoiceCommand>,
    onSaveCommands: (List<CustomVoiceCommand>) -> Unit,
    onDismiss: () -> Unit
) {
    var editingId by remember { mutableStateOf<String?>(null) }
    var isAdding by remember { mutableStateOf(false) }
    var commandText by remember { mutableStateOf("") }
    var promptText by remember { mutableStateOf("") }
    var commandError by remember { mutableStateOf<String?>(null) }
    var promptError by remember { mutableStateOf<String?>(null) }

    fun startAdd() {
        editingId = null
        isAdding = true
        commandText = ""
        promptText = ""
        commandError = null
        promptError = null
    }

    fun startEdit(item: CustomVoiceCommand) {
        editingId = item.id
        isAdding = false
        commandText = item.command
        promptText = item.prompt
        commandError = null
        promptError = null
    }

    fun cancelEdit() {
        editingId = null
        isAdding = false
        commandError = null
        promptError = null
    }

    fun insertPlaceholder(token: String) {
        promptText = when {
            promptText.isEmpty() -> token
            promptText.last().isWhitespace() -> "$promptText$token"
            else -> "$promptText $token"
        }
        promptError = null
    }

    fun saveEdit() {
        val normalized = normalizeVoiceCommand(commandText)
        val duplicate = commands.any {
            it.id != editingId && normalizeVoiceCommand(it.command) == normalized
        }
        val cmdErr = when {
            normalized.isBlank() -> "Bitte einen Sprachbefehl eingeben."
            normalized in BUILTIN_VOICE_COMMANDS -> "Dieser Befehl ist bereits als Standardbefehl reserviert."
            duplicate -> "Dieser Sprachbefehl existiert bereits."
            else -> null
        }
        val pErr = if (promptText.isBlank()) "Bitte einen Prompt eingeben." else null
        commandError = cmdErr
        promptError = pErr
        if (cmdErr != null || pErr != null) return

        val updated = if (isAdding) {
            commands + CustomVoiceCommand(
                command = commandText.trim(),
                prompt = promptText.trim(),
                enabled = true
            )
        } else {
            commands.map {
                if (it.id == editingId) {
                    it.copy(command = commandText.trim(), prompt = promptText.trim())
                } else it
            }
        }
        onSaveCommands(updated)
        cancelEdit()
    }

    val inEditor = isAdding || editingId != null

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .heightIn(max = 680.dp),
            shape = MaterialTheme.shapes.extraLarge,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = when {
                        isAdding -> "Neuer Sprachbefehl"
                        editingId != null -> "Sprachbefehl bearbeiten"
                        else -> "Eigene Sprachbefehle"
                    },
                    style = MaterialTheme.typography.headlineSmall
                )

                if (inEditor) {
                    Column(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedTextField(
                            value = commandText,
                            onValueChange = {
                                commandText = it
                                commandError = null
                            },
                            label = { Text("Sprachbefehl (z. B. grammatik)") },
                            singleLine = true,
                            isError = commandError != null,
                            supportingText = commandError?.let { err -> { Text(err) } },
                            modifier = Modifier.fillMaxWidth()
                        )

                        OutlinedTextField(
                            value = promptText,
                            onValueChange = {
                                promptText = it
                                promptError = null
                            },
                            label = { Text("Ollama-Prompt") },
                            minLines = 4,
                            maxLines = 8,
                            isError = promptError != null,
                            supportingText = promptError?.let { err -> { Text(err) } },
                            modifier = Modifier.fillMaxWidth()
                        )

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            listOf("{text}", "{wort}", "{sprache}").forEach { token ->
                                AssistChip(
                                    onClick = { insertPlaceholder(token) },
                                    label = { Text("+ $token") }
                                )
                            }
                        }

                        Text(
                            text = "Platzhalter: {text} übergibt den aktuellen Textabschnitt (wie „übersetzen“). " +
                                "{wort} nimmt nach dem Piepton ein arabisches Wort auf (wie „wort“). " +
                                "{sprache} setzt die eingestellte Zielsprache ein.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(onClick = { cancelEdit() }) {
                            Text("Abbrechen")
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(onClick = { saveEdit() }) {
                            Text("Speichern")
                        }
                    }
                } else {
                    Text(
                        text = "Separat von den Standardbefehlen. Platzhalter: {text}, {wort}, {sprache}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (commands.isEmpty()) {
                        OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = "Noch keine eigenen Sprachbefehle angelegt. Tippe auf „Neuer Befehl“, " +
                                    "um einen individuellen Sprachbefehl mit eigenem Ollama-Prompt zu erstellen.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(16.dp)
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            commands.forEach { item ->
                                val modeLabel = when {
                                    item.prompt.contains("{wort}") -> "Wort ({wort})"
                                    item.prompt.contains("{text}") -> "Text ({text})"
                                    else -> "Direkt"
                                }
                                OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = "„${item.command}“",
                                                    style = MaterialTheme.typography.titleMedium,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = MaterialTheme.colorScheme.primary
                                                )
                                                Text(
                                                    text = modeLabel,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                            Switch(
                                                checked = item.enabled,
                                                onCheckedChange = { checked ->
                                                    onSaveCommands(
                                                        commands.map {
                                                            if (it.id == item.id) it.copy(enabled = checked)
                                                            else it
                                                        }
                                                    )
                                                }
                                            )
                                        }
                                        Text(
                                            text = item.prompt,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 3,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.End
                                        ) {
                                            TextButton(onClick = { startEdit(item) }) {
                                                Text("Bearbeiten")
                                            }
                                            TextButton(
                                                onClick = {
                                                    onSaveCommands(commands.filterNot { it.id == item.id })
                                                },
                                                colors = ButtonDefaults.textButtonColors(
                                                    contentColor = MaterialTheme.colorScheme.error
                                                )
                                            ) {
                                                Text("Löschen")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilledTonalButton(onClick = { startAdd() }) {
                            Text("+ Neuer Befehl")
                        }
                        TextButton(onClick = onDismiss) {
                            Text("Schließen")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CommandsInfoDialog(onDismiss: () -> Unit) {
    val commands = listOf(
        "„stopp“ / „stop“" to "Pausiert die Wiedergabe oder bricht die aktuelle Aktion ab.",
        "„weiter“" to "Setzt die Audiowiedergabe fort.",
        "„zurück“" to "Springt in der Audiowiedergabe zurück (Standard: 10 Sekunden, in den Einstellungen anpassbar).",
        "„übersetzen“" to "Pausiert das Audio, übersetzt den aktuellen Abschnitt (ca. 2–3 Sätze) und liest die Übersetzung vor.",
        "„wort“" to "Nach dem Piepton das gesuchte arabische Wort sprechen – die App sucht es im Kontext und erklärt die Bedeutung.",
        "„nein“" to "Wechselt nach „wort“ zum nächsten möglichen Treffer, falls das falsche Wort erkannt wurde."
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Sprachbefehle") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                commands.forEach { (cmd, desc) ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = cmd,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = desc,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Schließen")
            }
        }
    )
}
