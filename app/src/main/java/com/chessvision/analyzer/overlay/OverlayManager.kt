package com.chessvision.analyzer.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.util.TypedValue
import android.view.Choreographer
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import com.chessvision.analyzer.data.AnalysisRepository
import com.chessvision.analyzer.data.AnalysisState
import com.chessvision.analyzer.data.EngineConfig
import com.chessvision.analyzer.data.EvalBarMode
import com.chessvision.analyzer.data.EvalMath
import com.chessvision.analyzer.data.ServiceCommand
import com.chessvision.analyzer.data.VisualConfig
import com.chessvision.analyzer.ui.ArrowPalette
import com.chessvision.analyzer.ui.isDarkThemeActive
import com.chessvision.analyzer.ui.resolveChessColorScheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * Dual-Layer Overlay bergaya Google Pixel Material You (dynamicDark/LightColorScheme):
 * - Layer 1: ArrowOverlayView (non-touchable, panah kontras tinggi MultiPV 1..5 + strict ownership guard
 *   + bar eval tepi papan + threat highlights + Grid Debug)
 * - Layer 2: Floating Control Pill & Header Overlay Expandable bertema tonal Material 3
 *   dengan indikator giliran jelas (`Giliran: Putih` / `Giliran: Hitam`) + tombol cepat Auto/W/B.
 */
class OverlayManager(private val context: Context) {

    private data class OverlayPalette(
        val isDark: Boolean,
        val surfaceHighTranslucent: Int,
        val surfaceContainer: Int,
        val surfaceLow: Int,
        val primary: Int,
        val onPrimary: Int,
        val primaryContainer: Int,
        val onPrimaryContainer: Int,
        val secondaryContainer: Int,
        val onSecondaryContainer: Int,
        val onSurface: Int,
        val onSurfaceVariant: Int,
        val outlineVariant: Int,
        val error: Int,
        val warning: Int,
        val evalWhite: Int,
        val evalDark: Int
    ) {
        fun key(): String = "$isDark|$surfaceHighTranslucent|$primary|$primaryContainer|$onSurface"
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var arrowView: ArrowOverlayView? = null
    private var pillContainer: LinearLayout? = null
    private var pillRow: LinearLayout? = null
    private var turnHeaderRow: LinearLayout? = null
    private var statusPanel: LinearLayout? = null
    private var calibrationView: ManualCalibrationView? = null

    private var evalBadge: TextView? = null
    private var headerTurnText: TextView? = null
    private var headerTurnToggleBtn: TextView? = null
    private var menuBtn: TextView? = null
    private var stopBtn: TextView? = null
    private var rescanBtn: TextView? = null
    private var headerEvalBarFill: View? = null
    private var headerEvalBarDarkFill: View? = null
    private var headerEvalBarContainer: LinearLayout? = null

    private var statusDetailText: TextView? = null
    private var modeSummaryText: TextView? = null
    private var openingText: TextView? = null
    private var pvLinesText: TextView? = null
    private var gridInfoText: TextView? = null
    private var pieceSummaryText: TextView? = null
    private var miniBoardGridText: TextView? = null
    private var matchDiagView: TextView? = null
    private var fenLineText: TextView? = null

    private var pauseBtn: TextView? = null
    private var hideBtn: TextView? = null
    private var turnBtn: TextView? = null
    private var flipBtn: TextView? = null
    private var panelGridBtn: TextView? = null
    private var calActionBtn: TextView? = null
    private var useAutoActionBtn: TextView? = null
    private var scanActionBtn: TextView? = null

    private var pillParams: WindowManager.LayoutParams? = null
    private var isShown = false
    private var isMiniPanelExpanded = false
    private var lastPaletteKey: String = ""
    private var currentPalette: OverlayPalette? = null

    @Volatile
    private var lastSourceWidth: Int = 0

    @Volatile
    private var lastSourceHeight: Int = 0

    @Volatile
    private var hasVisibleOverlayContent = false

    @Volatile
    private var currentManualArrowsVisible = true

    fun show() {
        if (isShown) return
        isShown = true
        val initialPalette = buildOverlayPalette(AnalysisRepository.visualConfig.value)
        currentPalette = initialPalette
        lastPaletteKey = initialPalette.key()

        val arrowLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        val arrowOverlay = ArrowOverlayView(context)
        arrowView = arrowOverlay
        applyArrowTheme(arrowOverlay, initialPalette)
        windowManager.addView(arrowOverlay, arrowLp)

        val pill = buildFloatingPill(initialPalette)
        val pLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(10)
            y = dp(72)
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        pillContainer = pill
        pillParams = pLp
        windowManager.addView(pill, pLp)
    }

    fun hideAll() {
        isShown = false
        isMiniPanelExpanded = false
        hasVisibleOverlayContent = false
        lastPaletteKey = ""
        currentPalette = null
        dismissManualCalibration()
        arrowView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        pillContainer?.let { runCatching { windowManager.removeViewImmediate(it) } }
        arrowView = null
        pillContainer = null
        pillRow = null
        turnHeaderRow = null
        statusPanel = null
        pillParams = null
    }

    fun updateOverlay(
        state: AnalysisState,
        visualConfig: VisualConfig = AnalysisRepository.visualConfig.value,
        engineConfig: EngineConfig = AnalysisRepository.engineConfig.value,
        sourceWidth: Int = lastSourceWidth,
        sourceHeight: Int = lastSourceHeight
    ) {
        if (sourceWidth > 0) lastSourceWidth = sourceWidth
        if (sourceHeight > 0) lastSourceHeight = sourceHeight

        val palette = buildOverlayPalette(visualConfig)
        val pKey = palette.key()
        if (pKey != lastPaletteKey) {
            currentPalette = palette
            lastPaletteKey = pKey
            applyOverlayTheme(palette, state)
        }

        currentManualArrowsVisible = state.arrowsVisible
        hasVisibleOverlayContent = (state.arrowsVisible && state.arrows.isNotEmpty()) ||
            (state.showDebugGrid && state.boardRect != null) ||
            (visualConfig.showThreatDetector && state.threatenedSquares.isNotEmpty()) ||
            (visualConfig.evalBarMode == EvalBarMode.ON_BOARD && state.boardRect != null)

        arrowView?.updateState(
            boardRect = state.boardRect,
            isFlipped = state.isFlipped,
            arrows = state.arrows,
            arrowsVisible = state.arrowsVisible,
            showDebugGrid = state.showDebugGrid,
            arrowBadgeMode = visualConfig.arrowBadgeMode,
            evalBarMode = visualConfig.evalBarMode,
            evalCp = state.latestEvalCp,
            evalMate = state.latestEvalMate,
            showThreats = visualConfig.showThreatDetector,
            threatenedSquares = state.threatenedSquares,
            sourceWidth = lastSourceWidth,
            sourceHeight = lastSourceHeight,
            latestBoard = state.latestBoard,
            activeTurn = state.activeTurn
        )

        val dotColor = if (state.isPaused) "⏸" else "●"
        val evalLabel = if (state.evalText != "--" && state.bestMoveShort.isNotEmpty()) {
            "$dotColor ${state.evalText} · ${state.bestMoveShort}"
        } else {
            "$dotColor ${state.evalText}"
        }
        evalBadge?.text = evalLabel
        evalBadge?.setTextColor(
            when {
                state.isPaused -> palette.onSurfaceVariant
                state.evalText == "--" -> palette.onSurface
                else -> palette.onPrimaryContainer
            }
        )
        evalBadge?.background = roundedRect(
            color = when {
                state.isPaused -> palette.surfaceContainer
                state.evalText == "--" -> palette.surfaceContainer
                else -> palette.primaryContainer
            },
            radiusDp = 999f
        )

        // Bar header giliran jelas (Giliran: Putih / Hitam + Auto/Manual + tombol cepat)
        val turnSideName = if (state.activeTurn == 'w') "Putih" else "Hitam"
        val turnModeShort = if (state.turnOverride == null) "Auto" else "Manual"
        val turnCode = when (state.turnOverride) {
            'w' -> "W"
            'b' -> "B"
            else -> if (state.activeTurn == 'w') "W*" else "B*"
        }
        headerTurnText?.text = "Giliran: $turnSideName ($turnModeShort)"
        headerTurnText?.setTextColor(palette.onSurface)
        headerTurnToggleBtn?.text = "Ganti: $turnCode"
        headerTurnToggleBtn?.setTextColor(palette.onSecondaryContainer)
        headerTurnToggleBtn?.background = roundedRect(palette.secondaryContainer, 999f)

        // Bar evaluasi tipis di dalam header bila EvalBarMode.IN_HEADER
        headerEvalBarContainer?.visibility =
            if (visualConfig.evalBarMode == EvalBarMode.IN_HEADER) View.VISIBLE else View.GONE
        if (visualConfig.evalBarMode == EvalBarMode.IN_HEADER) {
            val whiteFrac = EvalMath.whiteBarFraction(state.latestEvalCp, state.latestEvalMate)
            val lp = headerEvalBarFill?.layoutParams as? LinearLayout.LayoutParams
            if (lp != null) {
                lp.weight = whiteFrac
                headerEvalBarFill?.layoutParams = lp
            }
        }

        pauseBtn?.text = if (state.isPaused) "▶\nJalan" else "⏸\nJeda"
        hideBtn?.text = if (state.arrowsVisible) "👁\nHide" else "🚫\nShow"

        val turnModeDesc = when (state.turnOverride) {
            'w' -> "W (Manual Putih)"
            'b' -> "B (Manual Hitam)"
            else -> if (state.activeTurn == 'w') "W* (Auto Putih)" else "B* (Auto Hitam)"
        }
        turnBtn?.text = "Giliran: $turnCode"
        flipBtn?.text = when (state.manualFlipOverride) {
            null -> if (state.isFlipped) "Arah: Auto(B)" else "Arah: Auto(W)"
            true -> "Arah: Hitam"
            false -> "Arah: Putih"
        }
        panelGridBtn?.text = if (state.showDebugGrid) "Grid: ON" else "Grid: OFF"
        panelGridBtn?.setTextColor(
            if (state.showDebugGrid) palette.onPrimaryContainer else palette.onSurface
        )
        panelGridBtn?.background = roundedRect(
            color = if (state.showDebugGrid) palette.primaryContainer else palette.surfaceContainer,
            radiusDp = 999f,
            strokeColor = if (state.showDebugGrid) palette.primary else palette.outlineVariant
        )

        statusDetailText?.text = "● ${state.statusMessage}"
        val caps = state.uciCapabilities
        modeSummaryText?.text = engineConfig.activeModeSummary(caps.uciEloMin, caps.uciEloMax) +
            if (state.latestDepth > 0) " · d${state.latestDepth}" else ""

        if (visualConfig.showOpeningName && state.openingName.isNotEmpty()) {
            val tag = if (state.openingIsTheoryPriority) " ★ Teori" else ""
            openingText?.text = "Opening: ${state.openingName}$tag"
            openingText?.visibility = View.VISIBLE
        } else {
            openingText?.visibility = View.GONE
        }

        val pvSummary = state.arrows.take(2).joinToString("\n") { a ->
            "${a.multiPv}. ${a.uciMove} (${a.formatEval()})"
        }
        pvLinesText?.text = if (pvSummary.isNotEmpty()) pvSummary else "Menunggu kandidat..."

        val paletteSummary = state.detectedPalette?.let { "\nTema: ${it.summary()}" } ?: ""
        gridInfoText?.text = if (state.boardRect != null) {
            val mode = if (state.isManualCalibration) "Manual" else "Auto"
            "Grid: $mode • ${state.validCellsCount}/64 cocok • ${state.boardRect.width()}x${state.boardRect.height()}$paletteSummary"
        } else {
            val mode = if (state.isManualCalibration) "Manual" else "Auto"
            "Grid: $mode • belum terkunci (${state.validCellsCount}/64)$paletteSummary"
        }
        useAutoActionBtn?.setTextColor(
            if (state.isManualCalibration) palette.onPrimaryContainer else palette.onSurfaceVariant
        )
        useAutoActionBtn?.background = roundedRect(
            color = if (state.isManualCalibration) palette.primaryContainer else palette.surfaceContainer,
            radiusDp = 999f,
            strokeColor = if (state.isManualCalibration) palette.primary else palette.outlineVariant
        )

        val miniInfo = formatMiniBoardAndCounts(state.currentFen, state.isFlipped)
        pieceSummaryText?.text = "${miniInfo.whiteBreakdown}\n${miniInfo.blackBreakdown}\n$turnModeDesc | W*=Auto Putih, B*=Auto Hitam, W/B=Manual"
        miniBoardGridText?.text = miniInfo.gridText
        matchDiagView?.text = if (state.matchDiagText.isNotEmpty()) "Top-2: ${state.matchDiagText}" else ""
        matchDiagView?.visibility = if (state.matchDiagText.isNotEmpty()) View.VISIBLE else View.GONE
        fenLineText?.text = if (state.currentFen.isNotEmpty()) state.currentFen else "FEN: belum tersedia"
    }

    fun showManualCalibration(initialRect: Rect?) {
        if (calibrationView != null) return
        val calView = ManualCalibrationView(
            context = context,
            initialRect = initialRect,
            onApply = { rect ->
                dismissManualCalibration()
                AnalysisRepository.setManualCalibrationRect(rect)
            },
            onCancel = {
                dismissManualCalibration()
            }
        )
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        calibrationView = calView
        windowManager.addView(calView, lp)
    }

    fun dismissManualCalibration() {
        calibrationView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        calibrationView = null
    }

    /**
     * Anti-Self-Capture adaptif terhadap refresh rate layar:
     * Sembunyikan seluruh elemen ArrowOverlayView (panah, glow, dot, badge, Threat Detector,
     * Eval Bar papan, dan Grid Debug), tunggu Choreographer frame commit + delay adaptif
     * (3800 / refreshRate, 55..95 ms), drain buffer stale, lalu jalankan captureBlock
     * (yang juga menjalankan retry loop verifikasi bersih).
     */
    suspend fun <T> withArrowsHidden(
        onDrainStale: (() -> Unit)? = null,
        suppressArrowsOnRestore: Boolean = false,
        captureBlock: suspend () -> T
    ): T {
        val view = arrowView
        if (view == null || !hasVisibleOverlayContent) {
            return captureBlock()
        }

        val hideDelayMs = computeAdaptiveHideDelayMs(currentDisplayRefreshRateHz())
        return try {
            withContext(Dispatchers.Main) {
                view.setHiddenForCapture(true)
                view.alpha = 0f
                view.visibility = View.INVISIBLE
                view.invalidate()
                awaitNextChoreographerFrame()
            }
            onDrainStale?.invoke()
            delay(hideDelayMs)
            captureBlock()
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                val st = AnalysisRepository.state.value
                val vCfg = AnalysisRepository.visualConfig.value
                view.setHiddenForCapture(false)
                view.alpha = 1f
                view.visibility = View.VISIBLE
                view.updateState(
                    boardRect = st.boardRect,
                    isFlipped = st.isFlipped,
                    arrows = if (suppressArrowsOnRestore) emptyList() else st.arrows,
                    arrowsVisible = currentManualArrowsVisible,
                    showDebugGrid = st.showDebugGrid,
                    arrowBadgeMode = vCfg.arrowBadgeMode,
                    evalBarMode = vCfg.evalBarMode,
                    evalCp = st.latestEvalCp,
                    evalMate = st.latestEvalMate,
                    showThreats = vCfg.showThreatDetector,
                    threatenedSquares = st.threatenedSquares,
                    sourceWidth = lastSourceWidth,
                    sourceHeight = lastSourceHeight,
                    latestBoard = st.latestBoard,
                    activeTurn = st.activeTurn
                )
            }
        }
    }

    private fun currentDisplayRefreshRateHz(): Float {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        return display?.refreshRate ?: 60f
    }

    private suspend fun awaitNextChoreographerFrame() {
        suspendCancellableCoroutine<Unit> { cont ->
            val callback = Choreographer.FrameCallback {
                if (cont.isActive) cont.resume(Unit)
            }
            Choreographer.getInstance().postFrameCallback(callback)
            cont.invokeOnCancellation {
                Choreographer.getInstance().removeFrameCallback(callback)
            }
        }
    }

    private fun buildOverlayPalette(visualConfig: VisualConfig): OverlayPalette {
        val isDark = isDarkThemeActive(context, visualConfig.appThemeMode)
        val scheme = resolveChessColorScheme(
            context = context,
            isDark = isDark,
            dynamicColorEnabled = visualConfig.dynamicColorEnabled
        )
        val surfHigh = scheme.surfaceContainerHigh.toArgb()
        return OverlayPalette(
            isDark = isDark,
            surfaceHighTranslucent = Color.argb(
                238,
                Color.red(surfHigh),
                Color.green(surfHigh),
                Color.blue(surfHigh)
            ),
            surfaceContainer = scheme.surfaceContainer.toArgb(),
            surfaceLow = scheme.surfaceContainerLow.toArgb(),
            primary = scheme.primary.toArgb(),
            onPrimary = scheme.onPrimary.toArgb(),
            primaryContainer = scheme.primaryContainer.toArgb(),
            onPrimaryContainer = scheme.onPrimaryContainer.toArgb(),
            secondaryContainer = scheme.secondaryContainer.toArgb(),
            onSecondaryContainer = scheme.onSecondaryContainer.toArgb(),
            onSurface = scheme.onSurface.toArgb(),
            onSurfaceVariant = scheme.onSurfaceVariant.toArgb(),
            outlineVariant = scheme.outlineVariant.toArgb(),
            error = scheme.error.toArgb(),
            warning = ArrowPalette.Warning.toArgb(),
            evalWhite = if (isDark) Color.rgb(232, 238, 245) else Color.rgb(252, 252, 255),
            evalDark = if (isDark) Color.rgb(32, 35, 42) else Color.rgb(50, 54, 64)
        )
    }

    private fun applyArrowTheme(view: ArrowOverlayView, palette: OverlayPalette) {
        val primBg = palette.primaryContainer
        val secBg = palette.surfaceHighTranslucent
        view.applyThemeColors(
            badgePrimaryBgColor = Color.argb(242, Color.red(primBg), Color.green(primBg), Color.blue(primBg)),
            badgePrimaryTextColor = palette.onPrimaryContainer,
            badgeSecondaryBgColor = Color.argb(238, Color.red(secBg), Color.green(secBg), Color.blue(secBg)),
            badgeSecondaryTextColor = palette.onSurface,
            evalBarDarkColor = palette.evalDark,
            evalBarWhiteColor = palette.evalWhite,
            evalBarBorderColor = palette.outlineVariant
        )
    }

    private fun applyOverlayTheme(palette: OverlayPalette, state: AnalysisState) {
        arrowView?.let { applyArrowTheme(it, palette) }

        pillRow?.background = roundedRect(palette.surfaceHighTranslucent, 999f, palette.outlineVariant)
        turnHeaderRow?.background = roundedRect(palette.surfaceHighTranslucent, 999f, palette.outlineVariant)
        statusPanel?.background = roundedRect(palette.surfaceHighTranslucent, 24f, palette.outlineVariant)

        pauseBtn?.setTextColor(palette.onSurface)
        rescanBtn?.setTextColor(palette.onSurface)
        hideBtn?.setTextColor(palette.onSurface)
        stopBtn?.setTextColor(palette.error)
        menuBtn?.setTextColor(palette.primary)

        headerEvalBarContainer?.background = roundedRect(palette.surfaceContainer, 999f)
        headerEvalBarFill?.setBackgroundColor(palette.evalWhite)
        headerEvalBarDarkFill?.setBackgroundColor(palette.evalDark)

        statusDetailText?.setTextColor(palette.primary)
        modeSummaryText?.setTextColor(palette.onSurfaceVariant)
        openingText?.setTextColor(palette.primary)
        pvLinesText?.setTextColor(palette.onSurface)
        pvLinesText?.background = roundedRect(palette.surfaceLow, 16f)
        gridInfoText?.setTextColor(palette.onSurfaceVariant)
        pieceSummaryText?.setTextColor(palette.onSurface)
        miniBoardGridText?.setTextColor(palette.primary)
        miniBoardGridText?.background = roundedRect(palette.surfaceLow, 16f)
        matchDiagView?.setTextColor(palette.onSurfaceVariant)
        fenLineText?.setTextColor(palette.onSurfaceVariant)

        val panelBtns = listOf(flipBtn, turnBtn, calActionBtn, scanActionBtn)
        panelBtns.forEach { btn ->
            btn?.setTextColor(palette.onSurface)
            btn?.background = roundedRect(palette.surfaceContainer, 999f, palette.outlineVariant)
        }
        panelGridBtn?.setTextColor(if (state.showDebugGrid) palette.onPrimaryContainer else palette.onSurface)
        panelGridBtn?.background = roundedRect(
            color = if (state.showDebugGrid) palette.primaryContainer else palette.surfaceContainer,
            radiusDp = 999f,
            strokeColor = if (state.showDebugGrid) palette.primary else palette.outlineVariant
        )
        useAutoActionBtn?.setTextColor(if (state.isManualCalibration) palette.onPrimaryContainer else palette.onSurfaceVariant)
        useAutoActionBtn?.background = roundedRect(
            color = if (state.isManualCalibration) palette.primaryContainer else palette.surfaceContainer,
            radiusDp = 999f,
            strokeColor = if (state.isManualCalibration) palette.primary else palette.outlineVariant
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildFloatingPill(palette: OverlayPalette): LinearLayout {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
        }

        // Baris Utama Ringkas (Pixel Pill): Eval+Move | Jeda | Scan | Hide | Stop | Panel
        val mainRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = roundedRect(palette.surfaceHighTranslucent, 999f, palette.outlineVariant)
            elevation = dp(6).toFloat()
        }
        pillRow = mainRow

        val evalView = TextView(context).apply {
            text = "● --"
            setTextColor(palette.onSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE.let { Typeface.create(it, Typeface.BOLD) }
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = roundedRect(palette.surfaceContainer, 999f)
        }
        evalBadge = evalView
        mainRow.addView(evalView)

        val pause = makePillButton("⏸\nJeda", palette.onSurface) {
            AnalysisRepository.sendCommand(ServiceCommand.TogglePause)
        }
        val rescan = makePillButton("↻\nScan", palette.onSurface) {
            AnalysisRepository.sendCommand(ServiceCommand.RescanBoard)
        }
        val hide = makePillButton("👁\nHide", palette.onSurface) {
            AnalysisRepository.sendCommand(ServiceCommand.ToggleArrows)
        }
        val stop = makePillButton("■\nStop", palette.error) {
            AnalysisRepository.sendCommand(ServiceCommand.StopService)
        }
        val menu = makePillButton("▾\nPanel", palette.primary) {
            toggleMiniPanel()
        }

        pauseBtn = pause
        rescanBtn = rescan
        hideBtn = hide
        stopBtn = stop
        menuBtn = menu

        mainRow.addView(pause)
        mainRow.addView(rescan)
        mainRow.addView(hide)
        mainRow.addView(stop)
        mainRow.addView(menu)
        root.addView(mainRow)

        // Sub-header Giliran Jelas (Putih/Hitam Auto/Manual + tombol cepat ganti)
        val turnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(3), dp(5), dp(3))
            background = roundedRect(palette.surfaceHighTranslucent, 999f, palette.outlineVariant)
            elevation = dp(4).toFloat()
        }
        turnHeaderRow = turnRow

        val turnLabel = TextView(context).apply {
            text = "Giliran: Putih (Auto)"
            setTextColor(palette.onSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, dp(8), 0)
        }
        headerTurnText = turnLabel

        val turnToggle = TextView(context).apply {
            text = "Ganti: W*"
            setTextColor(palette.onSecondaryContainer)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(9), dp(3), dp(9), dp(3))
            background = roundedRect(palette.secondaryContainer, 999f)
            setOnClickListener { AnalysisRepository.sendCommand(ServiceCommand.CycleTurnOverride) }
        }
        headerTurnToggleBtn = turnToggle

        turnRow.addView(turnLabel)
        turnRow.addView(turnToggle)
        val turnRowLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(4)
        }
        root.addView(turnRow, turnRowLp)

        // Bar evaluasi tipis di dalam header (hanya tampil saat EvalBarMode.IN_HEADER)
        val headerBarTrack = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            background = roundedRect(palette.surfaceContainer, 999f)
        }
        val whiteFill = View(context).apply {
            setBackgroundColor(palette.evalWhite)
            layoutParams = LinearLayout.LayoutParams(0, dp(5), 0.5f)
        }
        val darkFill = View(context).apply {
            setBackgroundColor(palette.evalDark)
            layoutParams = LinearLayout.LayoutParams(0, dp(5), 0.5f)
        }
        headerEvalBarFill = whiteFill
        headerEvalBarDarkFill = darkFill
        headerEvalBarContainer = headerBarTrack
        headerBarTrack.addView(whiteFill)
        headerBarTrack.addView(darkFill)
        val barLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(5)
        ).apply {
            topMargin = dp(4)
            marginStart = dp(6)
            marginEnd = dp(6)
        }
        root.addView(headerBarTrack, barLp)

        val miniPanel = buildMiniStatusPanel(palette).apply {
            visibility = View.GONE
        }
        statusPanel = miniPanel
        val panelLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(6)
        }
        root.addView(miniPanel, panelLp)

        var initialX = 0
        var initialY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var isDragging = false

        fun makeDragOrTapListener(onShortTap: (() -> Unit)?): View.OnTouchListener {
            return View.OnTouchListener { _, event ->
                val lp = pillParams ?: return@OnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = lp.x
                        initialY = lp.y
                        touchStartX = event.rawX
                        touchStartY = event.rawY
                        isDragging = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - touchStartX).toInt()
                        val dy = (event.rawY - touchStartY).toInt()
                        if (abs(dx) > 10 || abs(dy) > 10) isDragging = true
                        if (isDragging) {
                            val bounds = windowManager.currentWindowMetrics.bounds
                            val maxX = (bounds.width() - root.width).coerceAtLeast(0)
                            val maxY = (bounds.height() - root.height).coerceAtLeast(0)
                            lp.x = (initialX + dx).coerceIn(0, maxX)
                            lp.y = (initialY + dy).coerceIn(0, maxY)
                            windowManager.updateViewLayout(root, lp)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!isDragging) {
                            onShortTap?.invoke()
                        }
                        true
                    }
                    else -> false
                }
            }
        }

        mainRow.setOnTouchListener(makeDragOrTapListener(null))
        turnRow.setOnTouchListener(makeDragOrTapListener(null))
        evalView.setOnTouchListener(makeDragOrTapListener { toggleMiniPanel() })

        return root
    }

    private fun toggleMiniPanel() {
        isMiniPanelExpanded = !isMiniPanelExpanded
        statusPanel?.visibility = if (isMiniPanelExpanded) View.VISIBLE else View.GONE
        menuBtn?.text = if (isMiniPanelExpanded) "▴\nPanel" else "▾\nPanel"
    }

    private fun buildMiniStatusPanel(palette: OverlayPalette): LinearLayout {
        val displayW = windowManager.currentWindowMetrics.bounds.width()
        val maxPanelWidth = (displayW - dp(24)).coerceAtMost(dp(348))

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedRect(palette.surfaceHighTranslucent, 24f, palette.outlineVariant)
            elevation = dp(6).toFloat()
        }

        val statusTxt = TextView(context).apply {
            text = "● Siap"
            setTextColor(palette.primary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            maxWidth = maxPanelWidth
        }
        statusDetailText = statusTxt
        panel.addView(statusTxt)

        val modeTxt = TextView(context).apply {
            text = "Max · Seimbang · 300ms · PV2"
            setTextColor(palette.onSurfaceVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(0, dp(2), 0, dp(2))
            maxWidth = maxPanelWidth
        }
        modeSummaryText = modeTxt
        panel.addView(modeTxt)

        val opTxt = TextView(context).apply {
            text = ""
            setTextColor(palette.primary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(0, dp(1), 0, dp(4))
            visibility = View.GONE
            maxWidth = maxPanelWidth
        }
        openingText = opTxt
        panel.addView(opTxt)

        val pvTxt = TextView(context).apply {
            text = "Menunggu kandidat..."
            setTextColor(palette.onSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = roundedRect(palette.surfaceLow, 16f)
            maxWidth = maxPanelWidth
        }
        pvLinesText = pvTxt
        panel.addView(pvTxt)

        val gridTxt = TextView(context).apply {
            text = "Grid: belum terkunci"
            setTextColor(palette.onSurfaceVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(0, dp(6), 0, dp(2))
            maxWidth = maxPanelWidth
        }
        gridInfoText = gridTxt
        panel.addView(gridTxt)

        val pieceTxt = TextView(context).apply {
            text = "W(0): - \nB(0): -"
            setTextColor(palette.onSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setPadding(0, dp(1), 0, dp(6))
            maxWidth = maxPanelWidth
        }
        pieceSummaryText = pieceTxt
        panel.addView(pieceTxt)

        val miniGridTxt = TextView(context).apply {
            text = "(menunggu FEN)"
            setTextColor(palette.primary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = roundedRect(palette.surfaceLow, 16f)
            maxWidth = maxPanelWidth
        }
        miniBoardGridText = miniGridTxt
        panel.addView(miniGridTxt)

        val diagTxt = TextView(context).apply {
            text = ""
            setTextColor(palette.onSurfaceVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(4), 0, 0)
            maxWidth = maxPanelWidth
            visibility = View.GONE
        }
        matchDiagView = diagTxt
        panel.addView(diagTxt)

        val fenTxt = TextView(context).apply {
            text = "FEN: -"
            setTextColor(palette.onSurfaceVariant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(3), 0, dp(8))
            maxWidth = maxPanelWidth
        }
        fenLineText = fenTxt
        panel.addView(fenTxt)

        val row1 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        val flip = makePanelActionButton("Arah: Auto(W)", palette) {
            AnalysisRepository.sendCommand(ServiceCommand.ToggleFlip)
        }
        val turn = makePanelActionButton("Giliran: W*", palette) {
            AnalysisRepository.sendCommand(ServiceCommand.CycleTurnOverride)
        }
        val dbg = makePanelActionButton("Grid: OFF", palette) {
            AnalysisRepository.sendCommand(ServiceCommand.ToggleDebugGrid)
        }
        flipBtn = flip
        turnBtn = turn
        panelGridBtn = dbg
        row1.addView(flip)
        row1.addView(turn)
        row1.addView(dbg)
        panel.addView(row1)

        val row2 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val calBtn = makePanelActionButton("Kalibrasi", palette) {
            toggleMiniPanel()
            AnalysisRepository.sendCommand(ServiceCommand.OpenManualCalibration)
        }
        val autoBtn = makePanelActionButton("Pakai Auto", palette) {
            AnalysisRepository.sendCommand(ServiceCommand.UseAutoCalibration)
        }
        val scanBtn = makePanelActionButton("Reset/Scan", palette) {
            AnalysisRepository.sendCommand(ServiceCommand.RescanBoard)
        }
        calActionBtn = calBtn
        useAutoActionBtn = autoBtn
        scanActionBtn = scanBtn
        row2.addView(calBtn)
        row2.addView(autoBtn)
        row2.addView(scanBtn)
        panel.addView(row2)

        return panel
    }

    private fun makePanelActionButton(
        label: String,
        palette: OverlayPalette,
        onClick: () -> Unit
    ): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(palette.onSurface)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.2f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = roundedRect(palette.surfaceContainer, 999f, palette.outlineVariant)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makePillButton(
        label: String,
        textColor: Int,
        onClick: () -> Unit
    ): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setLineSpacing(0f, 0.92f)
            setPadding(dp(5), dp(3), dp(5), dp(3))
            setOnClickListener { onClick() }
        }
    }

    private fun roundedRect(color: Int, radiusDp: Float, strokeColor: Int? = null): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(radiusDp)
            setColor(color)
            if (strokeColor != null) {
                setStroke(dp(1), strokeColor)
            }
        }
    }

    private fun dp(value: Int): Int {
        return (value * context.resources.displayMetrics.density).toInt()
    }

    private fun dpF(value: Float): Float {
        return value * context.resources.displayMetrics.density
    }

    companion object {
        /**
         * Menghitung jeda hide overlay adaptif terhadap refresh rate layar (~3.8 frame, 55..95 ms)
         * agar aman bagi SurfaceFlinger di layar 60 Hz, 90 Hz, maupun 120 Hz.
         */
        fun computeAdaptiveHideDelayMs(refreshRateHz: Float): Long {
            val safeHz = if (refreshRateHz.isFinite() && refreshRateHz > 1f) refreshRateHz else 60f
            return (3800f / safeHz).toLong().coerceIn(55L, 95L)
        }

        internal data class MiniBoardInfo(
            val whiteCount: Int,
            val blackCount: Int,
            val gridText: String,
            val whiteBreakdown: String = "",
            val blackBreakdown: String = ""
        )

        internal fun formatMiniBoardAndCounts(fen: String, isFlipped: Boolean): MiniBoardInfo {
            val placement = fen.trim().split(' ').firstOrNull().orEmpty()
            val ranks = placement.split('/')
            if (ranks.size != 8) {
                return MiniBoardInfo(0, 0, "(belum ada papan valid)", "W(0): -", "B(0): -")
            }

            val chars = Array(8) { CharArray(8) { '.' } }
            val counts = mutableMapOf<Char, Int>()
            var wCount = 0
            var bCount = 0

            for (r in 0..7) {
                var c = 0
                for (ch in ranks[r]) {
                    if (c >= 8) break
                    if (ch in '1'..'8') {
                        c += (ch - '0')
                    } else {
                        chars[r][c] = ch
                        counts[ch] = (counts[ch] ?: 0) + 1
                        if (ch.isUpperCase()) wCount++ else bCount++
                        c++
                    }
                }
            }

            val wBreak = "W($wCount): P=${counts['P'] ?: 0} N=${counts['N'] ?: 0} B=${counts['B'] ?: 0} R=${counts['R'] ?: 0} Q=${counts['Q'] ?: 0} K=${counts['K'] ?: 0}"
            val bBreak = "B($bCount): p=${counts['p'] ?: 0} n=${counts['n'] ?: 0} b=${counts['b'] ?: 0} r=${counts['r'] ?: 0} q=${counts['q'] ?: 0} k=${counts['k'] ?: 0}"

            val sb = StringBuilder()
            for (screenR in 0..7) {
                val r = if (!isFlipped) screenR else 7 - screenR
                val rankLabel = 8 - r
                sb.append(rankLabel).append('|')
                for (screenC in 0..7) {
                    val c = if (!isFlipped) screenC else 7 - screenC
                    sb.append(chars[r][c])
                    if (screenC < 7) sb.append(' ')
                }
                if (screenR < 7) sb.append('\n')
            }
            sb.append("  ").append(if (!isFlipped) "a b c d e f g h" else "h g f e d c b a")
            return MiniBoardInfo(wCount, bCount, sb.toString(), wBreak, bBreak)
        }
    }
}
