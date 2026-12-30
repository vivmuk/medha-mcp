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
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.medha.shared.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.sin

// ── Medhā Design Tokens: Carbon & Neon Jade (Zero Purple / Zero Blue) ──────────────────────────
private val CarbonBg = Color(0xFF0C0D0C)
private val CarbonSurface = Color(0xFF141614)
private val CarbonCard = Color(0xF0171A17)
private val CarbonInput = Color(0xFF1D211D)
private val Obsidian = Color(0xFF090A09)
private val InkPrimary = Color(0xFFF3F1EC)
private val Sand = Color(0xFFE8D9C0)
private val SandSoft = Color(0x1FE8D9C0)
private val InkMuted = Color(0xFF949A90)
private val Jade = Color(0xFF22C55E)
private val JadeBright = Color(0xFF4ADE80)
private val JadeDeep = Color(0xFF16A34A)
private val JadeSoft = Color(0x2422C55E)
private val SignalRed = Color(0xFFEF4444)
private val SignalRedSoft = Color(0x24EF4444)
private val HairlineJade = Color(0x3D22C55E)
private val HairlineSand = Color(0x2AE8D9C0)
private val HairlineSoft = Color(0x1CF3F1EC)

private val CanvasBgBrush = Brush.verticalGradient(
    listOf(Color(0xFF0B0C0B), Color(0xFF111311), Color(0xFF0D0F0D))
)
private val BrandAccentBrush = Brush.linearGradient(
    listOf(Jade, JadeDeep)
)
private val RecordingBrush = Brush.linearGradient(
    listOf(Color(0xFFDC2626), SignalRed)
)

private enum class MobileTab(val label: String) {
    RECORD("Record"),
    TIMELINE("Timeline"),
    HERMES("Hermes"),
    WATCH("Watch")
}

private data class ChatMsg(
    val isUser: Boolean,
    val text: String,
    val tools: List<String> = emptyList(),
    val model: String? = null
)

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
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val initialPrefs = MedhaPrefs(this)
        handleAuthIntent(intent, initialPrefs)
        pairedSignal.value = initialPrefs.isPaired

        setContent {
            val ctx = LocalContext.current
            val prefs = remember { MedhaPrefs(ctx) }
            val api = remember { MedhaApiClient(prefs) }
            var tab by remember { mutableStateOf(MobileTab.RECORD) }
            val isPaired by pairedSignal
            val density = LocalDensity.current
            val imeVisible = WindowInsets.ime.getBottom(density) > 0

            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Jade,
                    secondary = Sand,
                    tertiary = SignalRed,
                    background = CarbonBg,
                    surface = CarbonSurface,
                    surfaceVariant = CarbonInput,
                    onPrimary = Obsidian,
                    onSecondary = Obsidian,
                    onBackground = InkPrimary,
                    onSurface = InkPrimary,
                    outline = HairlineSand
                )
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(CanvasBgBrush)
                ) {
                    // Subtle Carbon & Neon Jade ambient radial glow
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(Color(0x2222C55E), Color.Transparent),
                                center = Offset(size.width * 0.14f, size.height * 0.08f),
                                radius = size.width * 0.72f
                            ),
                            center = Offset(size.width * 0.14f, size.height * 0.08f),
                            radius = size.width * 0.72f
                        )
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(Color(0x16E8D9C0), Color.Transparent),
                                center = Offset(size.width * 0.90f, size.height * 0.22f),
                                radius = size.width * 0.62f
                            ),
                            center = Offset(size.width * 0.90f, size.height * 0.22f),
                            radius = size.width * 0.62f
                        )
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(Color(0x1622C55E), Color.Transparent),
                                center = Offset(size.width * 0.50f, size.height * 0.94f),
                                radius = size.width * 0.68f
                            ),
                            center = Offset(size.width * 0.50f, size.height * 0.94f),
                            radius = size.width * 0.68f
                        )
                    }

                    if (!isPaired) {
                        MobilePairingScreen(prefs, api) { pairedSignal.value = true }
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .statusBarsPadding()
                                .imePadding()
                        ) {
                            EditorialTopBar(activeTab = tab)
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                            ) {
                                when (tab) {
                                    MobileTab.RECORD -> MobileRecordScreen(api, imeVisible)
                                    MobileTab.TIMELINE -> MobileTimelineScreen(prefs, api, imeVisible)
                                    MobileTab.HERMES -> MobileHermesScreen(api, imeVisible)
                                    MobileTab.WATCH -> MobileWatchSettingsScreen(prefs, api) {
                                        pairedSignal.value = false
                                    }
                                }
                            }
                        }

                        // Hide floating bottom dock while soft keyboard is open so input is never hidden
                        if (!imeVisible) {
                            FloatingBottomDock(
                                activeTab = tab,
                                onSelect = { tab = it },
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .navigationBarsPadding()
                                    .padding(horizontal = 18.dp, vertical = 12.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

// ── Top Editorial Brand Masthead ───────────────────────────────────────────────────────────────
@Composable
private fun EditorialTopBar(activeTab: MobileTab) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Image(
                painter = painterResource(id = R.drawable.medha_icon),
                contentDescription = "Medhā",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(Color.Black)
                    .border(1.dp, HairlineJade, RoundedCornerShape(11.dp))
            )
            Column {
                Text(
                    text = "MEDHĀ",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 1.6.sp,
                    color = InkPrimary
                )
                Text(
                    text = when (activeTab) {
                        MobileTab.RECORD -> "STUDIO · VOICE MEMORY"
                        MobileTab.TIMELINE -> "EDITORIAL · TIMELINE"
                        MobileTab.HERMES -> "HERMES · 31 VENICE TOOLS"
                        MobileTab.WATCH -> "GALAXY WATCH ULTRA"
                    },
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 1.1.sp,
                    color = InkMuted
                )
            }
        }
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(99.dp))
                .background(JadeSoft)
                .border(0.75.dp, HairlineJade, RoundedCornerShape(99.dp))
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(Jade))
            Text("LIVE", fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = JadeBright)
        }
    }
}

// ── Floating Carbon Pill Bottom Dock with Bespoke Vector Glyphs ────────────────────────────────
@Composable
private fun FloatingBottomDock(
    activeTab: MobileTab,
    onSelect: (MobileTab) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .shadow(16.dp, RoundedCornerShape(99.dp), ambientColor = Color(0x88000000), spotColor = Color(0x88000000))
            .clip(RoundedCornerShape(99.dp))
            .background(Color(0xF5161916))
            .border(1.dp, HairlineJade, RoundedCornerShape(99.dp))
            .padding(horizontal = 6.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        MobileTab.entries.forEach { t ->
            val selected = t == activeTab
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(99.dp))
                    .then(
                        if (selected) Modifier.background(BrandAccentBrush)
                        else Modifier.background(Color.Transparent)
                    )
                    .clickable { onSelect(t) }
                    .padding(vertical = 9.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    TabVectorIcon(tab = t, tint = if (selected) Obsidian else Sand)
                    Text(
                        text = t.label,
                        fontSize = 11.5.sp,
                        fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.SemiBold,
                        color = if (selected) Obsidian else Sand,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun TabVectorIcon(tab: MobileTab, tint: Color) {
    Canvas(modifier = Modifier.size(15.dp)) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = 1.7.dp.toPx(), cap = StrokeCap.Round)
        when (tab) {
            MobileTab.RECORD -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.32f, h * 0.1f),
                    size = Size(w * 0.36f, h * 0.52f),
                    cornerRadius = CornerRadius(w * 0.18f, w * 0.18f),
                    style = stroke
                )
                drawArc(
                    color = tint,
                    startAngle = 15f,
                    sweepAngle = 150f,
                    useCenter = false,
                    topLeft = Offset(w * 0.16f, h * 0.34f),
                    size = Size(w * 0.68f, h * 0.44f),
                    style = stroke
                )
                drawLine(tint, Offset(w * 0.5f, h * 0.78f), Offset(w * 0.5f, h * 0.94f), strokeWidth = 1.7.dp.toPx(), cap = StrokeCap.Round)
            }
            MobileTab.TIMELINE -> {
                drawLine(tint, Offset(w * 0.14f, h * 0.24f), Offset(w * 0.86f, h * 0.24f), strokeWidth = 1.7.dp.toPx(), cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.14f, h * 0.52f), Offset(w * 0.70f, h * 0.52f), strokeWidth = 1.7.dp.toPx(), cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.14f, h * 0.80f), Offset(w * 0.54f, h * 0.80f), strokeWidth = 1.7.dp.toPx(), cap = StrokeCap.Round)
            }
            MobileTab.HERMES -> {
                val cx = w / 2f; val cy = h / 2f
                drawLine(tint, Offset(cx, h * 0.08f), Offset(cx, h * 0.92f), strokeWidth = 1.7.dp.toPx(), cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.08f, cy), Offset(w * 0.92f, cy), strokeWidth = 1.7.dp.toPx(), cap = StrokeCap.Round)
                drawCircle(tint, radius = w * 0.16f, center = Offset(cx, cy))
            }
            MobileTab.WATCH -> {
                drawCircle(tint, radius = w * 0.32f, center = Offset(w * 0.5f, h * 0.5f), style = stroke)
                drawLine(tint, Offset(w * 0.38f, h * 0.08f), Offset(w * 0.62f, h * 0.08f), strokeWidth = 1.7.dp.toPx(), cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.38f, h * 0.92f), Offset(w * 0.62f, h * 0.92f), strokeWidth = 1.7.dp.toPx(), cap = StrokeCap.Round)
            }
        }
    }
}

// ── Reusable Carbon Glass Card Wrapper ─────────────────────────────────────────────────────────
@Composable
private fun EditorialCard(
    modifier: Modifier = Modifier,
    containerColor: Color = CarbonCard,
    borderColor: Color = HairlineSand,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .shadow(10.dp, RoundedCornerShape(24.dp), ambientColor = Color(0x55000000), spotColor = Color(0x55000000))
            .clip(RoundedCornerShape(24.dp))
            .background(containerColor)
            .border(1.dp, borderColor, RoundedCornerShape(24.dp))
            .padding(20.dp),
        content = content
    )
}

@Composable
private fun SectionKicker(text: String) {
    Text(
        text = text.uppercase(),
        fontSize = 10.5.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = FontFamily.Monospace,
        letterSpacing = 1.4.sp,
        color = JadeBright
    )
}

// ── Screen 0: Carbon & Neon Jade Sign-In & Pairing ─────────────────────────────────────────────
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
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        EditorialCard(
            modifier = Modifier.fillMaxWidth(),
            borderColor = HairlineJade
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Image(
                    painter = painterResource(id = R.drawable.medha_icon),
                    contentDescription = "Medhā",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(92.dp)
                        .clip(RoundedCornerShape(26.dp))
                        .background(Color.Black)
                        .border(2.dp, Jade, RoundedCornerShape(26.dp))
                )
                Spacer(Modifier.height(16.dp))
                SectionKicker("PERSONAL VOICE MEMORY")
                Spacer(Modifier.height(4.dp))
                Text("Medhā", fontSize = 34.sp, fontWeight = FontWeight.ExtraBold, color = InkPrimary, letterSpacing = (-0.5).sp)
                Text(
                    "1-Hour Voice Recorder · Galaxy Watch Ultra · Hermes AI",
                    fontSize = 13.sp,
                    color = Sand.copy(alpha = 0.78f),
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(22.dp))

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .clip(RoundedCornerShape(99.dp))
                        .background(BrandAccentBrush)
                        .clickable {
                            prefs.serverUrl = server
                            val authUrl = "${server.trim().trimEnd('/')}/?mobile_auth=1"
                            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)))
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text("Sign in with Google", fontSize = 15.5.sp, fontWeight = FontWeight.ExtraBold, color = Obsidian)
                }

                Spacer(Modifier.height(12.dp))
                TextButton(onClick = { showBackupCode = !showBackupCode }) {
                    Text(
                        if (showBackupCode) "Hide 6-digit pairing code" else "Backup: Pair with 6-digit code",
                        fontSize = 12.5.sp,
                        color = Sand
                    )
                }

                if (showBackupCode) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = server,
                        onValueChange = { server = it },
                        label = { Text("Server URL") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = code,
                        onValueChange = { if (it.length <= 6) code = it.filter(Char::isDigit) },
                        label = { Text("6-digit Pairing Code") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    error?.let {
                        Spacer(Modifier.height(6.dp))
                        Text(it, color = SignalRed, fontSize = 12.5.sp)
                    }
                    Spacer(Modifier.height(12.dp))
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
                        shape = RoundedCornerShape(99.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Sand, contentColor = Obsidian)
                    ) {
                        Text(if (busy) "Pairing…" else "Connect with Code", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

// ── Screen 1: Record Studio (Animated Jade Waveform + Tactile Orb + Quick Note) ────────────────
@Composable
private fun MobileRecordScreen(api: MedhaApiClient, imeVisible: Boolean) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by RecordingForegroundService.state.collectAsState()
    var mode by remember { mutableStateOf(RecordingMode.NOTE) }
    var quickTitle by remember { mutableStateOf("") }
    var quickText by remember { mutableStateOf("") }
    var quickStatus by remember { mutableStateOf<String?>(null) }

    val pulseTransition = rememberInfiniteTransition(label = "orbPulse")
    val pulseScale by pulseTransition.animateFloat(
        initialValue = 0.94f,
        targetValue = 1.12f,
        animationSpec = infiniteRepeatable(
            animation = tween(1100, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )
    val wavePhase by pulseTransition.animateFloat(
        initialValue = 0f,
        targetValue = 6.28318f,
        animationSpec = infiniteRepeatable(
            animation = tween(1600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "wavePhase"
    )

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted[Manifest.permission.RECORD_AUDIO] == true) {
            RecordingForegroundService.start(ctx, "android", mode)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = if (imeVisible) 18.dp else 104.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            EditorialCard(borderColor = HairlineJade) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            SectionKicker("LONG-FORM STUDIO")
                            Text("Voice Capture", fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, color = InkPrimary)
                        }
                        Image(
                            painter = painterResource(id = R.drawable.voice_orb),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(width = 62.dp, height = 46.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .border(1.dp, HairlineJade, RoundedCornerShape(14.dp))
                        )
                    }

                    Spacer(Modifier.height(14.dp))

                    // Custom pill mode selector
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(99.dp))
                            .background(Obsidian)
                            .border(0.75.dp, HairlineSoft, RoundedCornerShape(99.dp))
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        RecordingMode.entries.forEach { m ->
                            val sel = mode == m
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(99.dp))
                                    .then(if (sel) Modifier.background(Jade) else Modifier)
                                    .clickable(enabled = !state.isRecording) { mode = m }
                                    .padding(vertical = 7.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = m.label,
                                    fontSize = 12.sp,
                                    fontWeight = if (sel) FontWeight.ExtraBold else FontWeight.Medium,
                                    color = if (sel) Obsidian else Sand
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(22.dp))

                    // Hero Record / Stop Orb
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(152.dp)) {
                        if (state.isRecording) {
                            Box(
                                modifier = Modifier
                                    .size((126f * pulseScale + state.amplitude * 18f).dp)
                                    .clip(CircleShape)
                                    .background(Color(0x33EF4444))
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(134.dp)
                                    .clip(CircleShape)
                                    .background(Color(0x2222C55E))
                            )
                        }
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(116.dp)
                                .shadow(18.dp, CircleShape, ambientColor = Color(0x6622C55E), spotColor = Color(0x6622C55E))
                                .clip(CircleShape)
                                .background(if (state.isRecording) RecordingBrush else BrandAccentBrush)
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
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = if (state.isRecording) "STOP" else "REC",
                                    color = if (state.isRecording) Color.White else Obsidian,
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 20.sp,
                                    letterSpacing = 2.sp
                                )
                                Text(
                                    text = if (state.isRecording) "TAP TO SAVE" else "UP TO 60M",
                                    color = if (state.isRecording) Color(0xEEFFFFFF) else Color(0xCC090A09),
                                    fontSize = 9.sp,
                                    fontFamily = FontFamily.Monospace,
                                    letterSpacing = 1.sp
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(14.dp))

                    // Live 24-bar audio waveform visualizer
                    Canvas(modifier = Modifier.fillMaxWidth(0.84f).height(30.dp)) {
                        val barCount = 24
                        val barW = size.width / (barCount * 1.8f)
                        val gap = (size.width - barCount * barW) / (barCount - 1)
                        val midY = size.height / 2f
                        for (i in 0 until barCount) {
                            val centerFactor = 1f - abs((i - barCount / 2f) / (barCount / 2f)) * 0.55f
                            val hFrac = if (state.isRecording && !state.isPaused) {
                                (0.22f + (state.amplitude * 0.78f + 0.18f) * abs(sin(wavePhase + i * 0.55f).toFloat()) * centerFactor)
                                    .coerceIn(0.14f, 1f)
                            } else {
                                0.16f * centerFactor
                            }
                            val barH = size.height * hFrac
                            val x = i * (barW + gap)
                            drawRoundRect(
                                brush = if (state.isRecording) RecordingBrush else Brush.verticalGradient(listOf(JadeBright, Sand)),
                                topLeft = Offset(x, midY - barH / 2f),
                                size = Size(barW, barH),
                                cornerRadius = CornerRadius(barW / 2f, barW / 2f),
                                alpha = if (state.isRecording) 0.94f else 0.42f
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "${Formatters.mmSs(state.elapsedSec)} / 60:00",
                        fontSize = 30.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFamily = FontFamily.Monospace,
                        color = InkPrimary
                    )
                    Text(
                        text = if (state.isRecording) {
                            "${state.statusText} · Chunks ${state.chunksUploaded}/${state.chunksCreated} · ★ ${state.bookmarksCount}"
                        } else {
                            "${state.statusText} · Venice Whisper + Auto-Categorize"
                        },
                        fontSize = 11.5.sp,
                        color = InkMuted
                    )

                    if (state.isRecording) {
                        Spacer(Modifier.height(14.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(
                                onClick = { RecordingForegroundService.togglePause(ctx) },
                                shape = RoundedCornerShape(99.dp)
                            ) {
                                Text(if (state.isPaused) "Resume" else "Pause", color = Sand, fontWeight = FontWeight.SemiBold)
                            }
                            Button(
                                onClick = { RecordingForegroundService.bookmark(ctx, "Highlight") },
                                shape = RoundedCornerShape(99.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Sand, contentColor = Obsidian)
                            ) {
                                Text("★ Pin Moment", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }

        // Quick Text Note Card
        item {
            EditorialCard {
                SectionKicker("INSTANT CAPTURE")
                Spacer(Modifier.height(2.dp))
                Text("Quick Text Note", fontWeight = FontWeight.ExtraBold, fontSize = 18.sp, color = InkPrimary)
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = quickTitle,
                    onValueChange = { quickTitle = it },
                    placeholder = { Text("Optional title…", color = InkMuted) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp)
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = quickText,
                    onValueChange = { quickText = it },
                    placeholder = { Text("Jot a thought, meeting note, or idea… Venice AI will polish & tag it.", color = InkMuted) },
                    modifier = Modifier.fillMaxWidth().height(104.dp),
                    shape = RoundedCornerShape(14.dp)
                )
                quickStatus?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, fontSize = 12.sp, color = JadeBright, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.height(12.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                        .clip(RoundedCornerShape(99.dp))
                        .background(if (quickText.isNotBlank()) BrandAccentBrush else Brush.linearGradient(listOf(CarbonInput, CarbonInput)))
                        .clickable(enabled = quickText.isNotBlank()) {
                            quickStatus = "Polishing & categorizing with Venice AI…"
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
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "Save & Polish Note",
                        color = if (quickText.isNotBlank()) Obsidian else InkMuted,
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 14.sp
                    )
                }
            }
        }
    }
}

// ── Screen 2: Editorial Timeline & Rich Note Detail ────────────────────────────────────────────
@Composable
private fun MobileTimelineScreen(prefs: MedhaPrefs, api: MedhaApiClient, imeVisible: Boolean) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var notes by remember { mutableStateOf<List<VoiceNoteSummary>>(emptyList()) }
    var category by remember { mutableStateOf("All") }
    var search by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<VoiceNoteSummary?>(null) }
    var loading by remember { mutableStateOf(true) }
    var mediaPlayer by remember { mutableStateOf<MediaPlayer?>(null) }
    var isPlaying by remember { mutableStateOf(false) }

    fun refresh() {
        loading = true
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    api.listNotes(query = search.trim().ifBlank { null }, category = category)
                }
            }.onSuccess { notes = it }
            loading = false
        }
    }

    LaunchedEffect(category) { refresh() }
    DisposableEffect(Unit) { onDispose { mediaPlayer?.release() } }

    if (selected != null) {
        val n = selected!!
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 104.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(CarbonCard)
                            .border(1.dp, HairlineSand, RoundedCornerShape(99.dp))
                            .clickable {
                                mediaPlayer?.release(); mediaPlayer = null; isPlaying = false
                                selected = null
                            }
                            .padding(horizontal = 14.dp, vertical = 7.dp)
                    ) {
                        Text("← Back", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Sand)
                    }
                    CategoryPill(n.category)
                }
            }
            item {
                Text(n.title, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold, color = InkPrimary, lineHeight = 30.sp)
                Spacer(Modifier.height(4.dp))
                Text(
                    "${sourceLabel(n.source)} · ${Formatters.mmSs(n.durationSec)} · ${n.sentiment.replaceFirstChar { it.uppercase() }}",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    color = InkMuted
                )
            }
            if (n.hasAudio) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(20.dp))
                            .background(Obsidian)
                            .border(1.dp, HairlineJade, RoundedCornerShape(20.dp))
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text("ORIGINAL AUDIO", fontSize = 9.5.sp, fontFamily = FontFamily.Monospace, color = JadeBright, letterSpacing = 1.2.sp)
                            Text(Formatters.mmSs(n.durationSec), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = InkPrimary, fontFamily = FontFamily.Monospace)
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .background(if (isPlaying) RecordingBrush else BrandAccentBrush)
                                .clickable {
                                    if (isPlaying) {
                                        mediaPlayer?.stop(); mediaPlayer?.release(); mediaPlayer = null; isPlaying = false
                                    } else {
                                        mediaPlayer?.release()
                                        val url = "${prefs.serverUrl.trimEnd('/')}/api/notes/${n.id}/audio"
                                        val mp = MediaPlayer().apply {
                                            setDataSource(ctx, Uri.parse(url), mapOf("Authorization" to "Bearer ${prefs.deviceToken}"))
                                            prepareAsync()
                                            setOnPreparedListener { it.start(); isPlaying = true }
                                            setOnCompletionListener { isPlaying = false }
                                        }
                                        mediaPlayer = mp
                                    }
                                }
                                .padding(horizontal = 18.dp, vertical = 10.dp)
                        ) {
                            Text(
                                if (isPlaying) "⏹ Stop" else "▶ Play",
                                color = if (isPlaying) Color.White else Obsidian,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 13.5.sp
                            )
                        }
                    }
                }
            }
            if (n.summary.isNotBlank()) {
                item {
                    EditorialCard(containerColor = Color(0xFF1A1F1B), borderColor = HairlineJade) {
                        SectionKicker("SUMMARY")
                        Spacer(Modifier.height(6.dp))
                        Text(n.summary, color = Sand, fontSize = 14.5.sp, lineHeight = 21.sp)
                    }
                }
            }
            item {
                EditorialCard {
                    SectionKicker("POLISHED NOTE")
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = renderComposeMarkdown(n.polishedText.ifBlank { n.rawTranscript }),
                        color = InkPrimary,
                        fontSize = 14.5.sp,
                        lineHeight = 22.sp
                    )
                }
            }
            if (n.actionItems.isNotEmpty()) {
                item {
                    EditorialCard {
                        SectionKicker("ACTION ITEMS")
                        Spacer(Modifier.height(8.dp))
                        n.actionItems.forEach { item ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
                            ) {
                                Checkbox(
                                    checked = item.completed,
                                    onCheckedChange = { checked ->
                                        scope.launch {
                                            withContext(Dispatchers.IO) { api.toggleActionItem(item.id, checked) }
                                            selected = withContext(Dispatchers.IO) { api.getNoteDetail(n.id) }
                                        }
                                    },
                                    colors = CheckboxDefaults.colors(checkedColor = Jade, checkmarkColor = Obsidian)
                                )
                                Text(
                                    text = item.text,
                                    color = if (item.completed) InkMuted else InkPrimary,
                                    textDecoration = if (item.completed) TextDecoration.LineThrough else TextDecoration.None,
                                    fontSize = 14.sp
                                )
                            }
                        }
                    }
                }
            }
        }
        return
    }

    val totalMin = remember(notes) { (notes.sumOf { it.durationSec } + 30) / 60 }
    val audioCount = remember(notes) { notes.count { it.hasAudio } }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = if (imeVisible) 18.dp else 104.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatTile(value = "${notes.size}", label = "NOTES", accent = JadeBright, modifier = Modifier.weight(1f))
                StatTile(value = "${totalMin}m", label = "AUDIO", accent = Sand, modifier = Modifier.weight(1f))
                StatTile(value = "$audioCount", label = "RECORDINGS", accent = Jade, modifier = Modifier.weight(1f))
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = search,
                        onValueChange = { search = it },
                        placeholder = { Text("Search voice notes…", color = InkMuted, fontSize = 14.sp) },
                        singleLine = true,
                        shape = RoundedCornerShape(99.dp),
                        modifier = Modifier.weight(1f)
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(BrandAccentBrush)
                            .clickable { refresh() }
                            .padding(horizontal = 16.dp, vertical = 14.dp)
                    ) {
                        Text("Go", color = Obsidian, fontWeight = FontWeight.ExtraBold, fontSize = 13.5.sp)
                    }
                }
                val cats = listOf("All", "Meeting", "Idea", "Journal", "Task", "Conversation", "Research", "Health", "Personal")
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(cats) { c ->
                        val sel = category == c
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .then(
                                    if (sel) Modifier.background(BrandAccentBrush)
                                    else Modifier.background(CarbonCard).border(1.dp, HairlineSand, RoundedCornerShape(99.dp))
                                )
                                .clickable { category = c }
                                .padding(horizontal = 13.dp, vertical = 7.dp)
                        ) {
                            Text(
                                text = c,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (sel) Obsidian else Sand
                            )
                        }
                    }
                }
            }
        }

        if (loading) {
            item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(99.dp)), color = Jade, trackColor = CarbonInput) }
        }

        if (!loading && notes.isEmpty()) {
            item {
                EditorialCard {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("No voice notes yet", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = InkPrimary)
                        Spacer(Modifier.height(4.dp))
                        Text("Record on your Galaxy Watch Ultra or Phone to populate your timeline.", fontSize = 13.sp, color = InkMuted, textAlign = TextAlign.Center)
                    }
                }
            }
        }

        items(notes) { n ->
            EditorialCard(
                modifier = Modifier.clickable {
                    scope.launch {
                        selected = runCatching { withContext(Dispatchers.IO) { api.getNoteDetail(n.id) } }.getOrDefault(n)
                    }
                }
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(
                            Modifier.size(8.dp).clip(CircleShape).background(
                                when (n.sentiment) {
                                    "positive" -> Jade
                                    "negative" -> SignalRed
                                    else -> InkMuted
                                }
                            )
                        )
                        Text(
                            "${sourceLabel(n.source)} · ${Formatters.mmSs(n.durationSec)}",
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = InkMuted
                        )
                    }
                    CategoryPill(n.category)
                }
                Spacer(Modifier.height(8.dp))
                Text(n.title, fontWeight = FontWeight.ExtraBold, fontSize = 17.sp, color = InkPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                Text(
                    n.summary.ifBlank { n.polishedText.take(150) },
                    fontSize = 13.5.sp,
                    color = Sand.copy(alpha = 0.84f),
                    lineHeight = 19.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
                if (n.tags.isNotEmpty() || n.hasAudio) {
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            n.tags.take(3).forEach { tag ->
                                Text(
                                    "#$tag",
                                    fontSize = 11.sp,
                                    color = Sand,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(99.dp))
                                        .background(CarbonInput)
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                        if (n.hasAudio) {
                            Text("▶ AUDIO", fontSize = 10.5.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = JadeBright)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatTile(value: String, label: String, accent: Color, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(CarbonCard)
            .border(1.dp, HairlineSand, RoundedCornerShape(18.dp))
            .padding(vertical = 12.dp, horizontal = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(value, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, color = accent, fontFamily = FontFamily.Monospace)
        Text(label, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = InkMuted, letterSpacing = 1.sp)
    }
}

@Composable
private fun CategoryPill(category: String) {
    val (bg, fg) = when (category) {
        "Meeting", "Task" -> SandSoft to Sand
        "Idea", "Research", "Health", "Conversation" -> JadeSoft to JadeBright
        "Journal" -> SignalRedSoft to Color(0xFFFCA5A5)
        else -> CarbonInput to Sand
    }
    Text(
        text = category,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        color = fg,
        modifier = Modifier
            .clip(RoundedCornerShape(99.dp))
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 4.dp)
    )
}

private fun sourceLabel(source: String): String = when (source) {
    "wearos" -> "⌚ Watch"
    "android" -> "📱 Phone"
    "telegram" -> "✈ Telegram"
    "hermes" -> "🧠 Hermes"
    else -> "🌐 Web"
}

// ── Screen 3: Hermes Studio Chat (Keyboard-Safe + Rich Markdown + Tool Pills) ──────────────────
@Composable
private fun MobileHermesScreen(api: MedhaApiClient, imeVisible: Boolean) {
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var input by remember { mutableStateOf("") }
    var threadId by remember { mutableStateOf<String?>(null) }
    var activeModel by remember { mutableStateOf("deepseek-v4-1-flash-1214") }
    var messages by remember {
        mutableStateOf(
            listOf(
                ChatMsg(
                    isUser = false,
                    text = "**Hermes is ready.** Connected to all 31 Venice API tools, your voice memory, and Telegram."
                )
            )
        )
    }
    var busy by remember { mutableStateOf(false) }

    // Keep latest message visible whenever keyboard opens or new message arrives
    LaunchedEffect(imeVisible, messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    fun sendPrompt(raw: String) {
        val prompt = raw.trim()
        if (prompt.isBlank() || busy) return
        messages = messages + ChatMsg(isUser = true, text = prompt)
        busy = true
        scope.launch {
            try {
                val r = withContext(Dispatchers.IO) { api.sendAgentMessage(prompt, threadId, "android") }
                threadId = r.threadId
                if (r.model.isNotBlank()) activeModel = r.model
                messages = messages + ChatMsg(isUser = false, text = r.reply, tools = r.toolNames, model = r.model)
            } catch (e: Exception) {
                messages = messages + ChatMsg(isUser = false, text = "**Error:** ${e.message}")
            } finally {
                busy = false
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(
                start = 16.dp,
                end = 16.dp,
                top = 2.dp,
                bottom = if (imeVisible) 8.dp else 90.dp
            )
    ) {
        // Model badge + New Thread bar
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = activeModel,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                color = JadeBright,
                modifier = Modifier
                    .clip(RoundedCornerShape(99.dp))
                    .background(JadeSoft)
                    .border(0.75.dp, HairlineJade, RoundedCornerShape(99.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(99.dp))
                    .background(CarbonCard)
                    .border(1.dp, HairlineSand, RoundedCornerShape(99.dp))
                    .clickable {
                        threadId = null
                        messages = listOf(ChatMsg(isUser = false, text = "**Fresh thread ready.** Ask anything!"))
                    }
                    .padding(horizontal = 12.dp, vertical = 5.dp)
            ) {
                Text("+ New", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = Sand)
            }
        }

        // Chat stream
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(vertical = 4.dp)
        ) {
            items(messages) { msg ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = if (msg.isUser) Arrangement.End else Arrangement.Start
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(max = 315.dp)
                            .clip(
                                RoundedCornerShape(
                                    topStart = 20.dp,
                                    topEnd = 20.dp,
                                    bottomStart = if (msg.isUser) 20.dp else 6.dp,
                                    bottomEnd = if (msg.isUser) 6.dp else 20.dp
                                )
                            )
                            .then(
                                if (msg.isUser) Modifier.background(BrandAccentBrush)
                                else Modifier.background(CarbonCard).border(1.dp, HairlineSand, RoundedCornerShape(20.dp, 20.dp, 20.dp, 6.dp))
                            )
                            .padding(horizontal = 15.dp, vertical = 12.dp)
                    ) {
                        if (msg.tools.isNotEmpty()) {
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                modifier = Modifier.padding(bottom = 8.dp)
                            ) {
                                items(msg.tools) { tool ->
                                    Text(
                                        text = "⚙ $tool",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = JadeBright,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(99.dp))
                                            .background(JadeSoft)
                                            .padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }
                        if (msg.isUser) {
                            Text(msg.text, color = Obsidian, fontWeight = FontWeight.SemiBold, fontSize = 14.5.sp, lineHeight = 20.sp)
                        } else {
                            Text(
                                text = renderComposeMarkdown(msg.text),
                                color = InkPrimary,
                                fontSize = 14.5.sp,
                                lineHeight = 21.5.sp
                            )
                        }
                    }
                }
            }
            if (busy) {
                item {
                    Text(
                        "Hermes is thinking…",
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = JadeBright,
                        modifier = Modifier.padding(start = 6.dp)
                    )
                }
            }
        }

        Spacer(Modifier.height(6.dp))

        // Studio Quick Chips (compact when keyboard is open)
        if (!imeVisible) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 8.dp)) {
                val chips = listOf(
                    "🎙 Digest" to "Give me my daily digest for the last 24 hours.",
                    "✅ Tasks" to "List all my open action items and highlight top priorities.",
                    "🔍 Notes" to "Summarize my 5 most recent voice notes.",
                    "🎨 Image" to "Generate an image of "
                )
                items(chips) { (label, prompt) ->
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(CarbonCard)
                            .border(1.dp, HairlineSand, RoundedCornerShape(99.dp))
                            .clickable {
                                if (prompt.endsWith(" ")) input = prompt else sendPrompt(prompt)
                            }
                            .padding(horizontal = 11.dp, vertical = 5.dp)
                    ) {
                        Text(label, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = Sand)
                    }
                }
            }
        }

        // Pill Composer — always sits cleanly above the soft keyboard
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                placeholder = { Text("Message Hermes…", color = InkMuted, fontSize = 14.sp) },
                modifier = Modifier.weight(1f),
                maxLines = 3,
                shape = RoundedCornerShape(24.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = CarbonInput,
                    unfocusedContainerColor = CarbonCard,
                    focusedBorderColor = Jade,
                    unfocusedBorderColor = HairlineSand,
                    focusedTextColor = InkPrimary,
                    unfocusedTextColor = InkPrimary,
                    cursorColor = Jade
                )
            )
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(if (!busy && input.isNotBlank()) BrandAccentBrush else Brush.linearGradient(listOf(CarbonInput, CarbonInput)))
                    .clickable(enabled = !busy && input.isNotBlank()) {
                        val p = input
                        input = ""
                        sendPrompt(p)
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    if (busy) "…" else "↑",
                    color = if (!busy && input.isNotBlank()) Obsidian else InkMuted,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.ExtraBold
                )
            }
        }
    }
}

// ── Screen 4: Watch & Setup (Swiss Numbered Cards + Neon Jade Pairing Box) ─────────────────────
@Composable
private fun MobileWatchSettingsScreen(prefs: MedhaPrefs, api: MedhaApiClient, onUnpair: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var pairCode by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 104.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            EditorialCard(borderColor = HairlineJade) {
                SectionKicker("GALAXY WATCH ULTRA")
                Spacer(Modifier.height(2.dp))
                Text("Pair Your Watch", fontWeight = FontWeight.ExtraBold, fontSize = 20.sp, color = InkPrimary)
                Spacer(Modifier.height(4.dp))
                Text("Generate a 6-digit code and enter it once on your watch app.", fontSize = 13.sp, color = Sand.copy(alpha = 0.8f))

                pairCode?.let { code ->
                    Spacer(Modifier.height(14.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .background(Obsidian)
                            .border(1.5.dp, Jade, RoundedCornerShape(18.dp))
                            .padding(vertical = 18.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = code,
                            fontSize = 36.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace,
                            color = JadeBright,
                            letterSpacing = 8.sp
                        )
                    }
                }

                status?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, fontSize = 12.sp, color = JadeBright, fontWeight = FontWeight.SemiBold)
                }

                Spacer(Modifier.height(14.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .clip(RoundedCornerShape(99.dp))
                        .background(BrandAccentBrush)
                        .clickable {
                            scope.launch {
                                runCatching { withContext(Dispatchers.IO) { api.createPairingCode("wearos") } }
                                    .onSuccess { pairCode = it; status = "Expires in 15 min · Hold Back 3s on watch to stop recordings." }
                                    .onFailure { status = "Error: ${it.message}" }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text("Generate Watch Pairing Code", color = Obsidian, fontWeight = FontWeight.ExtraBold, fontSize = 14.5.sp)
                }
            }
        }

        item {
            EditorialCard {
                SectionKicker("QUICK SETUP GUIDE")
                Spacer(Modifier.height(8.dp))
                SetupStepRow("01", "Developer Mode", "Watch Settings → About watch → Software info → tap Software version 7×.")
                HorizontalDivider(color = HairlineSoft, modifier = Modifier.padding(vertical = 10.dp))
                SetupStepRow("02", "Wireless Debugging", "Developer options → turn on ADB debugging & Wireless debugging on same Wi-Fi.")
                HorizontalDivider(color = HairlineSoft, modifier = Modifier.padding(vertical = 10.dp))
                SetupStepRow("03", "Install & Record", "Install medha-wear.apk via Wear Installer 2, pair above, and hold Back 3s to stop.")
            }
        }

        item {
            EditorialCard {
                SectionKicker("CONNECTION")
                Spacer(Modifier.height(6.dp))
                Text(prefs.deviceName, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = InkPrimary)
                Text(prefs.serverUrl, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace, color = InkMuted)
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(prefs.serverUrl))) },
                        shape = RoundedCornerShape(99.dp)
                    ) { Text("Open Web App", color = Sand, fontWeight = FontWeight.SemiBold) }
                    TextButton(onClick = { prefs.clearPairing(); onUnpair() }) {
                        Text("Unpair Device", color = SignalRed, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupStepRow(num: String, title: String, desc: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
        Text(
            text = num,
            fontSize = 16.sp,
            fontWeight = FontWeight.ExtraBold,
            fontFamily = FontFamily.Monospace,
            color = JadeBright
        )
        Column {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 14.sp, color = InkPrimary)
            Text(desc, fontSize = 12.5.sp, color = Sand.copy(alpha = 0.82f), lineHeight = 18.sp)
        }
    }
}

// ── Lightweight Markdown -> Compose AnnotatedString Renderer (Carbon & Neon Jade) ──────────────
private fun renderComposeMarkdown(raw: String): AnnotatedString {
    val lines = raw.replace("\r\n", "\n").trim().split("\n")
    return buildAnnotatedString {
        lines.forEachIndexed { idx, line ->
            val trimmed = line.trim()
            when {
                trimmed.startsWith("### ") -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Sand)) {
                        appendInlineMd(trimmed.removePrefix("### "))
                    }
                }
                trimmed.startsWith("## ") -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.ExtraBold, fontSize = 16.sp, color = JadeBright)) {
                        appendInlineMd(trimmed.removePrefix("## "))
                    }
                }
                trimmed.startsWith("# ") -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.ExtraBold, fontSize = 17.5.sp, color = InkPrimary)) {
                        appendInlineMd(trimmed.removePrefix("# "))
                    }
                }
                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.ExtraBold, color = Jade)) { append("•  ") }
                    appendInlineMd(trimmed.drop(2))
                }
                else -> appendInlineMd(line)
            }
            if (idx < lines.lastIndex) append("\n")
        }
    }
}

private fun AnnotatedString.Builder.appendInlineMd(text: String) {
    val regex = Regex("(\\*\\*[^*]+\\*\\*|`[^`]+`|\\*[^*]+\\*)")
    var cursor = 0
    for (m in regex.findAll(text)) {
        if (m.range.first > cursor) append(text.substring(cursor, m.range.first))
        val tok = m.value
        when {
            tok.startsWith("**") && tok.endsWith("**") -> {
                withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = Color.White)) {
                    append(tok.substring(2, tok.length - 2))
                }
            }
            tok.startsWith("`") && tok.endsWith("`") -> {
                withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = JadeSoft, color = JadeBright, fontSize = 13.sp)) {
                    append(" ${tok.substring(1, tok.length - 1)} ")
                }
            }
            tok.startsWith("*") && tok.endsWith("*") -> {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = Sand)) {
                    append(tok.substring(1, tok.length - 1))
                }
            }
            else -> append(tok)
        }
        cursor = m.range.last + 1
    }
    if (cursor < text.length) append(text.substring(cursor))
}
