package com.madclip.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

private val Black = Color(0xFF000000)
private val Violet = Color(0xFF9D00FF)
private val VioletDeep = Color(0xFF8A2BE2)
private val Dim = Color(0xFF8A8A93)
private val Track = Color(0xFF1A1A1F)
private val Soft = Color(0xFFEDEDF2)
private val Sans = FontFamily.SansSerif   // troque por Inter via Google Fonts se quiser

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.Transparent.toArgb()),
            navigationBarStyle = SystemBarStyle.dark(Color.Transparent.toArgb())
        )
        setContent { MadClipTheme { MadClipScreen() } }
    }
}

@Composable
fun MadClipTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Violet, secondary = VioletDeep, onPrimary = Color.White,
            background = Black, surface = Black, onBackground = Soft, onSurface = Soft
        ),
        content = content
    )
}

@SuppressLint("BatteryLife")
@Composable
fun MadClipScreen() {
    val ctx = LocalContext.current
    val sp = remember { ctx.getSharedPreferences("madclip_prefs", Context.MODE_PRIVATE) }

    var presetIdx by remember { mutableIntStateOf(sp.getInt("preset", 1)) }
    var windowSec by remember { mutableIntStateOf(sp.getInt("window", 30)) }
    var bubbleOn by remember { mutableStateOf(sp.getBoolean("bubble", true)) }
    var recordFull by remember { mutableStateOf(sp.getBoolean("full", true)) }

    val recording by ScreenRecorderService.isRecording.collectAsState()
    val buffered by ScreenRecorderService.bufferedSeconds.collectAsState()
    val sysVol by ScreenRecorderService.systemVolume.collectAsState()
    val micVol by ScreenRecorderService.micVolume.collectAsState()
    val lastEvent by ScreenRecorderService.lastEvent.collectAsState()

    LaunchedEffect(Unit) {
        ScreenRecorderService.systemVolume.value = sp.getFloat("sysVol", 1f)
        ScreenRecorderService.micVolume.value = sp.getFloat("micVol", 1f)
        ScreenRecorderService.clipWindowSec.value = windowSec
    }

    // ── Fluxo de permissões + MediaProjection ──
    val projectionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val data = res.data
        if (res.resultCode == Activity.RESULT_OK && data != null) {
            val i = Intent(ctx, ScreenRecorderService::class.java)
                .setAction(ScreenRecorderService.ACTION_START)
                .putExtra(ScreenRecorderService.EXTRA_RESULT_CODE, res.resultCode)
                .putExtra(ScreenRecorderService.EXTRA_RESULT_DATA, data)
                .putExtra(ScreenRecorderService.EXTRA_PRESET, presetIdx)
                .putExtra(ScreenRecorderService.EXTRA_WINDOW_SEC, windowSec)
                .putExtra(ScreenRecorderService.EXTRA_BUBBLE, bubbleOn)
                .putExtra(ScreenRecorderService.EXTRA_RECORD_FULL, recordFull)
            ContextCompat.startForegroundService(ctx, i)
        }
    }
    fun launchProjection() {
        val mpm = ctx.getSystemService(MediaProjectionManager::class.java)
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        launchProjection()   // segue mesmo sem o microfone (grava só o áudio interno)
    }
    val overlayLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { }

    fun onRecordClick() {
        if (recording) {
            ctx.startService(Intent(ctx, ScreenRecorderService::class.java).setAction(ScreenRecorderService.ACTION_STOP))
            return
        }
        if (bubbleOn && !Settings.canDrawOverlays(ctx)) {
            overlayLauncher.launch(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))
            )
            return
        }
        val needed = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) launchProjection() else permLauncher.launch(needed.toTypedArray())
    }

    fun saveNow() {
        ctx.startService(Intent(ctx, ScreenRecorderService::class.java).setAction(ScreenRecorderService.ACTION_SAVE_CLIP))
    }

    val pm = remember { ctx.getSystemService(PowerManager::class.java) }
    val ignoringBattery = remember { pm.isIgnoringBatteryOptimizations(ctx.packageName) }

    Surface(color = Black, modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .systemBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Cabeçalho
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("MAD", fontFamily = Sans, fontWeight = FontWeight.Light, fontSize = 22.sp, letterSpacing = 6.sp, color = Soft)
                Text("CLIP", fontFamily = Sans, fontWeight = FontWeight.Medium, fontSize = 22.sp, letterSpacing = 6.sp, color = Violet)
            }

            Spacer(Modifier.height(36.dp))
            RecordButton(recording = recording, onClick = ::onRecordClick)
            Spacer(Modifier.height(16.dp))
            Text(
                if (recording) "GRAVANDO" else "PRONTO",
                fontFamily = Sans, fontSize = 12.sp, letterSpacing = 3.sp,
                color = if (recording) Violet else Dim
            )

            // Buffer
            Spacer(Modifier.height(28.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Buffer retroativo", fontFamily = Sans, fontSize = 13.sp, color = Dim)
                Text("${minOf(buffered, windowSec)}s / ${windowSec}s", fontFamily = Sans, fontSize = 13.sp, color = Soft)
            }
            Spacer(Modifier.height(8.dp))
            Box(Modifier.fillMaxWidth().height(2.dp).background(Track)) {
                Box(
                    Modifier
                        .fillMaxWidth((buffered.toFloat() / windowSec).coerceIn(0f, 1f))
                        .fillMaxHeight()
                        .background(Violet)
                )
            }

            Spacer(Modifier.height(20.dp))
            OutlinedButton(
                onClick = ::saveNow,
                enabled = recording,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, if (recording) Violet else Track)
            ) {
                Text(
                    "SALVAR ÚLTIMOS ${windowSec}s",
                    fontFamily = Sans, fontWeight = FontWeight.Medium, fontSize = 13.sp, letterSpacing = 2.sp,
                    color = if (recording) Violet else Dim
                )
            }
            lastEvent?.let {
                Spacer(Modifier.height(10.dp))
                Text(it, fontFamily = Sans, fontSize = 12.sp, color = Dim)
            }

            // Janela do clipe
            Section("Janela do clipe")
            Row(Modifier.fillMaxWidth()) {
                listOf(15, 30, 60).forEach { s ->
                    Segment("${s}s", windowSec == s, Modifier.weight(1f)) {
                        windowSec = s
                        ScreenRecorderService.clipWindowSec.value = s
                        sp.edit().putInt("window", s).apply()
                    }
                }
            }

            // Presets
            Section("Qualidade")
            RecordingPreset.values().forEachIndexed { idx, p ->
                PresetRow(p, selected = idx == presetIdx, enabled = !recording) {
                    presetIdx = idx
                    sp.edit().putInt("preset", idx).apply()
                }
            }

            // Áudio
            Section("Áudio")
            VolumeSlider("Sistema", sysVol) {
                ScreenRecorderService.systemVolume.value = it
                sp.edit().putFloat("sysVol", it).apply()
            }
            Spacer(Modifier.height(8.dp))
            VolumeSlider("Microfone", micVol) {
                ScreenRecorderService.micVolume.value = it
                sp.edit().putFloat("micVol", it).apply()
            }

            // Opções
            Section("Opções")
            SwitchRow("Bolha flutuante", bubbleOn, enabled = !recording) {
                bubbleOn = it; sp.edit().putBoolean("bubble", it).apply()
            }
            SwitchRow("Salvar gravação completa", recordFull, enabled = !recording) {
                recordFull = it; sp.edit().putBoolean("full", it).apply()
            }

            if (!ignoringBattery) {
                Spacer(Modifier.height(16.dp))
                Text(
                    "Desativar otimização de bateria",
                    fontFamily = Sans, fontSize = 13.sp, color = Violet,
                    modifier = Modifier
                        .clickable {
                            ctx.startActivity(
                                Intent(
                                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:${ctx.packageName}")
                                )
                            )
                        }
                        .padding(vertical = 8.dp)
                )
            }
            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
private fun RecordButton(recording: Boolean, onClick: () -> Unit) {
    val pulse by rememberInfiniteTransition(label = "pulse").animateFloat(
        initialValue = 0.35f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "alpha"
    )
    Box(
        modifier = Modifier
            .size(148.dp)
            .alpha(if (recording) pulse else 1f)
            .border(2.dp, Violet, CircleShape)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            Modifier
                .size(56.dp)
                .background(Violet, if (recording) RoundedCornerShape(12.dp) else CircleShape)
        )
    }
}

@Composable
private fun Section(title: String) {
    Spacer(Modifier.height(32.dp))
    Text(
        title.uppercase(),
        fontFamily = Sans, fontSize = 11.sp, letterSpacing = 3.sp, color = Dim,
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(Modifier.height(12.dp))
}

@Composable
private fun Segment(label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier = modifier.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            label, fontFamily = Sans, fontSize = 18.sp,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Light,
            color = if (selected) Violet else Dim,
            modifier = Modifier.padding(vertical = 10.dp)
        )
        Box(Modifier.fillMaxWidth().height(2.dp).background(if (selected) Violet else Track))
    }
}

@Composable
private fun PresetRow(preset: RecordingPreset, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.4f)
            .clickable(enabled = enabled, interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(14.dp)
                .border(1.5.dp, if (selected) Violet else Dim, CircleShape)
                .padding(3.dp)
                .background(if (selected) Violet else Color.Transparent, CircleShape)
        )
        Spacer(Modifier.width(16.dp))
        Column {
            Text(
                preset.label, fontFamily = Sans, fontSize = 16.sp,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                color = if (selected) Soft else Dim
            )
            Text(preset.description, fontFamily = Sans, fontSize = 12.sp, color = Dim)
        }
    }
}

@Composable
private fun VolumeSlider(label: String, value: Float, onChange: (Float) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, fontFamily = Sans, fontSize = 14.sp, color = Soft)
            Text("${(value * 100).roundToInt()}%", fontFamily = Sans, fontSize = 14.sp, color = Violet)
        }
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = 0f..1.5f,
            colors = SliderDefaults.colors(
                thumbColor = Violet,
                activeTrackColor = Violet,
                inactiveTrackColor = Track
            )
        )
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontFamily = Sans, fontSize = 15.sp, color = if (enabled) Soft else Dim)
        Switch(
            checked = checked, onCheckedChange = onChange, enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Black, checkedTrackColor = Violet, checkedBorderColor = Violet,
                uncheckedThumbColor = Dim, uncheckedTrackColor = Track, uncheckedBorderColor = Color(0xFF333340)
            )
        )
    }
}
