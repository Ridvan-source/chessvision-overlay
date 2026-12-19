package com.chessvision.analyzer.ui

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
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.chessvision.analyzer.data.AnalysisRepository
import com.chessvision.analyzer.data.AnalysisState
import com.chessvision.analyzer.data.AppThemeMode
import com.chessvision.analyzer.data.ArrowBadgeMode
import com.chessvision.analyzer.data.BoardThemeConfig
import com.chessvision.analyzer.data.BoardThemePreset
import com.chessvision.analyzer.data.EngineConfig
import com.chessvision.analyzer.data.EvalBarMode
import com.chessvision.analyzer.data.OpeningPreference
import com.chessvision.analyzer.data.PlayStyle
import com.chessvision.analyzer.data.ServiceCommand
import com.chessvision.analyzer.data.SpeedPreset
import com.chessvision.analyzer.data.StrengthMode
import com.chessvision.analyzer.data.VisualConfig
import com.chessvision.analyzer.service.ScreenCaptureService
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val visualCfg by viewModel.visualConfig.collectAsStateWithLifecycle()
            val isDark = isDarkThemeActive(this, visualCfg.appThemeMode)
            ChessVisionTheme(
                themeMode = visualCfg.appThemeMode,
                dynamicColorEnabled = visualCfg.dynamicColorEnabled
            ) {
                val barColor = MaterialTheme.colorScheme.surface.toArgb()
                DisposableEffect(visualCfg.fullScreenMode, isDark, barColor) {
                    @Suppress("DEPRECATION")
                    window.statusBarColor = barColor
                    @Suppress("DEPRECATION")
                    window.navigationBarColor = barColor
                    window.decorView.setBackgroundColor(barColor)
                    val controller = WindowCompat.getInsetsController(window, window.decorView)
                    controller.isAppearanceLightStatusBars = !isDark
                    controller.isAppearanceLightNavigationBars = !isDark
                    if (visualCfg.fullScreenMode) {
                        controller.systemBarsBehavior =
                            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        controller.hide(WindowInsetsCompat.Type.systemBars())
                    } else {
                        controller.show(WindowInsetsCompat.Type.systemBars())
                    }
                    onDispose {}
                }
                SettingsScreen(viewModel = viewModel)
            }
        }
    }
}

@SuppressLint("BatteryLife")
@Composable
private fun SettingsScreen(viewModel: MainViewModel) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val state by viewModel.analysisState.collectAsStateWithLifecycle()
    val engineCfg by viewModel.engineConfig.collectAsStateWithLifecycle()
    val visualCfg by viewModel.visualConfig.collectAsStateWithLifecycle()
    val themeCfg by viewModel.themeConfig.collectAsStateWithLifecycle()
    val manualTest by viewModel.manualTest.collectAsStateWithLifecycle()

    var selectedTab by remember { mutableIntStateOf(0) }
    var hasOverlayPerm by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var hasNotifPerm by remember { mutableStateOf(checkNotificationPermission(context)) }
    var isBatteryExempt by remember { mutableStateOf(checkBatteryOptimization(context)) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasOverlayPerm = Settings.canDrawOverlays(context)
                hasNotifPerm = checkNotificationPermission(context)
                isBatteryExempt = checkBatteryOptimization(context)
                viewModel.refreshDiagnostics()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> hasNotifPerm = granted }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_START
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_DATA, result.data)
            }
            context.startForegroundService(intent)
        }
    }

    val templateGalleryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? -> uri?.let { viewModel.extractTemplatesFromUri(it) } }

    val startCapture = {
        val mp = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mp.createScreenCaptureIntent())
    }

    Scaffold(containerColor = MaterialTheme.colorScheme.surface) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header Utama
            HeaderSection(state = state, engineCfg = engineCfg)

            // Tombol Mulai / Stop Cepat
            CaptureActionBar(
                isRunning = state.isServiceRunning,
                canStart = hasOverlayPerm && hasNotifPerm,
                onStart = startCapture,
                onStop = { AnalysisRepository.sendCommand(ServiceCommand.StopService) },
                onCalibrate = { AnalysisRepository.sendCommand(ServiceCommand.OpenManualCalibration) }
            )

            // Segmented 3 Tab
            SegmentedTabs(
                tabs = listOf("Mesin & Gaya", "Papan & Visual", "Lisensi"),
                selectedIndex = selectedTab,
                onSelect = { selectedTab = it }
            )

            when (selectedTab) {
                0 -> EngineAndStyleTab(
                    state = state,
                    engineCfg = engineCfg,
                    onUpdateEngine = viewModel::updateEngineConfig
                )
                1 -> BoardAndVisualTab(
                    state = state,
                    engineCfg = engineCfg,
                    visualCfg = visualCfg,
                    themeCfg = themeCfg,
                    onUpdateEngine = viewModel::updateEngineConfig,
                    onUpdateVisual = viewModel::updateVisualConfig,
                    onUpdateTheme = viewModel::updateThemeConfig,
                    onResetTheme = viewModel::resetDefaultGreenTheme,
                    onExtractTemplates = { templateGalleryLauncher.launch("image/*") },
                    onResetTemplates = viewModel::resetLocalTemplates
                )
                2 -> LicenseAndSystemTab(
                    state = state,
                    manualTest = manualTest,
                    hasOverlayPerm = hasOverlayPerm,
                    hasNotifPerm = hasNotifPerm,
                    isBatteryExempt = isBatteryExempt,
                    onGrantOverlay = {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}")
                            )
                        )
                    },
                    onGrantNotif = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    onGrantBattery = {
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                    data = Uri.parse("package:${context.packageName}")
                                }
                            )
                        }
                    },
                    onStartCapture = startCapture,
                    onAnalyzeFen = viewModel::analyzeManualFen
                )
            }

            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun HeaderSection(state: AnalysisState, engineCfg: EngineConfig) {
    val caps = state.uciCapabilities
    val strengthBadge = when (engineCfg.strengthMode) {
        StrengthMode.MAX -> "Max"
        StrengthMode.ELO -> "Elo ${engineCfg.targetElo.coerceIn(caps.uciEloMin, caps.uciEloMax)}"
        StrengthMode.SKILL_LEVEL -> "Skill ${engineCfg.skillLevel}"
    }
    val subtitle = "${caps.engineName} · ${engineCfg.threads}T/${engineCfg.hashMb}MB · $strengthBadge"

    val colorScheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "Pengaturan ChessVision",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = colorScheme.onSurface
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        // Status Bar Pill
        Surface(
            shape = CircleShape,
            color = colorScheme.surfaceContainer,
            border = BorderStroke(0.5.dp, colorScheme.outlineVariant.copy(alpha = 0.5f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    state.isServiceRunning && !state.isPaused -> colorScheme.primary
                                    state.diagnostics.stockfishAvailable -> ArrowPalette.Warning
                                    else -> colorScheme.error
                                }
                            )
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (state.isBoardLocked) {
                            "Papan ${state.validCellsCount}/64 · ${state.statusMessage}"
                        } else {
                            state.statusMessage
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(colorScheme.primaryContainer)
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = strengthBadge,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = colorScheme.onPrimaryContainer
                    )
                }
            }
        }
    }
}

@Composable
private fun CaptureActionBar(
    isRunning: Boolean,
    canStart: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onCalibrate: () -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (!isRunning) {
            Button(
                modifier = Modifier.weight(1f),
                enabled = canStart,
                colors = ButtonDefaults.buttonColors(
                    containerColor = colorScheme.primary,
                    contentColor = colorScheme.onPrimary
                ),
                shape = CircleShape,
                onClick = onStart
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text(if (canStart) "Mulai Overlay" else "Aktifkan Izin di Tab Lisensi", fontWeight = FontWeight.SemiBold)
            }
        } else {
            Button(
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colorScheme.error,
                    contentColor = colorScheme.onError
                ),
                shape = CircleShape,
                onClick = onStop
            ) {
                Icon(Icons.Default.Stop, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("Hentikan Overlay", fontWeight = FontWeight.SemiBold)
            }
            OutlinedButton(
                shape = CircleShape,
                border = BorderStroke(1.dp, colorScheme.outlineVariant),
                onClick = onCalibrate
            ) {
                Text("Kalibrasi", color = colorScheme.onSurface)
            }
        }
    }
}

@Composable
private fun EngineAndStyleTab(
    state: AnalysisState,
    engineCfg: EngineConfig,
    onUpdateEngine: ((EngineConfig) -> EngineConfig) -> Unit
) {
    val caps = state.uciCapabilities
    val colorScheme = MaterialTheme.colorScheme

    // Kartu Engine & Kecepatan
    SlateCard(title = "Engine", subtitle = "${caps.engineName} · ${if (state.diagnostics.stockfishAvailable) "Siap" else "Belum tersedia"}") {
        Text(
            text = "Preset Kecepatan",
            style = MaterialTheme.typography.labelMedium,
            color = colorScheme.onSurfaceVariant
        )
        // Tata rapi 2+2+1 agar tidak pernah tertekuk vertikal
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(SpeedPreset.ULTRA_FAST, SpeedPreset.FAST).forEach { preset ->
                SelectChip(
                    modifier = Modifier.weight(1f),
                    label = preset.label,
                    selected = engineCfg.speedPreset == preset,
                    onClick = {
                        onUpdateEngine {
                            it.copy(
                                speedPreset = preset,
                                useMoveTime = preset.useMoveTime,
                                moveTimeMs = preset.moveTimeMs,
                                depth = preset.depth
                            )
                        }
                    }
                )
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(SpeedPreset.BALANCED, SpeedPreset.DEEP).forEach { preset ->
                SelectChip(
                    modifier = Modifier.weight(1f),
                    label = preset.label,
                    selected = engineCfg.speedPreset == preset,
                    onClick = {
                        onUpdateEngine {
                            it.copy(
                                speedPreset = preset,
                                useMoveTime = preset.useMoveTime,
                                moveTimeMs = preset.moveTimeMs,
                                depth = preset.depth
                            )
                        }
                    }
                )
            }
        }
        SelectChip(
            modifier = Modifier.fillMaxWidth(),
            label = SpeedPreset.CUSTOM_DEPTH.label,
            selected = engineCfg.speedPreset == SpeedPreset.CUSTOM_DEPTH,
            onClick = {
                val preset = SpeedPreset.CUSTOM_DEPTH
                onUpdateEngine {
                    it.copy(
                        speedPreset = preset,
                        useMoveTime = preset.useMoveTime,
                        moveTimeMs = preset.moveTimeMs,
                        depth = preset.depth
                    )
                }
            }
        )

        if (!engineCfg.useMoveTime) {
            Text(
                text = "Depth Manual: ${engineCfg.depth}",
                style = MaterialTheme.typography.labelMedium,
                color = colorScheme.onSurface
            )
            EmeraldSlider(
                value = engineCfg.depth.toFloat(),
                range = 6f..22f,
                steps = 15,
                onValueChange = { v -> onUpdateEngine { it.copy(depth = v.roundToInt()) } }
            )
        }

        Text(
            text = "Threads (default 2T optimal untuk big.LITTLE)",
            style = MaterialTheme.typography.labelMedium,
            color = colorScheme.onSurfaceVariant
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(1, 2, 3, 4).forEach { t ->
                SelectChip(
                    modifier = Modifier.weight(1f),
                    label = "${t}T",
                    selected = engineCfg.threads == t,
                    onClick = { onUpdateEngine { it.copy(threads = t) } }
                )
            }
        }

        Text(
            text = "Hash Memori",
            style = MaterialTheme.typography.labelMedium,
            color = colorScheme.onSurfaceVariant
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(32, 64, 128).forEach { h ->
                SelectChip(
                    modifier = Modifier.weight(1f),
                    label = "$h MB",
                    selected = engineCfg.hashMb == h,
                    onClick = { onUpdateEngine { it.copy(hashMb = h) } }
                )
            }
        }
    }

    // Kartu Target Kekuatan
    SlateCard(title = "Target Kekuatan", subtitle = "Membaca batas resmi UCI_Elo dari respons `uci` Stockfish") {
        ToggleRow(
            title = "Mode Max",
            subtitle = "Kekuatan penuh tanpa pembatasan Elo/Skill",
            checked = engineCfg.strengthMode == StrengthMode.MAX,
            onCheckedChange = { isMax ->
                onUpdateEngine {
                    it.copy(strengthMode = if (isMax) StrengthMode.MAX else StrengthMode.ELO)
                }
            }
        )

        AnimatedVisibility(visible = engineCfg.strengthMode != StrengthMode.MAX) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SelectChip(
                        modifier = Modifier.weight(1f),
                        label = "Batasi Elo",
                        selected = engineCfg.strengthMode == StrengthMode.ELO,
                        onClick = { onUpdateEngine { it.copy(strengthMode = StrengthMode.ELO) } }
                    )
                    SelectChip(
                        modifier = Modifier.weight(1f),
                        label = "Skill Level (0–20)",
                        selected = engineCfg.strengthMode == StrengthMode.SKILL_LEVEL,
                        onClick = { onUpdateEngine { it.copy(strengthMode = StrengthMode.SKILL_LEVEL) } }
                    )
                }

                if (engineCfg.strengthMode == StrengthMode.ELO) {
                    val minElo = caps.uciEloMin.toFloat()
                    val maxElo = caps.uciEloMax.toFloat().coerceAtLeast(minElo + 1f)
                    val curElo = engineCfg.targetElo.coerceIn(caps.uciEloMin, caps.uciEloMax)
                    Text(
                        text = "Target Elo: $curElo (rentang Stockfish: ${caps.uciEloMin}–${caps.uciEloMax})",
                        style = MaterialTheme.typography.labelMedium,
                        color = colorScheme.primary
                    )
                    EmeraldSlider(
                        value = curElo.toFloat(),
                        range = minElo..maxElo,
                        onValueChange = { v -> onUpdateEngine { it.copy(targetElo = v.roundToInt()) } }
                    )
                } else {
                    Text(
                        text = "Skill Level: ${engineCfg.skillLevel} (${caps.skillLevelMin}–${caps.skillLevelMax})",
                        style = MaterialTheme.typography.labelMedium,
                        color = colorScheme.primary
                    )
                    EmeraldSlider(
                        value = engineCfg.skillLevel.toFloat(),
                        range = caps.skillLevelMin.toFloat()..caps.skillLevelMax.toFloat(),
                        steps = (caps.skillLevelMax - caps.skillLevelMin - 1).coerceAtLeast(0),
                        onValueChange = { v -> onUpdateEngine { it.copy(skillLevel = v.roundToInt()) } }
                    )
                }
            }
        }
    }

    // Kartu Gaya Main (Grid 2x2)
    SlateCard(title = "Gaya Main", subtitle = engineCfg.playStyle.shortDesc) {
        val styles = PlayStyle.entries
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            styles.take(2).forEach { style ->
                StyleGridTile(
                    modifier = Modifier.weight(1f),
                    style = style,
                    selected = engineCfg.playStyle == style,
                    onClick = { onUpdateEngine { it.copy(playStyle = style) } }
                )
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            styles.drop(2).forEach { style ->
                StyleGridTile(
                    modifier = Modifier.weight(1f),
                    style = style,
                    selected = engineCfg.playStyle == style,
                    onClick = { onUpdateEngine { it.copy(playStyle = style) } }
                )
            }
        }
    }

    // Kartu Select Opening (Tabel Lokal)
    var openingMenuOpen by remember { mutableStateOf(false) }
    SlateCard(title = "Select Opening", subtitle = "Prioritas penanda teori dari tabel opening lokal (offline)") {
        Box(modifier = Modifier.fillMaxWidth()) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { openingMenuOpen = true },
                shape = RoundedCornerShape(18.dp),
                color = colorScheme.surfaceContainer,
                border = BorderStroke(0.5.dp, colorScheme.outlineVariant.copy(alpha = 0.6f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = engineCfg.preferredOpening.label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colorScheme.onSurface
                    )
                    Icon(
                        imageVector = if (openingMenuOpen) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                        contentDescription = null,
                        tint = colorScheme.primary
                    )
                }
            }
            DropdownMenu(
                expanded = openingMenuOpen,
                onDismissRequest = { openingMenuOpen = false },
                modifier = Modifier.background(colorScheme.surfaceContainerHigh)
            ) {
                OpeningPreference.entries.forEach { pref ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = pref.label,
                                color = if (engineCfg.preferredOpening == pref) {
                                    colorScheme.primary
                                } else {
                                    colorScheme.onSurface
                                }
                            )
                        },
                        onClick = {
                            onUpdateEngine { it.copy(preferredOpening = pref) }
                            openingMenuOpen = false
                        }
                    )
                }
            }
        }
    }

    // Kartu Kalibrasi Manusia
    SlateCard(
        title = "Kalibrasi Manusia",
        subtitle = if (engineCfg.humanCalibrationEnabled) {
            "Variasi aman ${engineCfg.humanCalibrationPct}% ke kandidat PV 2–3"
        } else {
            "Mati · variasi aman tanpa blunder"
        }
    ) {
        ToggleRow(
            title = "Aktifkan variasi manusiawi",
            subtitle = "Probabilitas memilih PV 2–3 aman (≤0.30 pion)",
            checked = engineCfg.humanCalibrationEnabled,
            onCheckedChange = { enabled -> onUpdateEngine { it.copy(humanCalibrationEnabled = enabled) } }
        )
        if (engineCfg.humanCalibrationEnabled) {
            Text(
                text = "Tingkat Variasi: ${engineCfg.humanCalibrationPct}%",
                style = MaterialTheme.typography.labelMedium,
                color = colorScheme.primary
            )
            EmeraldSlider(
                value = engineCfg.humanCalibrationPct.toFloat(),
                range = 0f..50f,
                onValueChange = { v -> onUpdateEngine { it.copy(humanCalibrationPct = v.roundToInt()) } }
            )
        }
    }
}

@Composable
private fun BoardAndVisualTab(
    state: AnalysisState,
    engineCfg: EngineConfig,
    visualCfg: VisualConfig,
    themeCfg: BoardThemeConfig,
    onUpdateEngine: ((EngineConfig) -> EngineConfig) -> Unit,
    onUpdateVisual: ((VisualConfig) -> VisualConfig) -> Unit,
    onUpdateTheme: ((BoardThemeConfig) -> BoardThemeConfig) -> Unit,
    onResetTheme: () -> Unit,
    onExtractTemplates: () -> Unit,
    onResetTemplates: () -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme

    // Kartu Panah
    SlateCard(title = "Panah MultiPV", subtitle = "Stepper jumlah panah 1–5 & mode badge") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Jumlah panah", style = MaterialTheme.typography.bodyMedium, color = colorScheme.onSurface)
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = { onUpdateEngine { it.copy(multiPv = (it.multiPv - 1).coerceAtLeast(1)) } }
                ) {
                    Icon(Icons.Default.Remove, contentDescription = "Kurangi", tint = colorScheme.primary)
                }
                Text(
                    text = "${engineCfg.multiPv}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 8.dp)
                )
                IconButton(
                    onClick = { onUpdateEngine { it.copy(multiPv = (it.multiPv + 1).coerceAtMost(5)) } }
                ) {
                    Icon(Icons.Default.Add, contentDescription = "Tambah", tint = colorScheme.primary)
                }
            }
        }

        // Legenda warna MultiPV 1..5 (selaras dengan panah kontras tinggi di papan)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            LegendDot("1 Utama", ArrowPalette.Pv1)
            LegendDot("2 Biru", ArrowPalette.Pv2)
            LegendDot("3 Kuning", ArrowPalette.Pv3)
            LegendDot("4 Oranye", ArrowPalette.Pv4)
            LegendDot("5 Ungu", ArrowPalette.Pv5)
        }

        Text(
            text = "Label Badge pada Panah",
            style = MaterialTheme.typography.labelMedium,
            color = colorScheme.onSurfaceVariant
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ArrowBadgeMode.entries.forEach { mode ->
                SelectChip(
                    modifier = Modifier.weight(1f),
                    label = mode.label,
                    selected = visualCfg.arrowBadgeMode == mode,
                    onClick = { onUpdateVisual { it.copy(arrowBadgeMode = mode) } }
                )
            }
        }
    }

    // Kartu Tampilan & Kontrol
    SlateCard(title = "Tampilan & Kontrol", subtitle = "Hint, layar penuh, giliran, orientasi, dan kalibrasi") {
        ToggleRow(
            title = "Hint (panah)",
            subtitle = "Tampilkan panah langkah terbaik di overlay",
            checked = state.arrowsVisible,
            onCheckedChange = { want ->
                if (want != state.arrowsVisible) AnalysisRepository.sendCommand(ServiceCommand.ToggleArrows)
            }
        )
        ToggleRow(
            title = "Layar penuh",
            subtitle = "Sembunyikan system bar saat membuka pengaturan",
            checked = visualCfg.fullScreenMode,
            onCheckedChange = { fs -> onUpdateVisual { it.copy(fullScreenMode = fs) } }
        )
        ToggleRow(
            title = "Grid Debug 8×8",
            subtitle = "Tampilkan bounding box & label pojok a8–h1",
            checked = state.showDebugGrid,
            onCheckedChange = { want ->
                if (want != state.showDebugGrid) AnalysisRepository.sendCommand(ServiceCommand.ToggleDebugGrid)
            }
        )

        Text("Tema Aplikasi", style = MaterialTheme.typography.labelMedium, color = colorScheme.onSurfaceVariant)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppThemeMode.entries.forEach { mode ->
                SelectChip(
                    modifier = Modifier.weight(1f),
                    label = mode.label,
                    selected = visualCfg.appThemeMode == mode,
                    onClick = { onUpdateVisual { it.copy(appThemeMode = mode) } }
                )
            }
        }
        ToggleRow(
            title = "Warna Dinamis (Material You)",
            subtitle = "Ikuti palet warna wallpaper perangkat (Android 12+)",
            checked = visualCfg.dynamicColorEnabled,
            onCheckedChange = { enabled -> onUpdateVisual { it.copy(dynamicColorEnabled = enabled) } }
        )

        Text("Giliran Jalan", style = MaterialTheme.typography.labelMedium, color = colorScheme.onSurfaceVariant)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SelectChip(Modifier.weight(1f), "Auto", state.turnOverride == null) {
                AnalysisRepository.sendCommand(ServiceCommand.SetTurnOverride(null))
            }
            SelectChip(Modifier.weight(1f), "Putih", state.turnOverride == 'w') {
                AnalysisRepository.sendCommand(ServiceCommand.SetTurnOverride('w'))
            }
            SelectChip(Modifier.weight(1f), "Hitam", state.turnOverride == 'b') {
                AnalysisRepository.sendCommand(ServiceCommand.SetTurnOverride('b'))
            }
        }

        Text("Orientasi Papan", style = MaterialTheme.typography.labelMedium, color = colorScheme.onSurfaceVariant)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SelectChip(Modifier.weight(1f), "Auto", state.manualFlipOverride == null) {
                AnalysisRepository.sendCommand(ServiceCommand.SetFlipOverride(null))
            }
            SelectChip(Modifier.weight(1f), "Putih", state.manualFlipOverride == false) {
                AnalysisRepository.sendCommand(ServiceCommand.SetFlipOverride(false))
            }
            SelectChip(Modifier.weight(1f), "Hitam", state.manualFlipOverride == true) {
                AnalysisRepository.sendCommand(ServiceCommand.SetFlipOverride(true))
            }
        }

        Text(
            text = "Status Grid: ${if (state.isManualCalibration) "Manual" else "Auto"}" +
                if (state.boardRect != null) " (${state.validCellsCount}/64)" else " (belum terkunci)",
            style = MaterialTheme.typography.labelMedium,
            color = if (state.isManualCalibration) colorScheme.primary else colorScheme.onSurfaceVariant
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                modifier = Modifier.weight(1f),
                enabled = state.isServiceRunning,
                border = BorderStroke(1.dp, colorScheme.outlineVariant),
                shape = CircleShape,
                onClick = { AnalysisRepository.sendCommand(ServiceCommand.OpenManualCalibration) }
            ) {
                Text(
                    text = if (state.isServiceRunning) "Kalibrasi Manual" else "Kalibrasi (Aktifkan dulu)",
                    color = colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            OutlinedButton(
                enabled = state.isServiceRunning && state.isManualCalibration,
                border = BorderStroke(
                    1.dp,
                    if (state.isManualCalibration) colorScheme.primary else colorScheme.outlineVariant
                ),
                shape = CircleShape,
                onClick = { AnalysisRepository.sendCommand(ServiceCommand.UseAutoCalibration) }
            ) {
                Text(
                    text = "Pakai Auto",
                    color = if (state.isManualCalibration) colorScheme.primary else colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }
    }

    // Kartu Bar Evaluasi & Opening
    SlateCard(title = "Bar Evaluasi & Opening", subtitle = "Eval bar, deteksi teori lokal, dan ancaman lawan") {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EvalBarMode.entries.forEach { mode ->
                SelectChip(
                    modifier = Modifier.weight(1f),
                    label = mode.label,
                    selected = visualCfg.evalBarMode == mode,
                    onClick = { onUpdateVisual { it.copy(evalBarMode = mode) } }
                )
            }
        }
        ToggleRow(
            title = "Nama opening",
            subtitle = "Deteksi nama opening dari tabel lokal (offline)",
            checked = visualCfg.showOpeningName,
            onCheckedChange = { show -> onUpdateVisual { it.copy(showOpeningName = show) } }
        )
        ToggleRow(
            title = "Opponent Threat Detector",
            subtitle = "Highlight merah tipis pada bidak sendiri yang sedang diserang",
            checked = visualCfg.showThreatDetector,
            onCheckedChange = { show -> onUpdateVisual { it.copy(showThreatDetector = show) } }
        )
    }

    // Kartu Tema Papan & Template Neo
    var lightHex by remember(themeCfg.lightSquareColor) { mutableStateOf(themeCfg.toHex(themeCfg.lightSquareColor)) }
    var darkHex by remember(themeCfg.darkSquareColor) { mutableStateOf(themeCfg.toHex(themeCfg.darkSquareColor)) }
    val activeLight = state.detectedPalette?.lightColor ?: themeCfg.lightSquareColor
    val activeDark = state.detectedPalette?.darkColor ?: themeCfg.darkSquareColor
    val activePaletteLabel = state.detectedPalette?.summary()
        ?: "${themeCfg.preset.label} (${themeCfg.toHex(activeLight)} / ${themeCfg.toHex(activeDark)})"

    SlateCard(
        title = "Tema Papan & Template Neo",
        subtitle = if (state.diagnostics.templatesAvailable) {
            "Template aktif: ${state.diagnostics.templateSource}"
        } else {
            "Template belum lengkap / versi lama"
        }
    ) {
        Text(
            text = "Preset Warna Papan",
            style = MaterialTheme.typography.labelMedium,
            color = colorScheme.onSurfaceVariant
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                BoardThemePreset.AUTO,
                BoardThemePreset.GREEN,
                BoardThemePreset.BROWN
            ).forEach { preset ->
                SelectChip(
                    modifier = Modifier.weight(1f),
                    label = preset.label,
                    selected = themeCfg.preset == preset,
                    onClick = { onUpdateTheme { it.withPreset(preset) } }
                )
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                BoardThemePreset.BLUE,
                BoardThemePreset.PURPLE,
                BoardThemePreset.GRAY,
                BoardThemePreset.CUSTOM
            ).forEach { preset ->
                SelectChip(
                    modifier = Modifier.weight(1f),
                    label = preset.label,
                    selected = themeCfg.preset == preset,
                    onClick = { onUpdateTheme { it.withPreset(preset) } }
                )
            }
        }

        // Live swatch preview (2 lingkaran warna papan aktif/terdeteksi)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = CircleShape,
            color = colorScheme.surfaceContainer,
            border = BorderStroke(0.5.dp, colorScheme.outlineVariant.copy(alpha = 0.5f))
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(Color(activeLight))
                        .border(1.dp, colorScheme.outlineVariant, CircleShape)
                )
                Box(
                    modifier = Modifier
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(Color(activeDark))
                        .border(1.dp, colorScheme.outlineVariant, CircleShape)
                )
                Text(
                    text = "Tema: $activePaletteLabel",
                    style = MaterialTheme.typography.labelMedium,
                    color = colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        AnimatedVisibility(visible = themeCfg.preset == BoardThemePreset.CUSTOM) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(16.dp),
                    value = lightHex,
                    onValueChange = { hex ->
                        lightHex = hex
                        onUpdateTheme {
                            it.copy(
                                preset = BoardThemePreset.CUSTOM,
                                lightSquareColor = BoardThemeConfig.parseHexOrDefault(hex, it.lightSquareColor)
                            )
                        }
                    },
                    label = { Text("Petak Terang") },
                    singleLine = true
                )
                OutlinedTextField(
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(16.dp),
                    value = darkHex,
                    onValueChange = { hex ->
                        darkHex = hex
                        onUpdateTheme {
                            it.copy(
                                preset = BoardThemePreset.CUSTOM,
                                darkSquareColor = BoardThemeConfig.parseHexOrDefault(hex, it.darkSquareColor)
                            )
                        }
                    },
                    label = { Text("Petak Gelap") },
                    singleLine = true
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Toleransi RGB: ±${themeCfg.colorTolerance}", style = MaterialTheme.typography.labelMedium, color = colorScheme.onSurfaceVariant)
            TextButton(onClick = onResetTheme) {
                Text("Otomatis", color = colorScheme.primary)
            }
        }
        EmeraldSlider(
            value = themeCfg.colorTolerance.toFloat(),
            range = 10f..35f,
            onValueChange = { v -> onUpdateTheme { it.copy(colorTolerance = v.roundToInt()) } }
        )

        OutlinedButton(
            modifier = Modifier.fillMaxWidth(),
            border = BorderStroke(1.dp, colorScheme.primary.copy(alpha = 0.6f)),
            shape = CircleShape,
            onClick = onExtractTemplates
        ) {
            Text("Ekstrak 12 Template Neo (Posisi Awal)", color = colorScheme.primary)
        }
        TextButton(modifier = Modifier.fillMaxWidth(), onClick = onResetTemplates) {
            Text("Hapus / Reset Template Lokal", color = colorScheme.error)
        }
    }
}

@Composable
private fun LicenseAndSystemTab(
    state: AnalysisState,
    manualTest: ManualTestResult,
    hasOverlayPerm: Boolean,
    hasNotifPerm: Boolean,
    isBatteryExempt: Boolean,
    onGrantOverlay: () -> Unit,
    onGrantNotif: () -> Unit,
    onGrantBattery: () -> Unit,
    onStartCapture: () -> Unit,
    onAnalyzeFen: (String) -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    // Checklist Izin Android
    SlateCard(title = "Checklist Izin Android", subtitle = "Diperlukan agar overlay & MediaProjection berjalan stabil") {
        PermissionRow("Overlay Layar (SYSTEM_ALERT_WINDOW)", hasOverlayPerm, onGrantOverlay)
        PermissionRow("Notifikasi Foreground (Android 13+)", hasNotifPerm, onGrantNotif)
        PermissionRow("Bebas Optimasi Baterai", isBatteryExempt, onGrantBattery)
        PermissionRow(
            title = "MediaProjection (Screen Capture)",
            granted = state.isServiceRunning,
            actionLabel = if (state.isServiceRunning) "Aktif" else "Mulai",
            onGrant = { if (!state.isServiceRunning && hasOverlayPerm && hasNotifPerm) onStartCapture() }
        )
    }

    // Diagnostik Binary & Template v2
    SlateCard(title = "Diagnostik Sistem", subtitle = "Status native binary & validasi schema template") {
        StatusDiagRow(
            ok = state.diagnostics.stockfishAvailable,
            title = if (state.diagnostics.stockfishAvailable) "Stockfish UCI Siap (arm64-v8a)" else "Stockfish Belum Tersedia",
            detail = state.diagnostics.stockfishError ?: state.diagnostics.stockfishPath
        )
        StatusDiagRow(
            ok = state.diagnostics.templatesAvailable,
            title = if (state.diagnostics.templatesAvailable) "Template 12 Bidak Neo v2 Siap" else "Template Bidak Belum Siap",
            detail = if (state.diagnostics.templatesAvailable) {
                state.diagnostics.templateSource
            } else {
                state.diagnostics.missingTemplates.joinToString(", ")
            }
        )
    }

    // Uji Manual FEN Ringkas (Lipat)
    var fenExpanded by remember { mutableStateOf(false) }
    var fenInput by remember(manualTest.fen) { mutableStateOf(manualTest.fen) }
    SlateCard(
        title = "Uji Manual FEN",
        subtitle = if (fenExpanded) "Validasi FEN & Stockfish tanpa service" else "Ketuk tombol di bawah untuk membuka"
    ) {
        TextButton(onClick = { fenExpanded = !fenExpanded }) {
            Text(if (fenExpanded) "Tutup Uji FEN" else "Buka Uji FEN", color = colorScheme.primary)
        }
        AnimatedVisibility(visible = fenExpanded) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    value = fenInput,
                    onValueChange = { fenInput = it },
                    label = { Text("FEN") },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    maxLines = 2
                )
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colorScheme.primary,
                        contentColor = colorScheme.onPrimary
                    ),
                    onClick = { onAnalyzeFen(fenInput) }
                ) {
                    Text("Analisis FEN", fontWeight = FontWeight.SemiBold)
                }
                if (manualTest.infoMessage.isNotEmpty()) {
                    Text(manualTest.infoMessage, style = MaterialTheme.typography.bodySmall, color = colorScheme.primary)
                }
                if (manualTest.openingName.isNotEmpty()) {
                    Text("Opening: ${manualTest.openingName}", style = MaterialTheme.typography.bodySmall, color = colorScheme.tertiary)
                }
            }
        }
    }

    // Lisensi GPLv3
    SlateCard(title = "Lisensi & Kredit", subtitle = "Stockfish (GNU General Public License v3.0)") {
        Text(
            text = "Aplikasi ini menjalankan engine catur open-source Stockfish 19 (arm64-v8a) melalui protokol UCI. " +
                "Stockfish dilisensikan di bawah GPLv3 (https://github.com/official-stockfish/Stockfish). " +
                "Seluruh pemrosesan layar, deteksi papan, dan tabel opening berjalan 100% lokal di perangkat tanpa mengirim data ke internet.",
            style = MaterialTheme.typography.bodySmall,
            color = colorScheme.onSurfaceVariant,
            lineHeight = 18.sp
        )
    }
}

@Composable
private fun SlateCard(
    title: String,
    subtitle: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(26.dp),
        color = colorScheme.surfaceContainerLow,
        border = BorderStroke(0.5.dp, colorScheme.outlineVariant.copy(alpha = 0.45f))
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colorScheme.onSurface
                )
                if (!subtitle.isNullOrEmpty()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = colorScheme.onSurfaceVariant
                    )
                }
            }
            content()
        }
    }
}

@Composable
private fun SegmentedTabs(
    tabs: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = CircleShape,
        color = colorScheme.surfaceContainer
    ) {
        Row(
            modifier = Modifier.padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            tabs.forEachIndexed { idx, label ->
                val active = idx == selectedIndex
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(CircleShape)
                        .background(if (active) colorScheme.primary else Color.Transparent)
                        .clickable { onSelect(idx) }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        color = if (active) colorScheme.onPrimary else colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun SelectChip(
    modifier: Modifier = Modifier,
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.clickable { onClick() },
        shape = CircleShape,
        color = if (selected) colorScheme.secondaryContainer else colorScheme.surfaceContainerHigh,
        border = if (selected) BorderStroke(1.dp, colorScheme.primary.copy(alpha = 0.45f)) else null
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = if (selected) colorScheme.onSecondaryContainer else colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun StyleGridTile(
    modifier: Modifier = Modifier,
    style: PlayStyle,
    selected: Boolean,
    onClick: () -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.clickable { onClick() },
        shape = RoundedCornerShape(22.dp),
        color = if (selected) colorScheme.primaryContainer else colorScheme.surfaceContainer,
        border = if (selected) BorderStroke(1.dp, colorScheme.primary.copy(alpha = 0.45f)) else null
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = style.label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                color = if (selected) colorScheme.onPrimaryContainer else colorScheme.onSurface
            )
            Text(
                text = style.shortDesc,
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) colorScheme.onPrimaryContainer.copy(alpha = 0.85f) else colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = colorScheme.onSurface)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors()
        )
    }
}

@Composable
private fun EmeraldSlider(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    onValueChange: (Float) -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    Slider(
        value = value,
        onValueChange = onValueChange,
        valueRange = range,
        steps = steps,
        colors = SliderDefaults.colors(
            thumbColor = colorScheme.primary,
            activeTrackColor = colorScheme.primary,
            inactiveTrackColor = colorScheme.surfaceContainerHighest
        )
    )
}

@Composable
private fun LegendDot(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color)
        )
        Spacer(Modifier.width(4.dp))
        Text(label, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
private fun PermissionRow(
    title: String,
    granted: Boolean,
    onGrant: () -> Unit,
    actionLabel: String? = null
) {
    val colorScheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = if (granted) Icons.Default.CheckCircle else Icons.Default.Warning,
                contentDescription = null,
                tint = if (granted) colorScheme.primary else ArrowPalette.Warning,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(title, style = MaterialTheme.typography.bodySmall, color = colorScheme.onSurface)
        }
        TextButton(onClick = onGrant, enabled = !granted) {
            Text(
                text = actionLabel ?: if (granted) "Aktif" else "Izinkan",
                color = if (granted) colorScheme.onSurfaceVariant else colorScheme.primary
            )
        }
    }
}

@Composable
private fun StatusDiagRow(ok: Boolean, title: String, detail: String) {
    val colorScheme = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.Top) {
        Icon(
            imageVector = if (ok) Icons.Default.CheckCircle else Icons.Default.Error,
            contentDescription = null,
            tint = if (ok) colorScheme.primary else colorScheme.error,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(8.dp))
        Column {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = colorScheme.onSurface)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = colorScheme.onSurfaceVariant)
        }
    }
}

private fun checkNotificationPermission(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    } else {
        true
    }
}

private fun checkBatteryOptimization(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}
