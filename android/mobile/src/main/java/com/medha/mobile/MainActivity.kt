package com.medha.mobile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.medha.shared.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val VisperInk = Color(0xFF231B16)
private val VisperTeal = Color(0xFF0F9D68) // Luminous Emerald (no blue/teal)
private val VisperPurple = Color(0xFFE07A16) // Electric Amber-Gold (no purple)
private val VisperPink = Color(0xFFE5484D) // Sunset Coral-Crimson
private val VisperBgBrush = Brush.verticalGradient(
    listOf(Color(0xFFFFFDF9), Color(0xFFFDF2E6), Color(0xFFFBEAE6))
)

private enum class MobileTab(val label: String) {
    RECORD("Record"),
    TIMELINE("Timeline"),
    HERMES("Hermes"),
    WATCH("Watch")
}

class MainActivity : ComponentActivity() {
    private val pairedSignal = mutableStateOf(false)

    private fun handleAuthIntent(intent: Intent?, prefs: MedhaPrefs) {
        val data = intent?.data ?: return
        if (data.scheme == "medha" && data.host == "auth") {
            val token = data.getQueryParameter("token")
            if (!token.isNullOrBlank()) {
                prefs.deviceToken = token
                data.getQueryParameter("name")?.takeIf { it.isNotBlank() }?.let { prefs.deviceName = it }
                data.getQueryParameter("server")?.takeIf { it.isNotBlank() }?.let { prefs.serverUrl = it }
                pairedSignal.value = true
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAuthIntent(intent, MedhaPrefs(this))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val initialPrefs = MedhaPrefs(this)
        handleAuthIntent(intent, initialPrefs)
        pairedSignal.value = initialPrefs.isPaired

        setContent {
            val ctx = LocalContext.current
            val prefs = remember { MedhaPrefs(ctx) }
            val api = remember { MedhaApiClient(prefs) }
            var tab by remember { mutableStateOf(MobileTab.RECORD) }
            val isPaired by pairedSignal

            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = VisperPurple,
                    secondary = VisperTeal,
                    tertiary = VisperPink,
                    background = Color(0xFFFDF2E6),
                    surface = Color(0xE6FFFDF9),
                    onPrimary = Color.White,
                    onBackground = VisperInk,
                    onSurface = VisperInk
                )
            ) {
                Scaffold(
                    containerColor = Color.Transparent,
                    bottomBar = {
                        if (isPaired) {
                            NavigationBar(containerColor = Color(0xF0FFFDF9)) {
                                MobileTab.entries.forEach { t ->
                                    NavigationBarItem(
                                        selected = tab == t,
                                        onClick = { tab = t },
                                        icon = { Text(tabGlyph(t), fontSize = 18.sp) },
                                        label = { Text(t.label, fontSize = 11.sp, fontWeight = FontWeight.SemiBold) }
                                    )
                                }
                            }
                        }
                    }
                ) { padding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(VisperBgBrush)
                            .padding(padding)
                    ) {
                        if (!isPaired) {
                            MobilePairingScreen(prefs, api) { pairedSignal.value = true }
                        } else {
                            when (tab) {
                                MobileTab.RECORD -> MobileRecordScreen(api)
                                MobileTab.TIMELINE -> MobileTimelineScreen(prefs, api)
                                MobileTab.HERMES -> MobileHermesScreen(api)
                                MobileTab.WATCH -> MobileWatchSettingsScreen(prefs, api) { pairedSignal.value = false }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun tabGlyph(t: MobileTab): String = when (t) {
    MobileTab.RECORD -> "🎙"
    MobileTab.TIMELINE -> "🗓"
    MobileTab.HERMES -> "🧠"
    MobileTab.WATCH -> "⌚"
}

@Composable
private fun MobilePairingScreen(prefs: MedhaPrefs, api: MedhaApiClient, onPaired: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var server by remember { mutableStateOf(prefs.serverUrl) }
    var code by remember { mutableStateOf("") }
    var showBackupCode by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxSize().padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Image(
            painter = painterResource(id = R.drawable.medha_icon),
            contentDescription = "Medhā",
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(104.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(Color.Black)
                .border(2.dp, Color(0xFFFFB800), RoundedCornerShape(28.dp))
        )
        Spacer(Modifier.height(16.dp))
        Text("Medhā", fontSize = 38.sp, fontWeight = FontWeight.ExtraBold, color = VisperInk)
        Text("Voice Memory · Galaxy Watch · Hermes", fontSize = 14.sp, color = VisperInk.copy(alpha = 0.7f))
        Spacer(Modifier.height(28.dp))

        // Primary: Sign in with Google (reuses browser Google session & deep-links straight back)
        Button(
            onClick = {
                prefs.serverUrl = server
                val authUrl = "${server.trim().trimEnd('/')}/?mobile_auth=1"
                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)))
            },
            modifier = Modifier.fillMaxWidth().height(54.dp),
            shape = RoundedCornerShape(99.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = VisperInk),
            elevation = ButtonDefaults.buttonElevation(defaultElevation = 3.dp)
        ) {
            Text("Sign in with Google", fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }

        Spacer(Modifier.height(14.dp))
        TextButton(onClick = { showBackupCode = !showBackupCode }) {
            Text(
                if (showBackupCode) "Hide 6-digit pairing code" else "Backup: Pair with 6-digit code",
                fontSize = 13.sp,
                color = VisperInk.copy(alpha = 0.75f)
            )
        }

        if (showBackupCode) {
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = server, onValueChange = { server = it },
                label = { Text("Server URL") }, singleLine = true, modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = code, onValueChange = { if (it.length <= 6) code = it.filter(Char::isDigit) },
                label = { Text("6-digit Pairing Code") }, singleLine = true, modifier = Modifier.fillMaxWidth()
            )
            error?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, color = Color(0xFFCC4460), fontSize = 13.sp)
            }
            Spacer(Modifier.height(14.dp))
            Button(
                onClick = {
                    busy = true; error = null
                    prefs.serverUrl = server
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                api.exchangePairingCode(code, "Android Phone", "android")
                            }
                            onPaired()
                        } catch (e: Exception) {
                            error = e.message
                        } finally { busy = false }
                    }
                },
                enabled = code.length == 6 && !busy,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(99.dp)
            ) {
                Text(if (busy) "Pairing…" else "Connect with Code")
            }
        }
    }
}

@Composable
private fun MobileRecordScreen(api: MedhaApiClient) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by RecordingForegroundService.state.collectAsState()
    var mode by remember { mutableStateOf(RecordingMode.NOTE) }
    var quickTitle by remember { mutableStateOf("") }
    var quickText by remember { mutableStateOf("") }
    var quickStatus by remember { mutableStateOf<String?>(null) }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted[Manifest.permission.RECORD_AUDIO] == true) {
            RecordingForegroundService.start(ctx, "android", mode)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xD9FFFFFF)),
                shape = RoundedCornerShape(26.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.voice_orb),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(width = 112.dp, height = 84.dp)
                            .clip(RoundedCornerShape(18.dp))
                    )
                    Spacer(Modifier.height(10.dp))
                    Text("Long-Form Voice Recorder", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = VisperInk)
                    Text("Max 1 hour · Background WAV chunks · Auto-synced", fontSize = 12.sp, color = VisperInk.copy(alpha = 0.65f))
                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        RecordingMode.entries.forEach { m ->
                            FilterChip(
                                selected = mode == m,
                                onClick = { if (!state.isRecording) mode = m },
                                label = { Text(m.label, fontSize = 12.sp) }
                            )
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(124.dp)
                            .clip(CircleShape)
                            .background(
                                if (state.isRecording) Brush.linearGradient(listOf(Color(0xFFDC4E6B), VisperPink))
                                else Brush.linearGradient(listOf(VisperTeal, VisperPurple, VisperPink))
                            )
                            .clickable {
                                if (state.isRecording) {
                                    RecordingForegroundService.stop(ctx)
                                } else {
                                    val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        needed.add(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                    if (needed.all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }) {
                                        RecordingForegroundService.start(ctx, "android", mode)
                                    } else {
                                        permLauncher.launch(needed.toTypedArray())
                                    }
                                }
                            }
                    ) {
                        Text(if (state.isRecording) "STOP" else "RECORD", color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 16.sp)
                    }
                    Spacer(Modifier.height(12.dp))
                    Text("${Formatters.mmSs(state.elapsedSec)} / 60:00", fontSize = 26.sp, fontWeight = FontWeight.ExtraBold, color = VisperInk)
                    Text(
                        "${state.statusText} · Chunks: ${state.chunksUploaded}/${state.chunksCreated} · Pins: ${state.bookmarksCount}",
                        fontSize = 12.sp,
                        color = VisperInk.copy(alpha = 0.65f)
                    )
                    if (state.isRecording) {
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(onClick = { RecordingForegroundService.togglePause(ctx) }) {
                                Text(if (state.isPaused) "Resume" else "Pause")
                            }
                            Button(onClick = { RecordingForegroundService.bookmark(ctx, "Highlight") }) {
                                Text("★ Pin Moment")
                            }
                        }
                    }
                }
            }
        }
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xD9FFFFFF)),
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Quick Note", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = VisperInk)
                    OutlinedTextField(value = quickTitle, onValueChange = { quickTitle = it }, label = { Text("Title (optional)") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                    OutlinedTextField(value = quickText, onValueChange = { quickText = it }, label = { Text("What's on your mind?") }, modifier = Modifier.fillMaxWidth().height(110.dp))
                    quickStatus?.let { Text(it, fontSize = 12.sp, color = VisperPurple) }
                    Button(
                        onClick = {
                            if (quickText.isBlank()) return@Button
                            quickStatus = "Saving & categorizing with Venice AI…"
                            scope.launch {
                                try {
                                    val saved = withContext(Dispatchers.IO) { api.createTextNote(quickTitle, quickText, true) }
                                    quickTitle = ""; quickText = ""
                                    quickStatus = "Saved: ${saved.title}"
                                } catch (e: Exception) {
                                    quickStatus = "Error: ${e.message}"
                                }
                            }
                        },
                        shape = RoundedCornerShape(99.dp)
                    ) { Text("Save Note") }
                }
            }
        }
    }
}

@Composable
private fun MobileTimelineScreen(prefs: MedhaPrefs, api: MedhaApiClient) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var notes by remember { mutableStateOf<List<VoiceNoteSummary>>(emptyList()) }
    var category by remember { mutableStateOf("All") }
    var selected by remember { mutableStateOf<VoiceNoteSummary?>(null) }
    var loading by remember { mutableStateOf(true) }
    var mediaPlayer by remember { mutableStateOf<MediaPlayer?>(null) }

    fun refresh() {
        loading = true
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { api.listNotes(category = category) } }
                .onSuccess { notes = it }
            loading = false
        }
    }
    LaunchedEffect(category) { refresh() }
    DisposableEffect(Unit) { onDispose { mediaPlayer?.release() } }

    if (selected != null) {
        val n = selected!!
        LazyColumn(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                TextButton(onClick = { mediaPlayer?.release(); mediaPlayer = null; selected = null }) { Text("← Back to Timeline") }
                Text(n.title, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, color = VisperInk)
                Text("${n.category} · ${n.source} · ${Formatters.mmSs(n.durationSec)}", color = VisperPurple, fontSize = 13.sp)
            }
            if (n.hasAudio) {
                item {
                    Button(onClick = {
                        mediaPlayer?.release()
                        val url = "${prefs.serverUrl.trimEnd('/')}/api/notes/${n.id}/audio"
                        val mp = MediaPlayer().apply {
                            setDataSource(
                                ctx,
                                Uri.parse(url),
                                mapOf("Authorization" to "Bearer ${prefs.deviceToken}")
                            )
                            prepareAsync()
                            setOnPreparedListener { it.start() }
                        }
                        mediaPlayer = mp
                    }) { Text("▶ Play Recording") }
                }
            }
            if (n.summary.isNotBlank()) {
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xCCFEF3DC))) {
                        Text(n.summary, modifier = Modifier.padding(14.dp), color = VisperInk)
                    }
                }
            }
            item {
                Card(colors = CardDefaults.cardColors(containerColor = Color(0xE6FFFFFF))) {
                    Text(n.polishedText.ifBlank { n.rawTranscript }, modifier = Modifier.padding(14.dp), color = VisperInk)
                }
            }
            if (n.actionItems.isNotEmpty()) {
                item { Text("Action Items", fontWeight = FontWeight.Bold, color = VisperInk) }
                items(n.actionItems) { item ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = item.completed,
                            onCheckedChange = { checked ->
                                scope.launch {
                                    withContext(Dispatchers.IO) { api.toggleActionItem(item.id, checked) }
                                    selected = withContext(Dispatchers.IO) { api.getNoteDetail(n.id) }
                                }
                            }
                        )
                        Text(item.text, color = VisperInk)
                    }
                }
            }
        }
        return
    }

    Column(modifier = Modifier.fillMaxSize().padding(14.dp)) {
        val cats = listOf("All", "Meeting", "Idea", "Journal", "Task", "Research", "Personal")
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(cats) { c ->
                FilterChip(selected = category == c, onClick = { category = c }, label = { Text(c, fontSize = 12.sp) })
            }
        }
        Spacer(Modifier.height(10.dp))
        if (loading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(notes) { n ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xD9FFFFFF)),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth().clickable {
                        scope.launch {
                            selected = runCatching { withContext(Dispatchers.IO) { api.getNoteDetail(n.id) } }.getOrDefault(n)
                        }
                    }
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("${n.source} · ${Formatters.mmSs(n.durationSec)}", fontSize = 11.sp, color = VisperInk.copy(alpha = 0.6f))
                            Text(n.category, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = VisperPurple)
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(n.title, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = VisperInk)
                        Text(n.summary.ifBlank { n.polishedText.take(140) }, fontSize = 13.sp, color = VisperInk.copy(alpha = 0.75f))
                    }
                }
            }
        }
    }
}

@Composable
private fun MobileHermesScreen(api: MedhaApiClient) {
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    var threadId by remember { mutableStateOf<String?>(null) }
    var messages by remember { mutableStateOf(listOf("Hermes" to "Hey Vivek — I'm connected to all 31 Venice tools, your voice memory, and Telegram. Ask anything!")) }
    var busy by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize().padding(14.dp)) {
        LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(messages) { (role, text) ->
                val isUser = role == "You"
                Row(Modifier.fillMaxWidth(), horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start) {
                    Surface(
                        color = if (isUser) VisperPurple else Color(0xE6FFFFFF),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Text(
                            text = text,
                            color = if (isUser) Color.White else VisperInk,
                            modifier = Modifier.padding(12.dp).widthIn(max = 290.dp),
                            fontSize = 14.sp
                        )
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = input, onValueChange = { input = it },
                placeholder = { Text("Message Hermes…") },
                modifier = Modifier.weight(1f), singleLine = true
            )
            Button(
                enabled = !busy && input.isNotBlank(),
                onClick = {
                    val prompt = input.trim(); input = ""
                    messages = messages + ("You" to prompt)
                    busy = true
                    scope.launch {
                        try {
                            val r = withContext(Dispatchers.IO) { api.sendAgentMessage(prompt, threadId, "android") }
                            threadId = r.threadId
                            val suffix = if (r.toolNames.isNotEmpty()) "\n\n[tools: ${r.toolNames.joinToString(", ")}]" else ""
                            messages = messages + ("Hermes" to (r.reply + suffix))
                        } catch (e: Exception) {
                            messages = messages + ("Hermes" to "Error: ${e.message}")
                        } finally { busy = false }
                    }
                }
            ) { Text(if (busy) "…" else "Send") }
        }
    }
}

@Composable
private fun MobileWatchSettingsScreen(prefs: MedhaPrefs, api: MedhaApiClient, onUnpair: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var pairCode by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }

    Column(modifier = Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card(colors = CardDefaults.cardColors(containerColor = Color(0xD9FFFFFF)), shape = RoundedCornerShape(22.dp)) {
            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Pair Galaxy Watch Ultra", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = VisperInk)
                Text("Tap below to generate a 6-digit code and enter it on your watch app.", fontSize = 13.sp, color = VisperInk.copy(alpha = 0.7f))
                pairCode?.let {
                    Text(it, fontSize = 36.sp, fontWeight = FontWeight.ExtraBold, color = VisperPurple, letterSpacing = 6.sp)
                }
                status?.let { Text(it, fontSize = 12.sp, color = VisperTeal) }
                Button(onClick = {
                    scope.launch {
                        runCatching { withContext(Dispatchers.IO) { api.createPairingCode("wearos") } }
                            .onSuccess { pairCode = it; status = "Code expires in 15 min." }
                            .onFailure { status = "Error: ${it.message}" }
                    }
                }) { Text("Generate Watch Pairing Code") }
            }
        }
        Card(colors = CardDefaults.cardColors(containerColor = Color(0xD9FFFFFF)), shape = RoundedCornerShape(22.dp)) {
            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Connection", fontWeight = FontWeight.Bold, color = VisperInk)
                Text("Server: ${prefs.serverUrl}", fontSize = 13.sp, color = VisperInk)
                Text("Device: ${prefs.deviceName}", fontSize = 13.sp, color = VisperInk)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(prefs.serverUrl)))
                    }) { Text("Open Web App") }
                    TextButton(onClick = { prefs.clearPairing(); onUnpair() }) { Text("Unpair", color = Color(0xFFCC4460)) }
                }
            }
        }
    }
}
