package com.medha.wear

import android.Manifest
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Base64
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material.*
import com.medha.shared.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private enum class WatchRoute { RECORDER, HERMES, NOTES, PAIR }

class MainActivity : ComponentActivity() {
    private val backHoldProgress = mutableStateOf(0f)
    private var backHoldJob: Job? = null

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && RecordingForegroundService.state.value.isRecording) {
            if (event?.repeatCount == 0 && backHoldJob == null) {
                backHoldJob = lifecycleScope.launch {
                    val totalMs = 3000L
                    val stepMs = 50L
                    var elapsed = 0L
                    vibrate(this@MainActivity, 18)
                    while (elapsed < totalMs) {
                        delay(stepMs)
                        elapsed += stepMs
                        backHoldProgress.value = (elapsed.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
                        if (elapsed == 1000L) vibrate(this@MainActivity, 25)
                        if (elapsed == 2000L) vibrate(this@MainActivity, 35)
                    }
                    vibrate(this@MainActivity, 85)
                    RecordingForegroundService.stop(this@MainActivity)
                    backHoldProgress.value = 0f
                    backHoldJob = null
                }
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && (backHoldJob != null || RecordingForegroundService.state.value.isRecording)) {
            backHoldJob?.cancel()
            backHoldJob = null
            backHoldProgress.value = 0f
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onDestroy() {
        backHoldJob?.cancel()
        backHoldJob = null
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val startRoute = when (intent?.getStringExtra("route")) {
            "hermes" -> WatchRoute.HERMES
            "notes" -> WatchRoute.NOTES
            "pair" -> WatchRoute.PAIR
            else -> WatchRoute.RECORDER
        }
        setContent {
            val context = LocalContext.current
            val prefs = remember { MedhaPrefs(context) }
            val api = remember { MedhaApiClient(prefs) }
            var route by remember { mutableStateOf(if (prefs.isPaired) startRoute else WatchRoute.PAIR) }
            val recState by RecordingForegroundService.state.collectAsState()
            val holdProgress by backHoldProgress

            // Keep screen gently awake only while actively viewing an active recording;
            // the ForegroundService + PARTIAL_WAKE_LOCK keeps recording alive even when screen turns off!
            LaunchedEffect(recState.isRecording) {
                if (recState.isRecording) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            MaterialTheme {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF000000))
                ) {
                    when (route) {
                        WatchRoute.RECORDER -> RecorderScreen(
                            state = recState,
                            isPaired = prefs.isPaired,
                            backHoldProgress = holdProgress,
                            onNavigate = { route = it }
                        )
                        WatchRoute.HERMES -> HermesWatchScreen(
                            api = api,
                            onBack = { route = WatchRoute.RECORDER }
                        )
                        WatchRoute.NOTES -> RecentNotesScreen(
                            api = api,
                            onBack = { route = WatchRoute.RECORDER }
                        )
                        WatchRoute.PAIR -> PairingScreen(
                            prefs = prefs,
                            api = api,
                            onPaired = { route = WatchRoute.RECORDER },
                            onBack = { route = WatchRoute.RECORDER }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RecorderScreen(
    state: RecordingUiState,
    isPaired: Boolean,
    backHoldProgress: Float,
    onNavigate: (WatchRoute) -> Unit
) {
    val ctx = LocalContext.current
    var mode by remember { mutableStateOf(RecordingMode.NOTE) }
    var stopArmed by remember { mutableStateOf(false) }
    var pauseArmed by remember { mutableStateOf(false) }

    // Block accidental quick Back/swipe-back while recording (hold Back 3s to stop)
    BackHandler(enabled = state.isRecording) {}

    LaunchedEffect(stopArmed) {
        if (stopArmed) {
            delay(4000L)
            stopArmed = false
        }
    }
    LaunchedEffect(pauseArmed) {
        if (pauseArmed) {
            delay(4000L)
            pauseArmed = false
        }
    }
    LaunchedEffect(state.isRecording) {
        if (!state.isRecording) {
            stopArmed = false
            pauseArmed = false
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted[Manifest.permission.RECORD_AUDIO] == true) {
            vibrate(ctx, 35)
            RecordingForegroundService.start(ctx, "wearos", mode)
        }
    }

    fun startOrStop() {
        if (state.isRecording) {
            if (!stopArmed) {
                stopArmed = true
                vibrate(ctx, 22)
            } else {
                stopArmed = false
                vibrate(ctx, 60)
                RecordingForegroundService.stop(ctx)
            }
        } else {
            val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            val allOk = needed.all {
                ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED
            }
            if (allOk) {
                vibrate(ctx, 35)
                RecordingForegroundService.start(ctx, "wearos", mode)
            } else {
                permLauncher.launch(needed.toTypedArray())
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceEvenly
        ) {
            // Top mode chip / status (centered inside top chord of round screen)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(99.dp))
                        .background(Color(0xFF1A1410))
                        .border(0.75.dp, Color(0x66FFB800), RoundedCornerShape(99.dp))
                        .clickable(enabled = !state.isRecording) { mode = mode.next() }
                        .padding(horizontal = 9.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = if (state.isRecording) state.mode.label else "${mode.label} ↻",
                        color = Color(0xFFFFD166),
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (!isPaired) {
                    Text("Unpaired", color = Color(0xFFFF6B4A), fontSize = 9.5.sp)
                }
            }

            // Hero circular Record / Stop button with live amplitude halo
            val haloSize = (76f + state.amplitude * 14f).dp
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(92.dp)) {
                if (state.isRecording) {
                    Box(
                        modifier = Modifier
                            .size(haloSize)
                            .clip(CircleShape)
                            .background(Color(0x44FF3355))
                    )
                }
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(
                            if (state.isRecording) {
                                if (stopArmed) {
                                    Brush.linearGradient(listOf(Color(0xFFD91E41), Color(0xFFFF8800)))
                                } else {
                                    Brush.linearGradient(listOf(Color(0xFFFF2E54), Color(0xFFFF6B35)))
                                }
                            } else {
                                Brush.linearGradient(listOf(Color(0xFFFFB800), Color(0xFFFF5533)))
                            }
                        )
                        .border(
                            width = if (stopArmed) 2.5.dp else 0.dp,
                            color = if (stopArmed) Color(0xFFFFE066) else Color.Transparent,
                            shape = CircleShape
                        )
                        .clickable { startOrStop() }
                ) {
                    Text(
                        text = when {
                            !state.isRecording -> "REC"
                            stopArmed -> "TAP\nSTOP"
                            else -> "STOP"
                        },
                        color = Color.White,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = if (stopArmed) 11.5.sp else 15.sp,
                        lineHeight = 13.sp,
                        textAlign = TextAlign.Center,
                        letterSpacing = 0.8.sp
                    )
                }
            }

            // Elapsed timer (max 60:00)
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(horizontal = 6.dp)
            ) {
                Text(
                    text = "${Formatters.mmSs(state.elapsedSec)} / 60:00",
                    color = if (state.isRecording) Color.White else Color(0xFFFFE4B5),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = when {
                        stopArmed -> "Tap STOP again"
                        pauseArmed -> "Tap Pause again"
                        state.isRecording -> "Hold Back 3s · ★${state.bookmarksCount}"
                        else -> state.statusText
                    },
                    color = if (stopArmed || pauseArmed) Color(0xFFFFB800) else Color(0xFF00E68A),
                    fontSize = 9.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }

            // Bottom controls (sized to stay well inside the round bezel)
            if (state.isRecording) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(if (pauseArmed) Color(0xFFE5484D) else Color(0xFF231B16))
                            .border(0.75.dp, Color(0x66FFB800), RoundedCornerShape(99.dp))
                            .clickable {
                                if (state.isPaused) {
                                    pauseArmed = false
                                    vibrate(ctx, 20)
                                    RecordingForegroundService.togglePause(ctx)
                                } else if (!pauseArmed) {
                                    pauseArmed = true
                                    vibrate(ctx, 18)
                                } else {
                                    pauseArmed = false
                                    vibrate(ctx, 30)
                                    RecordingForegroundService.togglePause(ctx)
                                }
                            }
                            .padding(horizontal = 11.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = when {
                                state.isPaused -> "Resume"
                                pauseArmed -> "Confirm?"
                                else -> "Pause"
                            },
                            color = Color.White,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(Color(0xFFD9820B))
                            .clickable {
                                vibrate(ctx, 40)
                                RecordingForegroundService.bookmark(ctx, "Highlight")
                            }
                            .padding(horizontal = 11.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = "★ Pin",
                            color = Color.White,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    MiniNavPill("Hermes") { onNavigate(WatchRoute.HERMES) }
                    MiniNavPill("Notes") { onNavigate(WatchRoute.NOTES) }
                    MiniNavPill("Pair") { onNavigate(WatchRoute.PAIR) }
                }
            }
        }

        // Hardware Back-button 3-second hold circular progress ring overlay
        if (backHoldProgress > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xAA000000)),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.fillMaxSize().padding(6.dp)) {
                    drawArc(
                        color = Color(0x33FFB800),
                        startAngle = -90f,
                        sweepAngle = 360f,
                        useCenter = false,
                        style = Stroke(width = 10.dp.toPx(), cap = StrokeCap.Round)
                    )
                    drawArc(
                        brush = Brush.sweepGradient(listOf(Color(0xFFFFB800), Color(0xFFFF3355), Color(0xFFFF6B35))),
                        startAngle = -90f,
                        sweepAngle = 360f * backHoldProgress,
                        useCenter = false,
                        style = Stroke(width = 10.dp.toPx(), cap = StrokeCap.Round)
                    )
                }
                val secsLeft = (3 - (backHoldProgress * 3f).toInt()).coerceIn(1, 3)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "${secsLeft}s",
                        color = Color(0xFFFFB800),
                        fontSize = 28.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                    Text(
                        text = "Keep holding Back\nto stop recording",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

@Composable
private fun MiniNavPill(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(99.dp))
            .background(Color(0xFF1A1410))
            .border(0.5.dp, Color(0x55FFB800), RoundedCornerShape(99.dp))
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 5.dp)
    ) {
        Text(label, color = Color(0xFFFFF5E1), fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun HermesWatchScreen(api: MedhaApiClient, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var isCapturing by remember { mutableStateOf(false) }
    var isThinking by remember { mutableStateOf(false) }
    var replyText by remember { mutableStateOf("Tap Talk to ask Hermes anything.\nOutputs mirror to Telegram.") }
    var lastTtsB64 by remember { mutableStateOf<String?>(null) }
    var clipRecorder by remember { mutableStateOf<WavChunkRecorder?>(null) }
    var lastClip by remember { mutableStateOf<File?>(null) }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}

    fun toggleTalk() {
        if (isThinking) return
        if (!isCapturing) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                permLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return
            }
            val dir = File(ctx.cacheDir, "hermes_ptt").apply { deleteRecursively(); mkdirs() }
            val r = WavChunkRecorder(
                outputDir = dir,
                onChunkReady = { file, _, _ -> lastClip = file },
                onProgress = { _, _ -> },
                onMaxReached = {}
            )
            clipRecorder = r
            r.start()
            isCapturing = true
            replyText = "Listening… tap Send"
            vibrate(ctx, 25)
        } else {
            isCapturing = false
            isThinking = true
            replyText = "Asking Hermes…"
            scope.launch {
                val clip = withContext(Dispatchers.IO) {
                    clipRecorder?.stopAndJoin(3000L)
                    clipRecorder = null
                    lastClip
                }
                if (clip == null || !clip.exists()) {
                    replyText = "No audio captured."
                    isThinking = false
                    return@launch
                }
                try {
                    val res = withContext(Dispatchers.IO) {
                        api.sendAgentVoice(clip, source = "wearos", wantTts = true)
                    }
                    replyText = res.reply
                    val tts = res.ttsAudioBase64
                    lastTtsB64 = tts
                    if (tts != null) {
                        playBase64Audio(ctx, tts)
                    }
                } catch (e: Exception) {
                    replyText = "Error: ${e.message}"
                } finally {
                    clip.delete()
                    isThinking = false
                }
            }
        }
    }

    ScalingLazyColumn(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 22.dp)
    ) {
        item {
            Text("Hermes", color = Color(0xFFFFB800), fontWeight = FontWeight.Bold, fontSize = 14.sp)
        }
        item {
            Spacer(Modifier.height(6.dp))
            Button(
                onClick = { toggleTalk() },
                colors = ButtonDefaults.buttonColors(
                    backgroundColor = if (isCapturing) Color(0xFFFF3355) else Color(0xFF00B871)
                ),
                modifier = Modifier.size(64.dp)
            ) {
                Text(if (isCapturing) "SEND" else if (isThinking) "…" else "TALK", fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
        }
        item {
            Spacer(Modifier.height(8.dp))
            Text(
                text = replyText,
                color = Color(0xFFFFF5E6),
                fontSize = 12.sp,
                textAlign = TextAlign.Center
            )
        }
        if (lastTtsB64 != null) {
            item {
                Spacer(Modifier.height(6.dp))
                CompactChip(
                    onClick = { playBase64Audio(ctx, lastTtsB64!!) },
                    label = { Text("▶ Replay", fontSize = 11.sp) }
                )
            }
        }
        item {
            Spacer(Modifier.height(8.dp))
            CompactChip(
                onClick = onBack,
                label = { Text("Back", fontSize = 11.sp) },
                colors = ChipDefaults.secondaryChipColors()
            )
        }
    }
}

@Composable
private fun RecentNotesScreen(api: MedhaApiClient, onBack: () -> Unit) {
    var notes by remember { mutableStateOf<List<VoiceNoteSummary>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<VoiceNoteSummary?>(null) }

    LaunchedEffect(Unit) {
        try {
            notes = withContext(Dispatchers.IO) { api.listNotes(limit = 15) }
        } catch (e: Exception) {
            error = e.message
        } finally {
            loading = false
        }
    }

    if (selected != null) {
        val n = selected!!
        ScalingLazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 22.dp)
        ) {
            item { Text(n.title, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp) }
            item { Text("${n.category} · ${Formatters.mmSs(n.durationSec)}", color = Color(0xFFFFB800), fontSize = 11.sp) }
            item { Spacer(Modifier.height(6.dp)); Text(n.summary.ifBlank { n.polishedText }, color = Color(0xFFFFF1DB), fontSize = 12.sp) }
            item { Spacer(Modifier.height(8.dp)); CompactChip(onClick = { selected = null }, label = { Text("Back") }) }
        }
        return
    }

    ScalingLazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 22.dp)
    ) {
        item { Text("Recent Notes", color = Color(0xFFFFB800), fontWeight = FontWeight.Bold, fontSize = 14.sp) }
        if (loading) {
            item { Text("Loading…", color = Color.Gray, fontSize = 12.sp) }
        } else if (error != null) {
            item { Text("Err: $error", color = Color(0xFFFF5A70), fontSize = 11.sp) }
        } else if (notes.isEmpty()) {
            item { Text("No notes yet.", color = Color.Gray, fontSize = 12.sp) }
        } else {
            items(notes) { n ->
                Chip(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    onClick = { selected = n },
                    label = { Text(n.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp) },
                    secondaryLabel = { Text("${n.category} · ${Formatters.mmSs(n.durationSec)}", fontSize = 10.sp) },
                    colors = ChipDefaults.secondaryChipColors()
                )
            }
        }
        item {
            Spacer(Modifier.height(6.dp))
            CompactChip(onClick = onBack, label = { Text("Back") }, colors = ChipDefaults.secondaryChipColors())
        }
    }
}

@Composable
private fun PairingScreen(
    prefs: MedhaPrefs,
    api: MedhaApiClient,
    onPaired: () -> Unit,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf("") }
    var status by remember { mutableStateOf(if (prefs.isPaired) "Paired ✓ (${prefs.deviceName})" else "Enter 6-digit code") }
    var busy by remember { mutableStateOf(false) }

    fun submit() {
        if (code.length != 6 || busy) return
        busy = true
        status = "Pairing…"
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    api.exchangePairingCode(code, "Galaxy Watch Ultra", "wearos")
                }
                status = "Paired!"
                onPaired()
            } catch (e: Exception) {
                status = e.message ?: "Pairing failed"
                code = ""
            } finally {
                busy = false
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = code.padEnd(6, '•'),
            color = Color.White,
            fontSize = 18.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 2.5.sp
        )
        Text(status, color = Color(0xFFFFB800), fontSize = 9.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(4.dp))

        val rows = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("⌫", "0", "✓"))
        rows.forEach { r ->
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.padding(vertical = 1.5.dp)) {
                r.forEach { key ->
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(width = 36.dp, height = 24.dp)
                            .clip(RoundedCornerShape(7.dp))
                            .background(if (key == "✓") Color(0xFF00B871) else Color(0xFF1F1914))
                            .border(0.5.dp, Color(0x44FFB800), RoundedCornerShape(7.dp))
                            .clickable {
                                when (key) {
                                    "⌫" -> if (code.isNotEmpty()) code = code.dropLast(1)
                                    "✓" -> submit()
                                    else -> if (code.length < 6) code += key
                                }
                            }
                    ) {
                        Text(key, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
        if (prefs.isPaired) {
            Spacer(Modifier.height(4.dp))
            Text("Cancel", color = Color(0xFFA89984), fontSize = 10.sp, modifier = Modifier.clickable { onBack() })
        }
    }
}

private fun vibrate(ctx: android.content.Context, ms: Long) {
    try {
        val v = ctx.getSystemService(Vibrator::class.java)
        v?.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
    } catch (_: Exception) {}
}

private fun playBase64Audio(ctx: android.content.Context, b64: String) {
    try {
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        val tmp = File(ctx.cacheDir, "hermes_reply.mp3")
        tmp.writeBytes(bytes)
        val mp = MediaPlayer().apply {
            setDataSource(tmp.absolutePath)
            setOnCompletionListener { it.release() }
            prepare()
            start()
        }
        mp.isLooping = false
    } catch (_: Exception) {}
}
