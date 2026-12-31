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
import androidx.compose.animation.Crossfade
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

// ── Medhā 2050 Liquid Glass Palette (Blue · Orange · Yellow · Slate Gray) ──────────────────────
private val OceanInk = Color(0xFF1E293B)       // Deep Slate Ink
private val InkSecondary = Color(0xFF475569)   // Refined Steel Gray
private val InkMuted = Color(0xFF64748B)       // Soft Cool Gray
private val DeepSlate = Color(0xFF0F172A)      // Charcoal Slate (user prompt card)
private val Teal = Color(0xFF2563EB)           // Cerulean / Cobalt Blue
private val TealDeep = Color(0xFF1D4ED8)       // Deep Cobalt Blue
private val TealSoft = Color(0x202563EB)       // Soft Blue Tint
private val Violet = Color(0xFFF97316)         // Vibrant Tangerine Orange
private val VioletDeep = Color(0xFFEA580C)     // Deep Burnt Orange
private val VioletSoft = Color(0x22F97316)     // Soft Orange Tint
private val Rose = Color(0xFFF59E0B)           // Sunbeam Golden Yellow
private val RoseDeep = Color(0xFFD97706)       // Deep Amber Gold
private val RoseSoft = Color(0x28FACC15)       // Soft Yellow Tint
private val SunYellow = Color(0xFFFACC15)      // Luminous Sun Yellow
private val SkyShadow = Color(0x2E64748B)      // Soft Slate-Blue Glass Shadow
private val GlassCard = Color(0xDCFFFFFF)
private val GlassCardStrong = Color(0xF0FFFFFF)
private val SpecularBorder = Color(0xF8FFFFFF)
private val HairlineInk = Color(0x1A1E293B)

private val WatercolorBgBrush = Brush.verticalGradient(
    listOf(Color(0xFFE6F1FA), Color(0xFFEEF1F5), Color(0xFFFDF6E4))
)
private val PrismaticBrush = Brush.linearGradient(
    listOf(Color(0xFF2563EB), Color(0xFFF97316), Color(0xFFF59E0B))
)
private val UserDarkBrush = Brush.linearGradient(
    listOf(Color(0xFF1E293B), Color(0xFF0F172A))
)
private val RecordingBrush = Brush.linearGradient(
    listOf(Color(0xFFEA580C), Color(0xFFF59E0B))
)
private val SoftTintBrush = Brush.linearGradient(
    listOf(Color(0xFFE6F1FA), Color(0xFFEEF1F5), Color(0xFFFDF6E4))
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
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }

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
                colorScheme = lightColorScheme(
                    primary = Teal,
                    secondary = Violet,
                    tertiary = Rose,
                    background = Color(0xFFE6F1FA),
                    surface = GlassCardStrong,
                    surfaceVariant = Color(0xFFF1F5F9),
                    onPrimary = Color.White,
                    onSecondary = Color.White,
                    onBackground = OceanInk,
                    onSurface = OceanInk,
                    outline = Color(0x281E293B)
                )
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(WatercolorBgBrush)
                ) {
                    // Dreamy watercolor blooms in Cerulean Blue, Tangerine Orange, Sunbeam Yellow & Mist Gray
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(Color(0x6660A5FA), Color.Transparent),
                                center = Offset(size.width * 0.10f, size.height * 0.08f),
                                radius = size.width * 0.78f
                            ),
                            center = Offset(size.width * 0.10f, size.height * 0.08f),
                            radius = size.width * 0.78f
                        )
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(Color(0x55FB923C), Color.Transparent),
                                center = Offset(size.width * 0.92f, size.height * 0.18f),
                                radius = size.width * 0.66f
                            ),
                            center = Offset(size.width * 0.92f, size.height * 0.18f),
                            radius = size.width * 0.66f
                        )
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(Color(0x60FDE047), Color.Transparent),
                                center = Offset(size.width * 0.52f, size.height * 0.90f),
                                radius = size.width * 0.74f
                            ),
                            center = Offset(size.width * 0.52f, size.height * 0.90f),
                            radius = size.width * 0.74f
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
                            LiquidTopBar(activeTab = tab)
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                            ) {
                                Crossfade(
                                    targetState = tab,
                                    animationSpec = tween(220, easing = FastOutSlowInEasing),
                                    label = "tabFade"
                                ) { currentTab ->
                                    when (currentTab) {
                                        MobileTab.RECORD -> MobileRecordScreen(api, imeVisible)
                                        MobileTab.TIMELINE -> MobileTimelineScreen(prefs, api, imeVisible)
                                        MobileTab.HERMES -> MobileHermesScreen(api, imeVisible)
                                        MobileTab.WATCH -> MobileWatchSettingsScreen(prefs, api) {
                                            pairedSignal.value = false
                                        }
                                    }
                                }
                            }
                        }

                        if (!imeVisible) {
                            FloatingLiquidDock(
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

// ── Top Spatial Liquid-Glass Masthead ──────────────────────────────────────────────────────────
@Composable
private fun LiquidTopBar(activeTab: MobileTab) {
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
                    .size(38.dp)
                    .shadow(8.dp, RoundedCornerShape(13.dp), ambientColor = SkyShadow, spotColor = SkyShadow)
                    .clip(RoundedCornerShape(13.dp))
                    .background(Color.Black)
                    .border(1.5.dp, SpecularBorder, RoundedCornerShape(13.dp))
            )
            Column {
                Text(
                    text = "Medhā",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = (-0.3).sp,
                    color = OceanInk
                )
                Text(
                    text = when (activeTab) {
                        MobileTab.RECORD -> "VOICE STUDIO"
                        MobileTab.TIMELINE -> "MEMORY TIMELINE"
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
                .shadow(6.dp, RoundedCornerShape(99.dp), ambientColor = SkyShadow, spotColor = SkyShadow)
                .clip(RoundedCornerShape(99.dp))
                .background(GlassCardStrong)
                .border(1.dp, SpecularBorder, RoundedCornerShape(99.dp))
                .padding(horizontal = 11.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(Teal))
            Text("LIVE", fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = TealDeep)
        }
    }
}

// ── Floating Liquid-Glass Pill Dock ────────────────────────────────────────────────────────────
@Composable
private fun FloatingLiquidDock(
    activeTab: MobileTab,
    onSelect: (MobileTab) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .shadow(18.dp, RoundedCornerShape(99.dp), ambientColor = SkyShadow, spotColor = SkyShadow)
            .clip(RoundedCornerShape(99.dp))
            .background(Color(0xEBFFFFFF))
            .border(1.2.dp, SpecularBorder, RoundedCornerShape(99.dp))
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
                        if (selected) Modifier.background(PrismaticBrush)
                        else Modifier.background(Color.Transparent)
                    )
                    .clickable { onSelect(t) }
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    TabVectorIcon(tab = t, tint = if (selected) Color.White else InkSecondary)
                    Text(
                        text = t.label,
                        fontSize = 11.5.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                        color = if (selected) Color.White else InkSecondary,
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

// ── Reusable Liquid Glass Squircle Card (30.dp) ────────────────────────────────────────────────
@Composable
private fun LiquidGlassCard(
    modifier: Modifier = Modifier,
    containerColor: Color = GlassCard,
    borderColor: Color = SpecularBorder,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .shadow(14.dp, RoundedCornerShape(30.dp), ambientColor = SkyShadow, spotColor = SkyShadow)
            .clip(RoundedCornerShape(30.dp))
            .background(containerColor)
            .border(1.2.dp, borderColor, RoundedCornerShape(30.dp))
            .padding(20.dp),
        content = content
    )
}

@Composable
private fun SectionKicker(text: String) {
    Text(
        text = text.uppercase(),
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = FontFamily.Monospace,
        letterSpacing = 1.4.sp,
        color = TealDeep
    )
}

// ── Screen 0: Magical Visper Sign-In & Pairing ─────────────────────────────────────────────────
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
        LiquidGlassCard(containerColor = GlassCardStrong) {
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
                        .shadow(14.dp, RoundedCornerShape(28.dp), ambientColor = Color(0x448B5CF6), spotColor = Color(0x448B5CF6))
                        .clip(RoundedCornerShape(28.dp))
                        .background(Color.Black)
                        .border(2.dp, SpecularBorder, RoundedCornerShape(28.dp))
                )
                Spacer(Modifier.height(16.dp))
                SectionKicker("PERSONAL VOICE MEMORY")
                Spacer(Modifier.height(4.dp))
                Text("Medhā", fontSize = 34.sp, fontWeight = FontWeight.ExtraBold, color = OceanInk, letterSpacing = (-0.5).sp)
                Text(
                    "1-Hour Voice Recorder · Galaxy Watch Ultra · Hermes AI",
                    fontSize = 13.sp,
                    color = InkMuted,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(24.dp))

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .shadow(10.dp, RoundedCornerShape(99.dp), ambientColor = Color(0x448B5CF6), spotColor = Color(0x448B5CF6))
                        .clip(RoundedCornerShape(99.dp))
                        .background(PrismaticBrush)
                        .clickable {
                            prefs.serverUrl = server
                            val authUrl = "${server.trim().trimEnd('/')}/?mobile_auth=1"
                            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)))
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text("Sign in with Google", fontSize = 15.5.sp, fontWeight = FontWeight.Bold, color = Color.White)
                }

                Spacer(Modifier.height(12.dp))
                TextButton(onClick = { showBackupCode = !showBackupCode }) {
                    Text(
                        if (showBackupCode) "Hide 6-digit pairing code" else "Backup: Pair with 6-digit code",
                        fontSize = 12.5.sp,
                        color = InkSecondary
                    )
                }

                if (showBackupCode) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = server,
                        onValueChange = { server = it },
                        label = { Text("Server URL") },
                        singleLine = true,
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = code,
                        onValueChange = { if (it.length <= 6) code = it.filter(Char::isDigit) },
                        label = { Text("6-digit Pairing Code") },
                        singleLine = true,
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    error?.let {
                        Spacer(Modifier.height(6.dp))
                        Text(it, color = RoseDeep, fontSize = 12.5.sp)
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
                        colors = ButtonDefaults.buttonColors(containerColor = OceanInk, contentColor = Color.White)
                    ) {
                        Text(if (busy) "Pairing…" else "Connect with Code", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

// ── Screen 1: Record Studio (Luminous Prismatic Orb + Silky Waveform) ──────────────────────────
@Composable
private fun MobileRecordScreen(api: MedhaApiClient, imeVisible: Boolean) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by RecordingForegroundService.state.collectAsState()
    var mode by remember { mutableStateOf(RecordingMode.NOTE) }
    var quickTitle by remember { mutableStateOf("") }
    var quickText by remember { mutableStateOf("") }
    var quickStatus by remember { mutableStateOf<String?>(null) }

    val smoothAmp by animateFloatAsState(
        targetValue = state.amplitude,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "smoothAmp"
    )
    val pulseTransition = rememberInfiniteTransition(label = "orbPulse")
    val pulseScale by pulseTransition.animateFloat(
        initialValue = 0.95f,
        targetValue = 1.11f,
        animationSpec = infiniteRepeatable(
            animation = tween(1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )
    val wavePhase by pulseTransition.animateFloat(
        initialValue = 0f,
        targetValue = 6.28318f,
        animationSpec = infiniteRepeatable(
            animation = tween(1700, easing = LinearEasing),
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
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = if (imeVisible) 18.dp else 108.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            LiquidGlassCard {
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
                            Text("Voice Capture", fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, color = OceanInk)
                        }
                        Image(
                            painter = painterResource(id = R.drawable.voice_orb),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(width = 64.dp, height = 48.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .border(1.2.dp, SpecularBorder, RoundedCornerShape(16.dp))
                        )
                    }

                    Spacer(Modifier.height(14.dp))

                    // Frosted pill mode selector
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(99.dp))
                            .background(Color(0x99E8F4F8))
                            .border(1.dp, SpecularBorder, RoundedCornerShape(99.dp))
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        RecordingMode.entries.forEach { m ->
                            val sel = mode == m
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(99.dp))
                                    .then(
                                        if (sel) Modifier.background(Color.White).shadow(4.dp, RoundedCornerShape(99.dp), ambientColor = SkyShadow, spotColor = SkyShadow)
                                        else Modifier
                                    )
                                    .clickable(enabled = !state.isRecording) { mode = m }
                                    .padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = m.label,
                                    fontSize = 12.sp,
                                    fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium,
                                    color = if (sel) VioletDeep else InkSecondary
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(22.dp))

                    // Luminous Prismatic Recording Orb
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(156.dp)) {
                        Box(
                            modifier = Modifier
                                .size(if (state.isRecording) (128f * pulseScale + smoothAmp * 18f).dp else (136f * (0.98f + (pulseScale - 0.95f) * 0.2f)).dp)
                                .clip(CircleShape)
                                .background(if (state.isRecording) Color(0x28EC4899) else Color(0x228B5CF6))
                        )
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(118.dp)
                                .shadow(20.dp, CircleShape, ambientColor = Color(0x558B5CF6), spotColor = Color(0x558B5CF6))
                                .clip(CircleShape)
                                .background(if (state.isRecording) RecordingBrush else PrismaticBrush)
                                .border(2.dp, Color(0xAAFFFFFF), CircleShape)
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
                                    color = Color.White,
                                    fontWeight = FontWeight.ExtraBold,
                                    fontSize = 20.sp,
                                    letterSpacing = 2.sp
                                )
                                Text(
                                    text = if (state.isRecording) "TAP TO SAVE" else "UP TO 60M",
                                    color = Color(0xEEFFFFFF),
                                    fontSize = 9.sp,
                                    fontFamily = FontFamily.Monospace,
                                    letterSpacing = 1.sp
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(14.dp))

                    // Silky 24-bar prismatic waveform
                    Canvas(modifier = Modifier.fillMaxWidth(0.84f).height(30.dp)) {
                        val barCount = 24
                        val barW = size.width / (barCount * 1.8f)
                        val gap = (size.width - barCount * barW) / (barCount - 1)
                        val midY = size.height / 2f
                        for (i in 0 until barCount) {
                            val centerFactor = 1f - abs((i - barCount / 2f) / (barCount / 2f)) * 0.55f
                            val hFrac = if (state.isRecording && !state.isPaused) {
                                (0.22f + (smoothAmp * 0.78f + 0.18f) * abs(sin(wavePhase + i * 0.55f).toFloat()) * centerFactor)
                                    .coerceIn(0.14f, 1f)
                            } else {
                                0.18f * centerFactor
                            }
                            val barH = size.height * hFrac
                            val x = i * (barW + gap)
                            drawRoundRect(
                                brush = if (state.isRecording) RecordingBrush else PrismaticBrush,
                                topLeft = Offset(x, midY - barH / 2f),
                                size = Size(barW, barH),
                                cornerRadius = CornerRadius(barW / 2f, barW / 2f),
                                alpha = if (state.isRecording) 0.92f else 0.42f
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "${Formatters.mmSs(state.elapsedSec)} / 60:00",
                        fontSize = 30.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFamily = FontFamily.Monospace,
                        color = OceanInk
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
                                Text(if (state.isPaused) "Resume" else "Pause", color = OceanInk, fontWeight = FontWeight.SemiBold)
                            }
                            Button(
                                onClick = { RecordingForegroundService.bookmark(ctx, "Highlight") },
                                shape = RoundedCornerShape(99.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Violet, contentColor = Color.White)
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
            LiquidGlassCard {
                SectionKicker("INSTANT CAPTURE")
                Spacer(Modifier.height(2.dp))
                Text("Quick Text Note", fontWeight = FontWeight.ExtraBold, fontSize = 18.sp, color = OceanInk)
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = quickTitle,
                    onValueChange = { quickTitle = it },
                    placeholder = { Text("Optional title…", color = InkMuted) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = RoundedCornerShape(18.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = Color.White,
                        unfocusedContainerColor = Color(0xCCFFFFFF),
                        focusedBorderColor = Violet,
                        unfocusedBorderColor = HairlineInk
                    )
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = quickText,
                    onValueChange = { quickText = it },
                    placeholder = { Text("Jot a thought, meeting note, or idea… Venice AI will polish & tag it.", color = InkMuted) },
                    modifier = Modifier.fillMaxWidth().height(104.dp),
                    shape = RoundedCornerShape(18.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = Color.White,
                        unfocusedContainerColor = Color(0xCCFFFFFF),
                        focusedBorderColor = Violet,
                        unfocusedBorderColor = HairlineInk
                    )
                )
                quickStatus?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, fontSize = 12.sp, color = TealDeep, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.height(12.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .clip(RoundedCornerShape(99.dp))
                        .background(if (quickText.isNotBlank()) PrismaticBrush else Brush.linearGradient(listOf(Color(0xFFDCE7F0), Color(0xFFDCE7F0))))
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
                        color = if (quickText.isNotBlank()) Color.White else InkMuted,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.5.sp
                    )
                }
            }
        }
    }
}

// ── Screen 2: Visper Watercolor Timeline & Note Detail ─────────────────────────────────────────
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
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 108.dp),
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
                            .background(GlassCardStrong)
                            .border(1.dp, SpecularBorder, RoundedCornerShape(99.dp))
                            .clickable {
                                mediaPlayer?.release(); mediaPlayer = null; isPlaying = false
                                selected = null
                            }
                            .padding(horizontal = 14.dp, vertical = 7.dp)
                    ) {
                        Text("← Back", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = OceanInk)
                    }
                    CategoryPill(n.category)
                }
            }
            item {
                Text(n.title, fontSize = 24.sp, fontWeight = FontWeight.ExtraBold, color = OceanInk, lineHeight = 30.sp)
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
                            .shadow(10.dp, RoundedCornerShape(24.dp), ambientColor = SkyShadow, spotColor = SkyShadow)
                            .clip(RoundedCornerShape(24.dp))
                            .background(DeepSlate)
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text("ORIGINAL AUDIO", fontSize = 9.5.sp, fontFamily = FontFamily.Monospace, color = Color(0xFF5EEAD4), letterSpacing = 1.2.sp)
                            Text(Formatters.mmSs(n.durationSec), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color.White, fontFamily = FontFamily.Monospace)
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .background(if (isPlaying) RecordingBrush else PrismaticBrush)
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
                            Text(if (isPlaying) "⏹ Stop" else "▶ Play", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                        }
                    }
                }
            }
            if (n.summary.isNotBlank()) {
                item {
                    LiquidGlassCard(containerColor = Color(0xE8F3EEFF)) {
                        SectionKicker("SUMMARY")
                        Spacer(Modifier.height(6.dp))
                        Text(n.summary, color = OceanInk, fontSize = 14.5.sp, lineHeight = 21.sp)
                    }
                }
            }
            item {
                LiquidGlassCard(containerColor = GlassCardStrong) {
                    SectionKicker("POLISHED NOTE")
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = renderComposeMarkdown(n.polishedText.ifBlank { n.rawTranscript }),
                        color = OceanInk,
                        fontSize = 14.5.sp,
                        lineHeight = 22.sp
                    )
                }
            }
            if (n.actionItems.isNotEmpty()) {
                item {
                    LiquidGlassCard(containerColor = GlassCardStrong) {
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
                                    colors = CheckboxDefaults.colors(checkedColor = TealDeep)
                                )
                                Text(
                                    text = item.text,
                                    color = if (item.completed) InkMuted else OceanInk,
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
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = if (imeVisible) 18.dp else 108.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatTile(value = "${notes.size}", label = "NOTES", accent = TealDeep, modifier = Modifier.weight(1f))
                StatTile(value = "${totalMin}m", label = "AUDIO", accent = VioletDeep, modifier = Modifier.weight(1f))
                StatTile(value = "$audioCount", label = "RECORDINGS", accent = RoseDeep, modifier = Modifier.weight(1f))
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
                        modifier = Modifier.weight(1f),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = Color.White,
                            unfocusedContainerColor = GlassCardStrong,
                            focusedBorderColor = Violet,
                            unfocusedBorderColor = SpecularBorder
                        )
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(PrismaticBrush)
                            .clickable { refresh() }
                            .padding(horizontal = 16.dp, vertical = 14.dp)
                    ) {
                        Text("Go", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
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
                                    if (sel) Modifier.background(PrismaticBrush)
                                    else Modifier.background(GlassCardStrong).border(1.dp, SpecularBorder, RoundedCornerShape(99.dp))
                                )
                                .clickable { category = c }
                                .padding(horizontal = 14.dp, vertical = 7.dp)
                        ) {
                            Text(
                                text = c,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (sel) Color.White else InkSecondary
                            )
                        }
                    }
                }
            }
        }

        if (loading) {
            item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(99.dp)), color = Violet, trackColor = Color.White) }
        }

        if (!loading && notes.isEmpty()) {
            item {
                LiquidGlassCard {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("No voice notes yet", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = OceanInk)
                        Spacer(Modifier.height(4.dp))
                        Text("Record on your Galaxy Watch Ultra or Phone to populate your timeline.", fontSize = 13.sp, color = InkMuted, textAlign = TextAlign.Center)
                    }
                }
            }
        }

        items(notes) { n ->
            LiquidGlassCard(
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
                                    "positive" -> Teal
                                    "negative" -> Rose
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
                Text(n.title, fontWeight = FontWeight.ExtraBold, fontSize = 17.sp, color = OceanInk, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                Text(
                    n.summary.ifBlank { n.polishedText.take(150) },
                    fontSize = 13.5.sp,
                    color = InkSecondary,
                    lineHeight = 19.5.sp,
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
                                    color = InkSecondary,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(99.dp))
                                        .background(Color(0x99E8F4F8))
                                        .padding(horizontal = 9.dp, vertical = 3.dp)
                                )
                            }
                        }
                        if (n.hasAudio) {
                            Text("▶ AUDIO", fontSize = 10.5.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = VioletDeep)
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
            .shadow(10.dp, RoundedCornerShape(24.dp), ambientColor = SkyShadow, spotColor = SkyShadow)
            .clip(RoundedCornerShape(24.dp))
            .background(GlassCardStrong)
            .border(1.2.dp, SpecularBorder, RoundedCornerShape(24.dp))
            .padding(vertical = 13.dp, horizontal = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(value, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, color = accent, fontFamily = FontFamily.Monospace)
        Text(label, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = InkMuted, letterSpacing = 1.sp)
    }
}

@Composable
private fun CategoryPill(category: String) {
    val (bg, fg) = when (category) {
        "Meeting" -> Color(0xFFE0F2FE) to Color(0xFF0369A1)
        "Idea" -> Color(0xFFF3E8FF) to Color(0xFF7E22CE)
        "Journal" -> Color(0xFFFCE7F3) to Color(0xFFBE185D)
        "Task" -> Color(0xFFFEF3C7) to Color(0xFF92400E)
        "Conversation", "Health" -> Color(0xFFCCFBF1) to Color(0xFF0F766E)
        "Research" -> Color(0xFFE0E7FF) to Color(0xFF4338CA)
        else -> Color(0xFFF1F5F9) to InkSecondary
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

// ── Screen 3: Hermes Chat-First Spatial Canvas + Frosted History Drawer ────────────────────────
@Composable
private fun MobileHermesScreen(api: MedhaApiClient, imeVisible: Boolean) {
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var input by remember { mutableStateOf("") }
    var threadId by remember { mutableStateOf<String?>(null) }
    var activeModel by remember { mutableStateOf("deepseek-v4-1-flash-1214") }
    var showHistory by remember { mutableStateOf(false) }
    var threads by remember { mutableStateOf<List<AgentThreadDto>>(emptyList()) }
    var loadingHistory by remember { mutableStateOf(false) }
    var messages by remember {
        mutableStateOf(
            listOf(
                ChatMsg(
                    isUser = false,
                    text = "**Ask Hermes anything.** Connected to all 31 Venice tools, your voice memory, and Telegram."
                )
            )
        )
    }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(imeVisible, messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    fun openHistory() {
        showHistory = true
        loadingHistory = true
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { api.listAgentThreads() } }
                .onSuccess { threads = it }
            loadingHistory = false
        }
    }

    fun loadThread(t: AgentThreadDto) {
        showHistory = false
        threadId = t.id
        if (t.model.isNotBlank()) activeModel = t.model
        busy = true
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { api.getAgentThreadMessages(t.id) } }
                .onSuccess { list ->
                    messages = if (list.isEmpty()) {
                        listOf(ChatMsg(isUser = false, text = "**${t.title}** — continue your conversation."))
                    } else {
                        list.map { ChatMsg(isUser = it.role == "user", text = it.content, tools = it.toolNames) }
                    }
                }
            busy = false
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

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    start = 10.dp,
                    end = 10.dp,
                    top = 2.dp,
                    bottom = if (imeVisible) 8.dp else 90.dp
                )
        ) {
            // Minimal chat-first header: History button + New button + subtle model pill
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(GlassCardStrong)
                            .border(1.dp, SpecularBorder, RoundedCornerShape(99.dp))
                            .clickable { openHistory() }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text("☰ History", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = OceanInk)
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .background(PrismaticBrush)
                            .clickable {
                                threadId = null
                                messages = listOf(ChatMsg(isUser = false, text = "**Fresh thread ready.** Ask anything!"))
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text("+ New", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    }
                }
                Text(
                    text = activeModel.take(22),
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = TealDeep,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .clip(RoundedCornerShape(99.dp))
                        .background(GlassCardStrong)
                        .border(1.dp, TealSoft, RoundedCornerShape(99.dp))
                        .padding(horizontal = 9.dp, vertical = 4.dp)
                )
            }

            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(vertical = 6.dp)
            ) {
                items(messages) { msg ->
                    val cardShape = RoundedCornerShape(22.dp)
                    if (msg.isUser) {
                        // Full-width sleek dark slate card with crisp white text & Blue-Orange-Yellow accent border
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .shadow(10.dp, cardShape, ambientColor = SkyShadow, spotColor = SkyShadow)
                                .clip(cardShape)
                                .background(UserDarkBrush)
                                .border(1.2.dp, PrismaticBrush, cardShape)
                                .padding(horizontal = 16.dp, vertical = 13.dp)
                        ) {
                            Text(
                                text = "YOU",
                                fontSize = 9.5.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.4.sp,
                                color = SunYellow,
                                modifier = Modifier.padding(bottom = 4.dp)
                            )
                            Text(
                                text = msg.text,
                                color = Color.White,
                                fontWeight = FontWeight.Medium,
                                fontSize = 14.5.sp,
                                lineHeight = 21.sp
                            )
                        }
                    } else {
                        // Full-width luminous liquid-glass answer card with Blue-Orange-Yellow top accent stripe
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .shadow(10.dp, cardShape, ambientColor = SkyShadow, spotColor = SkyShadow)
                                .clip(cardShape)
                                .background(GlassCardStrong)
                                .border(1.2.dp, SpecularBorder, cardShape)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(3.dp)
                                    .background(PrismaticBrush)
                            )
                            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 13.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "HERMES",
                                        fontSize = 9.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 1.4.sp,
                                        color = TealDeep
                                    )
                                    if (!msg.model.isNullOrBlank()) {
                                        Text(
                                            text = msg.model.take(20),
                                            fontSize = 9.5.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = InkMuted
                                        )
                                    }
                                }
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
                                                color = VioletDeep,
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(99.dp))
                                                    .background(RoseSoft)
                                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = renderComposeMarkdown(msg.text),
                                    color = OceanInk,
                                    fontSize = 14.5.sp,
                                    lineHeight = 22.5.sp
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
                            color = VioletDeep,
                            modifier = Modifier.padding(start = 8.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.height(6.dp))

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
                                .background(GlassCardStrong)
                                .border(1.dp, SpecularBorder, RoundedCornerShape(99.dp))
                                .clickable {
                                    if (prompt.endsWith(" ")) input = prompt else sendPrompt(prompt)
                                }
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(label, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = InkSecondary)
                        }
                    }
                }
            }

            // Floating Liquid-Glass Pill Composer — glides cleanly above the soft keyboard
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .shadow(12.dp, RoundedCornerShape(99.dp), ambientColor = SkyShadow, spotColor = SkyShadow)
                    .clip(RoundedCornerShape(99.dp))
                    .background(Color(0xF5FFFFFF))
                    .border(1.2.dp, SpecularBorder, RoundedCornerShape(99.dp))
                    .padding(start = 8.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text("Message Hermes…", color = InkMuted, fontSize = 14.sp) },
                    modifier = Modifier.weight(1f),
                    maxLines = 3,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        focusedBorderColor = Color.Transparent,
                        unfocusedBorderColor = Color.Transparent,
                        focusedTextColor = OceanInk,
                        unfocusedTextColor = OceanInk,
                        cursorColor = Violet
                    )
                )
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(if (!busy && input.isNotBlank()) PrismaticBrush else Brush.linearGradient(listOf(Color(0xFFE2ECF4), Color(0xFFE2ECF4))))
                        .clickable(enabled = !busy && input.isNotBlank()) {
                            val p = input
                            input = ""
                            sendPrompt(p)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (busy) "…" else "↑",
                        color = if (!busy && input.isNotBlank()) Color.White else InkMuted,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
            }
        }

        // Frosted History Overlay Drawer
        if (showHistory) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x441A3A52))
                    .clickable { showHistory = false }
                    .padding(start = 12.dp, top = 8.dp, bottom = 96.dp, end = 52.dp)
            ) {
                LiquidGlassCard(
                    modifier = Modifier
                        .fillMaxHeight()
                        .clickable(enabled = false) {},
                    containerColor = Color(0xF5FFFFFF)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            SectionKicker("CONVERSATIONS")
                            Text("History", fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, color = OceanInk)
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(99.dp))
                                .background(Color(0xFFE8F4F8))
                                .clickable { showHistory = false }
                                .padding(horizontal = 11.dp, vertical = 5.dp)
                        ) {
                            Text("✕", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = OceanInk)
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    if (loadingHistory) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(99.dp)), color = Violet)
                    } else if (threads.isEmpty()) {
                        Text("No past threads yet.", fontSize = 13.sp, color = InkMuted)
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(threads) { t ->
                                val active = t.id == threadId
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(18.dp))
                                        .background(if (active) VioletSoft else Color(0x88F3F6FA))
                                        .clickable { loadThread(t) }
                                        .padding(horizontal = 14.dp, vertical = 11.dp)
                                ) {
                                    Text(
                                        text = t.title,
                                        fontSize = 13.5.sp,
                                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                        color = if (active) VioletDeep else OceanInk,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ── Screen 4: Watch & Setup (Liquid Glass Numbered Cards + Watercolor Pairing Box) ─────────────
@Composable
private fun MobileWatchSettingsScreen(prefs: MedhaPrefs, api: MedhaApiClient, onUnpair: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var pairCode by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<String?>(null) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 108.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            LiquidGlassCard {
                SectionKicker("GALAXY WATCH ULTRA")
                Spacer(Modifier.height(2.dp))
                Text("Pair Your Watch", fontWeight = FontWeight.ExtraBold, fontSize = 20.sp, color = OceanInk)
                Spacer(Modifier.height(4.dp))
                Text("Generate a 6-digit code and enter it once on your watch app.", fontSize = 13.sp, color = InkSecondary)

                pairCode?.let { code ->
                    Spacer(Modifier.height(14.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(22.dp))
                            .background(SoftTintBrush)
                            .border(1.5.dp, Violet.copy(alpha = 0.35f), RoundedCornerShape(22.dp))
                            .padding(vertical = 18.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = code,
                            fontSize = 36.sp,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace,
                            color = OceanInk,
                            letterSpacing = 8.sp
                        )
                    }
                }

                status?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, fontSize = 12.sp, color = TealDeep, fontWeight = FontWeight.SemiBold)
                }

                Spacer(Modifier.height(14.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                        .shadow(10.dp, RoundedCornerShape(99.dp), ambientColor = Color(0x448B5CF6), spotColor = Color(0x448B5CF6))
                        .clip(RoundedCornerShape(99.dp))
                        .background(PrismaticBrush)
                        .clickable {
                            scope.launch {
                                runCatching { withContext(Dispatchers.IO) { api.createPairingCode("wearos") } }
                                    .onSuccess { pairCode = it; status = "Expires in 15 min · Hold Back 3s on watch to stop recordings." }
                                    .onFailure { status = "Error: ${it.message}" }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text("Generate Watch Pairing Code", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.5.sp)
                }
            }
        }

        item {
            LiquidGlassCard {
                SectionKicker("QUICK SETUP GUIDE")
                Spacer(Modifier.height(8.dp))
                SetupStepRow("01", "Developer Mode", "Watch Settings → About watch → Software info → tap Software version 7×.")
                HorizontalDivider(color = HairlineInk, modifier = Modifier.padding(vertical = 10.dp))
                SetupStepRow("02", "Wireless Debugging", "Developer options → turn on ADB debugging & Wireless debugging on same Wi-Fi.")
                HorizontalDivider(color = HairlineInk, modifier = Modifier.padding(vertical = 10.dp))
                SetupStepRow("03", "Install & Record", "Install medha-wear.apk via Wear Installer 2, pair above, and hold Back 3s to stop.")
            }
        }

        item {
            LiquidGlassCard {
                SectionKicker("CONNECTION")
                Spacer(Modifier.height(6.dp))
                Text(prefs.deviceName, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = OceanInk)
                Text(prefs.serverUrl, fontSize = 12.5.sp, fontFamily = FontFamily.Monospace, color = InkMuted)
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(prefs.serverUrl))) },
                        shape = RoundedCornerShape(99.dp)
                    ) { Text("Open Web App", color = OceanInk, fontWeight = FontWeight.SemiBold) }
                    TextButton(onClick = { prefs.clearPairing(); onUnpair() }) {
                        Text("Unpair Device", color = RoseDeep, fontWeight = FontWeight.SemiBold)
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
            color = VioletDeep
        )
        Column {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 14.sp, color = OceanInk)
            Text(desc, fontSize = 12.5.sp, color = InkSecondary, lineHeight = 18.sp)
        }
    }
}

// ── Lightweight Markdown -> Compose AnnotatedString Renderer (Blue · Orange · Yellow · Slate) ──
private fun renderComposeMarkdown(raw: String): AnnotatedString {
    val lines = raw.replace("\r\n", "\n").trim().split("\n")
    val numRegex = Regex("^(\\d+\\.\\s+)(.*)$")
    return buildAnnotatedString {
        lines.forEachIndexed { idx, line ->
            val trimmed = line.trim()
            val numMatch = numRegex.matchEntire(trimmed)
            when {
                trimmed.startsWith("### ") -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = 15.sp, color = OceanInk)) {
                        appendInlineMd(trimmed.removePrefix("### "))
                    }
                }
                trimmed.startsWith("## ") -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.ExtraBold, fontSize = 16.sp, color = TealDeep)) {
                        appendInlineMd(trimmed.removePrefix("## "))
                    }
                }
                trimmed.startsWith("# ") -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.ExtraBold, fontSize = 17.5.sp, color = DeepSlate)) {
                        appendInlineMd(trimmed.removePrefix("# "))
                    }
                }
                trimmed.startsWith("> ") -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.ExtraBold, color = Rose)) { append("▎ ") }
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = InkSecondary)) {
                        appendInlineMd(trimmed.removePrefix("> "))
                    }
                }
                trimmed.startsWith("- ") || trimmed.startsWith("* ") -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.ExtraBold, color = Violet)) { append("●  ") }
                    appendInlineMd(trimmed.drop(2))
                }
                numMatch != null -> {
                    withStyle(SpanStyle(fontWeight = FontWeight.ExtraBold, color = RoseDeep)) {
                        append(numMatch.groupValues[1])
                    }
                    appendInlineMd(numMatch.groupValues[2])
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
                withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = DeepSlate)) {
                    append(tok.substring(2, tok.length - 2))
                }
            }
            tok.startsWith("`") && tok.endsWith("`") -> {
                withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = TealSoft, color = TealDeep, fontSize = 13.sp)) {
                    append(" ${tok.substring(1, tok.length - 1)} ")
                }
            }
            tok.startsWith("*") && tok.endsWith("*") -> {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = InkSecondary)) {
                    append(tok.substring(1, tok.length - 1))
                }
            }
            else -> append(tok)
        }
        cursor = m.range.last + 1
    }
    if (cursor < text.length) append(text.substring(cursor))
}
