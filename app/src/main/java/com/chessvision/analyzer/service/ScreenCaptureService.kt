package com.chessvision.analyzer.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.chessvision.analyzer.R
import com.chessvision.analyzer.data.AnalysisRepository
import com.chessvision.analyzer.data.BoardThemeConfig
import com.chessvision.analyzer.data.DetectedBoardPalette
import com.chessvision.analyzer.data.OpeningBook
import com.chessvision.analyzer.data.PlayStyleReranker
import com.chessvision.analyzer.data.ServiceCommand
import com.chessvision.analyzer.data.ThreatDetector
import com.chessvision.analyzer.detector.ChessComBoardDetector
import com.chessvision.analyzer.detector.FenBuilder
import com.chessvision.analyzer.detector.FenStateTracker
import com.chessvision.analyzer.detector.PieceTemplateStore
import com.chessvision.analyzer.engine.StockfishEngine
import com.chessvision.analyzer.overlay.OverlayManager
import com.chessvision.analyzer.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * ForegroundService (mediaProjection) dengan Two-Stage Masked Frame Diff:
 * - Polling ringan 120–150 ms TANPA menyembunyikan panah saat papan diam (zero flicker).
 * - Konfirmasi anti-animasi cepat (~95 ms).
 * - withArrowsHidden() dipanggil tepat 1x HANYA ketika perubahan nyata terdeteksi di luar koridor panah.
 * - Kepatuhan ketat token tunggal MediaProjection Android 14–17 (API 34–37).
 */
class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.chessvision.analyzer.action.START"
        const val ACTION_STOP = "com.chessvision.analyzer.action.STOP"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_DATA = "extra_data"

        private const val CHANNEL_ID = "chess_vision_channel"
        private const val NOTIFICATION_ID = 1001
        private const val ROI_GRID_SAMPLES = 64
        private const val MASKED_STABLE_THRESHOLD = 0.015f
        private const val SAME_FEN_COOLDOWN_MS = 750L
        private const val MAX_CLEAN_CAPTURE_RETRIES = 3
        private const val CLEAN_RETRY_DELAY_MS = 35L
        private const val REDETECT_FAILURE_THRESHOLD = 5

        /**
         * Mengambil frame bersih terverifikasi dengan retry Loop (maks. 3x retry, +35 ms/retry):
         * menolak frame bila timestamp belum maju dibanding sebelum hide atau bila masih terdapat
         * residu warna solid ArrowPalette di koridor panah sebelumnya.
         */
        internal suspend fun <T> acquireVerifiedCleanFrame(
            preHideTimestampNs: Long,
            maxRetries: Int = MAX_CLEAN_CAPTURE_RETRIES,
            retryDelayMs: Long = CLEAN_RETRY_DELAY_MS,
            onDrain: () -> Unit,
            acquire: () -> T?,
            timestampOf: (T) -> Long,
            isDirty: (T) -> Boolean,
            waitFn: suspend (Long) -> Unit = { delay(it) }
        ): T? {
            for (attempt in 0..maxRetries) {
                if (attempt > 0) {
                    waitFn(retryDelayMs)
                    onDrain()
                }
                val candidate = acquire() ?: continue
                val ts = timestampOf(candidate)
                val fresh = ts <= 0L || preHideTimestampNs <= 0L || ts > preHideTimestampNs
                if (fresh && !isDirty(candidate)) {
                    return candidate
                }
            }
            return null
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var overlayManager: OverlayManager
    private lateinit var stockfishEngine: StockfishEngine
    private lateinit var templateStore: PieceTemplateStore

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var screenWidth = 0
    private var screenHeight = 0
    private var screenDensity = 0

    @Volatile
    private var isCapturedContentVisible = true

    @Volatile
    private var isSessionActive = false

    private var captureLoopJob: Job? = null
    private var commandJob: Job? = null
    private var capsJob: Job? = null
    private var visualConfigJob: Job? = null
    private var themeConfigJob: Job? = null

    private var lockedBoardRect: Rect? = null
    private var activeDetectedPalette: DetectedBoardPalette? = null
    private var lastThemeConfigKey: String? = null
    private var consecutiveValidationFailures = 0
    private var consecutiveInvalidFenFrames = 0
    private var fenTracker = FenStateTracker()
    private var lastAnalyzedFen: String? = null
    private var lastActiveTurn: Char? = null
    private var lastConfigKey: String? = null
    private var forceCleanCapture = false
    private var sameFenCooldownUntilMs: Long = 0L

    // Reusable buffers terpisah tanpa swap lintas-slot: baseline disimpan sebagai salinan terisolasi
    private var reusableBitmap: Bitmap? = null
    private var reusableBitmapW: Int = 0
    private var reusableBitmapH: Int = 0
    private var directPixelsA: IntArray? = null
    private var directPixelsB: IntArray? = null
    private var cleanPixelsBuf: IntArray? = null
    private var lastStableBoardSample: IntArray? = null
    private var roiSamplePoll: IntArray? = null
    private var roiSampleConfirm: IntArray? = null
    private var roiSampleClean: IntArray? = null

    private val immediateRescanSignal = Channel<Unit>(Channel.CONFLATED)

    override fun onCreate() {
        super.onCreate()
        overlayManager = OverlayManager(this)
        stockfishEngine = StockfishEngine(this)
        templateStore = PieceTemplateStore(this)
        createNotificationChannel()
        refreshDiagnostics()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCaptureAndSelf(fromProjectionStop = false)
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra(EXTRA_DATA)
                }

                if (resultCode != Activity.RESULT_OK || data == null) {
                    AnalysisRepository.updateState {
                        it.copy(
                            isServiceRunning = false,
                            statusMessage = "Izin MediaProjection dibatalkan atau tidak valid."
                        )
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }

                startForeground(
                    NOTIFICATION_ID,
                    buildNotification("Menyiapkan analisis papan Chess.com..."),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
                releaseProjectionResources(stopProjection = true)
                initializeProjection(resultCode, data)
            }
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!isSessionActive) return
        lockedBoardRect = null
        activeDetectedPalette = null
        lastStableBoardSample = null
        consecutiveValidationFailures = 0
        sameFenCooldownUntilMs = 0L
        forceCleanCapture = true
        AnalysisRepository.updateState {
            it.copy(
                isBoardLocked = false,
                boardRect = null,
                detectedPalette = null,
                statusMessage = "Rotasi berubah, memindai ulang..."
            )
        }
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val bounds = wm.currentWindowMetrics.bounds
        resizeVirtualDisplay(bounds.width().coerceAtLeast(1), bounds.height().coerceAtLeast(1))
    }

    private fun initializeProjection(resultCode: Int, data: Intent) {
        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpManager.getMediaProjection(resultCode, data)
        if (projection == null) {
            AnalysisRepository.updateState {
                it.copy(isServiceRunning = false, statusMessage = "Gagal memperoleh objek MediaProjection.")
            }
            stopCaptureAndSelf(fromProjectionStop = false)
            return
        }

        mediaProjection = projection
        isSessionActive = true
        isCapturedContentVisible = true

        projection.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    if (isSessionActive) {
                        stopCaptureAndSelf(
                            fromProjectionStop = true,
                            reason = "Sesi MediaProjection berakhir. Tekan Mulai Capture untuk izin baru."
                        )
                    }
                }

                override fun onCapturedContentResize(width: Int, height: Int) {
                    if (!isSessionActive || width <= 0 || height <= 0) return
                    lockedBoardRect = null
                    activeDetectedPalette = null
                    lastStableBoardSample = null
                    consecutiveValidationFailures = 0
                    sameFenCooldownUntilMs = 0L
                    forceCleanCapture = true
                    resizeVirtualDisplay(width, height)
                    AnalysisRepository.updateState {
                        it.copy(
                            isBoardLocked = false,
                            boardRect = null,
                            detectedPalette = null,
                            statusMessage = "Ukuran tangkapan berubah (${width}x${height}), memindai ulang..."
                        )
                    }
                    pushOverlayUpdate()
                }

                override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                    isCapturedContentVisible = isVisible
                    if (!isVisible) {
                        AnalysisRepository.updateState {
                            it.copy(
                                arrows = emptyList(),
                                latestBoard = null,
                                statusMessage = "Aplikasi target tidak terlihat (Single App mode)"
                            )
                        }
                    } else {
                        lastAnalyzedFen = null
                        lastActiveTurn = null
                        lastStableBoardSample = null
                        sameFenCooldownUntilMs = 0L
                        forceCleanCapture = true
                        AnalysisRepository.updateState {
                            it.copy(statusMessage = "Aplikasi target terlihat kembali...")
                        }
                    }
                    pushOverlayUpdate()
                }
            },
            mainHandler
        )

        refreshDiagnostics()
        overlayManager.show()
        createInitialVirtualDisplay(projection)

        AnalysisRepository.updateState {
            it.copy(
                isServiceRunning = true,
                isPaused = false,
                statusMessage = "Siap · Mencari papan..."
            )
        }
        pushOverlayUpdate()

        observeCapabilitiesAndVisualConfig()
        observeCommands()
        startCaptureLoop()
    }

    private fun observeCapabilitiesAndVisualConfig() {
        capsJob?.cancel()
        capsJob = serviceScope.launch {
            stockfishEngine.capabilities.collect { caps ->
                AnalysisRepository.updateState { it.copy(uciCapabilities = caps) }
                mainHandler.post { pushOverlayUpdate() }
            }
        }
        visualConfigJob?.cancel()
        visualConfigJob = serviceScope.launch {
            AnalysisRepository.visualConfig.collect {
                mainHandler.post { pushOverlayUpdate() }
            }
        }
        themeConfigJob?.cancel()
        lastThemeConfigKey = buildThemeConfigKey(AnalysisRepository.themeConfig.value)
        themeConfigJob = serviceScope.launch {
            AnalysisRepository.themeConfig.collect { cfg ->
                val key = buildThemeConfigKey(cfg)
                if (key != lastThemeConfigKey) {
                    lastThemeConfigKey = key
                    lockedBoardRect = null
                    activeDetectedPalette = null
                    lastStableBoardSample = null
                    consecutiveValidationFailures = 0
                    sameFenCooldownUntilMs = 0L
                    forceCleanCapture = true
                    AnalysisRepository.updateState {
                        it.copy(
                            boardRect = null,
                            detectedPalette = null,
                            isBoardLocked = false,
                            statusMessage = "Tema papan diganti (${cfg.preset.label}), memindai ulang..."
                        )
                    }
                    mainHandler.post { pushOverlayUpdate() }
                    immediateRescanSignal.trySend(Unit)
                }
            }
        }
    }

    private fun buildThemeConfigKey(cfg: BoardThemeConfig): String {
        return "${cfg.preset}|${cfg.lightSquareColor}|${cfg.darkSquareColor}|${cfg.colorTolerance}"
    }

    private fun createInitialVirtualDisplay(projection: MediaProjection) {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val bounds = wm.currentWindowMetrics.bounds
        screenWidth = bounds.width().coerceAtLeast(1)
        screenHeight = bounds.height().coerceAtLeast(1)
        screenDensity = resources.displayMetrics.densityDpi

        val reader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = projection.createVirtualDisplay(
            "ChessVisionDisplay",
            screenWidth,
            screenHeight,
            screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            mainHandler
        )
    }

    private fun resizeVirtualDisplay(newW: Int, newH: Int) {
        val vd = virtualDisplay ?: return
        val density = resources.displayMetrics.densityDpi
        if (newW == screenWidth && newH == screenHeight && density == screenDensity) return

        screenWidth = newW
        screenHeight = newH
        screenDensity = density

        val newReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        val oldReader = imageReader
        vd.resize(screenWidth, screenHeight, screenDensity)
        vd.setSurface(newReader.surface)
        imageReader = newReader
        oldReader?.close()
    }

    private fun observeCommands() {
        commandJob?.cancel()
        commandJob = serviceScope.launch {
            AnalysisRepository.commands.collect { cmd ->
                when (cmd) {
                    ServiceCommand.RescanBoard -> {
                        stockfishEngine.requestNewGameReset()
                        stockfishEngine.cancelSearch()
                        templateStore.reload()
                        lockedBoardRect = null
                        activeDetectedPalette = null
                        lastStableBoardSample = null
                        consecutiveValidationFailures = 0
                        consecutiveInvalidFenFrames = 0
                        lastAnalyzedFen = null
                        lastActiveTurn = null
                        lastConfigKey = null
                        sameFenCooldownUntilMs = 0L
                        forceCleanCapture = true
                        fenTracker = FenStateTracker()
                        AnalysisRepository.updateState {
                            it.copy(
                                boardRect = null,
                                detectedPalette = null,
                                validCellsCount = 0,
                                isManualCalibration = false,
                                isBoardLocked = false,
                                turnOverride = null,
                                latestBoard = null,
                                arrows = emptyList(),
                                bestMoveShort = "",
                                evalText = "--",
                                latestEvalCp = null,
                                latestEvalMate = null,
                                latestDepth = 0,
                                openingName = "",
                                openingIsTheoryPriority = false,
                                threatenedSquares = emptyList(),
                                matchDiagText = "",
                                currentFen = "",
                                statusMessage = "Mereset & scan ulang..."
                            )
                        }
                        withContext(Dispatchers.Main) { pushOverlayUpdate() }
                        immediateRescanSignal.trySend(Unit)
                    }
                    ServiceCommand.TogglePause -> {
                        val nextPaused = !AnalysisRepository.state.value.isPaused
                        if (nextPaused) {
                            stockfishEngine.cancelSearch()
                        } else {
                            lastAnalyzedFen = null
                            lastActiveTurn = null
                            lastStableBoardSample = null
                            sameFenCooldownUntilMs = 0L
                            forceCleanCapture = true
                            immediateRescanSignal.trySend(Unit)
                        }
                        AnalysisRepository.updateState {
                            it.copy(
                                isPaused = nextPaused,
                                statusMessage = if (nextPaused) "Analisis dijeda" else "Siap · Melanjutkan..."
                            )
                        }
                        withContext(Dispatchers.Main) { pushOverlayUpdate() }
                    }
                    ServiceCommand.ToggleArrows -> {
                        AnalysisRepository.updateState { it.copy(arrowsVisible = !it.arrowsVisible) }
                        withContext(Dispatchers.Main) { pushOverlayUpdate() }
                    }
                    ServiceCommand.ToggleDebugGrid -> {
                        AnalysisRepository.updateState { it.copy(showDebugGrid = !it.showDebugGrid) }
                        withContext(Dispatchers.Main) { pushOverlayUpdate() }
                    }
                    ServiceCommand.ToggleFlip -> {
                        val nextOverride = !AnalysisRepository.state.value.isFlipped
                        lastAnalyzedFen = null
                        lastActiveTurn = null
                        lastStableBoardSample = null
                        sameFenCooldownUntilMs = 0L
                        forceCleanCapture = true
                        AnalysisRepository.updateState {
                            it.copy(manualFlipOverride = nextOverride, isFlipped = nextOverride, arrows = emptyList())
                        }
                        withContext(Dispatchers.Main) { pushOverlayUpdate() }
                        immediateRescanSignal.trySend(Unit)
                    }
                    is ServiceCommand.SetFlipOverride -> {
                        lastAnalyzedFen = null
                        lastActiveTurn = null
                        lastStableBoardSample = null
                        sameFenCooldownUntilMs = 0L
                        forceCleanCapture = true
                        AnalysisRepository.updateState {
                            it.copy(
                                manualFlipOverride = cmd.flip,
                                isFlipped = cmd.flip ?: it.isFlipped,
                                arrows = emptyList()
                            )
                        }
                        withContext(Dispatchers.Main) { pushOverlayUpdate() }
                        immediateRescanSignal.trySend(Unit)
                    }
                    ServiceCommand.CycleTurnOverride -> {
                        val nextOverride = when (AnalysisRepository.state.value.turnOverride) {
                            null -> 'w'
                            'w' -> 'b'
                            else -> null
                        }
                        stockfishEngine.cancelSearch()
                        lastAnalyzedFen = null
                        lastActiveTurn = null
                        sameFenCooldownUntilMs = 0L
                        forceCleanCapture = true
                        AnalysisRepository.updateState {
                            it.copy(
                                turnOverride = nextOverride,
                                arrows = emptyList(),
                                bestMoveShort = "",
                                evalText = "--",
                                latestEvalCp = null,
                                latestEvalMate = null
                            )
                        }
                        withContext(Dispatchers.Main) { pushOverlayUpdate() }
                        immediateRescanSignal.trySend(Unit)
                    }
                    is ServiceCommand.SetTurnOverride -> {
                        stockfishEngine.cancelSearch()
                        lastAnalyzedFen = null
                        lastActiveTurn = null
                        sameFenCooldownUntilMs = 0L
                        forceCleanCapture = true
                        AnalysisRepository.updateState {
                            it.copy(
                                turnOverride = cmd.turn,
                                arrows = emptyList(),
                                bestMoveShort = "",
                                evalText = "--",
                                latestEvalCp = null,
                                latestEvalMate = null
                            )
                        }
                        withContext(Dispatchers.Main) { pushOverlayUpdate() }
                        immediateRescanSignal.trySend(Unit)
                    }
                    ServiceCommand.OpenManualCalibration -> {
                        withContext(Dispatchers.Main) {
                            overlayManager.showManualCalibration(lockedBoardRect)
                        }
                    }
                    is ServiceCommand.ApplyManualCalibration -> {
                        lockedBoardRect = cmd.rect
                        activeDetectedPalette = null
                        lastStableBoardSample = null
                        consecutiveValidationFailures = 0
                        lastAnalyzedFen = null
                        lastActiveTurn = null
                        sameFenCooldownUntilMs = 0L
                        forceCleanCapture = true
                        AnalysisRepository.updateState {
                            it.copy(
                                boardRect = cmd.rect,
                                isManualCalibration = true,
                                isBoardLocked = true,
                                statusMessage = "Grid: Manual (${cmd.rect.width()}x${cmd.rect.height()})"
                            )
                        }
                        withContext(Dispatchers.Main) { pushOverlayUpdate() }
                        immediateRescanSignal.trySend(Unit)
                    }
                    ServiceCommand.UseAutoCalibration -> {
                        lockedBoardRect = null
                        activeDetectedPalette = null
                        lastStableBoardSample = null
                        consecutiveValidationFailures = 0
                        lastAnalyzedFen = null
                        lastActiveTurn = null
                        sameFenCooldownUntilMs = 0L
                        forceCleanCapture = true
                        AnalysisRepository.updateState {
                            it.copy(
                                boardRect = null,
                                detectedPalette = null,
                                validCellsCount = 0,
                                isManualCalibration = false,
                                isBoardLocked = false,
                                statusMessage = "Beralih ke Grid: Auto..."
                            )
                        }
                        withContext(Dispatchers.Main) { pushOverlayUpdate() }
                        immediateRescanSignal.trySend(Unit)
                    }
                    ServiceCommand.StopService -> {
                        withContext(Dispatchers.Main) {
                            stopCaptureAndSelf(fromProjectionStop = false)
                        }
                    }
                }
            }
        }
    }

    private fun startCaptureLoop() {
        captureLoopJob?.cancel()
        captureLoopJob = serviceScope.launch(Dispatchers.IO) {
            while (isActive) {
                val state = AnalysisRepository.state.value
                val engineCfg = AnalysisRepository.engineConfig.value
                val visualCfg = AnalysisRepository.visualConfig.value
                val themeCfg = AnalysisRepository.themeConfig.value
                val pollInterval = engineCfg.pollIntervalMs.coerceIn(100L, 180L)
                val stabilityWait = engineCfg.stabilityWaitMs.coerceIn(100L, 180L)

                if (state.isPaused || !isCapturedContentVisible) {
                    withTimeoutOrNull(pollInterval) { immediateRescanSignal.receive() }
                    continue
                }

                if (!templateStore.isReady()) {
                    templateStore.reload()
                }

                val currentConfigKey = buildEngineConfigKey(engineCfg)

                // TAHAP 1: Polling stabil (120 ms) memakai buffer reusable TANPA menyembunyikan panah
                val directFrame = captureScreenPixelsDirect(slot = 0)
                if (directFrame == null) {
                    withTimeoutOrNull(pollInterval) { immediateRescanSignal.receive() }
                    continue
                }

                val (pixels1, w1, h1, ts1) = directFrame
                var activeRect = lockedBoardRect

                if (activeRect == null) {
                    // WAJIB ambil frame bersih terverifikasi (withArrowsHidden + retry) sebelum detectBoardBox
                    val cleanDetectFrame = captureScreenPixelsWithAntiSelfCapture(
                        preHideTimestampNs = ts1,
                        preArrows = state.arrows,
                        boardRectForCheck = state.boardRect,
                        isFlipped = state.isFlipped,
                        suppressArrowsOnRestore = false
                    )
                    if (cleanDetectFrame == null) {
                        AnalysisRepository.updateState {
                            it.copy(statusMessage = "Menunggu frame bersih untuk auto-detect...")
                        }
                        withContext(Dispatchers.Main) { pushOverlayUpdate() }
                        withTimeoutOrNull(pollInterval) { immediateRescanSignal.receive() }
                        continue
                    }
                    val attempt = ChessComBoardDetector.detectBoardWithReason(
                        cleanDetectFrame.pixels, cleanDetectFrame.width, cleanDetectFrame.height, themeCfg
                    )
                    val detected = attempt.result
                    if (detected == null) {
                        AnalysisRepository.updateState {
                            it.copy(
                                boardRect = null,
                                detectedPalette = null,
                                validCellsCount = 0,
                                isBoardLocked = false,
                                statusMessage = attempt.failureReason ?: "Mencari papan (${themeCfg.preset.label})..."
                            )
                        }
                        withContext(Dispatchers.Main) { pushOverlayUpdate() }
                        withTimeoutOrNull(pollInterval) { immediateRescanSignal.receive() }
                        continue
                    }
                    activeRect = detected.boardRect
                    lockedBoardRect = activeRect
                    activeDetectedPalette = detected.detectedPalette
                    consecutiveValidationFailures = 0
                    forceCleanCapture = true
                    val paletteText = detected.detectedPalette?.summary() ?: themeCfg.preset.label
                    AnalysisRepository.updateState {
                        it.copy(
                            boardRect = activeRect,
                            detectedPalette = detected.detectedPalette,
                            validCellsCount = detected.validAlternatingCells,
                            isManualCalibration = false,
                            isBoardLocked = true,
                            statusMessage = "Grid: Auto (${detected.validAlternatingCells}/64 · $paletteText)"
                        )
                    }
                    withContext(Dispatchers.Main) { pushOverlayUpdate() }
                }

                val effectiveTheme = themeCfg.resolvedForPalette(activeDetectedPalette)

                // Cek Per-Square Significant Diff di luar garis tipis panah + badge (ring tepi petak tetap terpantau)
                val sample1 = ChessComBoardDetector.captureBoardRoiSampleInto(
                    pixels1, w1, activeRect, ROI_GRID_SAMPLES, roiSamplePoll
                )
                roiSamplePoll = sample1
                val prevSample = lastStableBoardSample
                val configChanged = currentConfigKey != lastConfigKey

                if (!forceCleanCapture && !configChanged && prevSample != null && lastAnalyzedFen != null) {
                    if (System.currentTimeMillis() < sameFenCooldownUntilMs) {
                        withTimeoutOrNull(pollInterval) { immediateRescanSignal.receive() }
                        continue
                    }
                    val diffResult = ChessComBoardDetector.computePerSquareMaskedDiff(
                        sampleA = prevSample,
                        sampleB = sample1,
                        gridSamples = ROI_GRID_SAMPLES,
                        arrows = state.arrows,
                        isFlipped = state.isFlipped,
                        arrowBadgeMode = visualCfg.arrowBadgeMode
                    )
                    if (!diffResult.shouldTriggerRecapture) {
                        // Papan diam / hanya noise kecil -> JANGAN sembunyikan panah!
                        withTimeoutOrNull(pollInterval) { immediateRescanSignal.receive() }
                        continue
                    }
                }

                // Jika terdeteksi perubahan signifikan -> konfirmasi stabilitas 120 ms (tunggu animasi selesai)
                val isConfirmedChange = !forceCleanCapture
                var preHideTs = ts1
                if (isConfirmedChange) {
                    delay(stabilityWait)
                    if (!isActive || AnalysisRepository.state.value.isPaused) continue

                    val confirmFrame = captureScreenPixelsDirect(slot = 1)
                    if (confirmFrame != null && confirmFrame.width == w1 && confirmFrame.height == h1) {
                        preHideTs = confirmFrame.timestampNs
                        val sample2 = ChessComBoardDetector.captureBoardRoiSampleInto(
                            confirmFrame.pixels, confirmFrame.width, activeRect, ROI_GRID_SAMPLES, roiSampleConfirm
                        )
                        roiSampleConfirm = sample2
                        val latestState = AnalysisRepository.state.value
                        val animDiff = ChessComBoardDetector.computeMaskedBoardDiff(
                            sampleA = sample1,
                            sampleB = sample2,
                            gridSamples = ROI_GRID_SAMPLES,
                            arrows = latestState.arrows,
                            isFlipped = latestState.isFlipped,
                            arrowBadgeMode = AnalysisRepository.visualConfig.value.arrowBadgeMode
                        )
                        if (animDiff > MASKED_STABLE_THRESHOLD) {
                            AnalysisRepository.updateState { it.copy(statusMessage = "Menunggu animasi...") }
                            withTimeoutOrNull(60L) { immediateRescanSignal.receive() }
                            continue
                        }
                    }
                }

                // TAHAP 2: Ambil frame bersih terverifikasi (maks. 3x retry). JANGAN fallback ke directFrame!
                val cleanFrame = captureScreenPixelsWithAntiSelfCapture(
                    preHideTimestampNs = preHideTs,
                    preArrows = AnalysisRepository.state.value.arrows,
                    boardRectForCheck = activeRect,
                    isFlipped = AnalysisRepository.state.value.isFlipped,
                    suppressArrowsOnRestore = isConfirmedChange
                )
                if (cleanFrame == null) {
                    // Frame masih kotor setelah 3x retry -> tolak frame, jaga baseline & previousGrid tetap utuh!
                    withTimeoutOrNull(pollInterval) { immediateRescanSignal.receive() }
                    continue
                }
                val (cleanPixels, cw, ch, _) = cleanFrame
                forceCleanCapture = false

                // Validasi checkerboard pada frame bersih; jaga previousGrid & lastActiveTurn hingga >= 5 gagal bersih
                if (!state.isManualCalibration) {
                    val validCells = ChessComBoardDetector.validateCheckerboard(cleanPixels, cw, ch, activeRect, effectiveTheme)
                    if (validCells < 48) {
                        consecutiveValidationFailures++
                        if (consecutiveValidationFailures >= REDETECT_FAILURE_THRESHOLD) {
                            lockedBoardRect = null
                            activeDetectedPalette = null
                            lastStableBoardSample = null
                            lastAnalyzedFen = null
                            lastActiveTurn = null
                            fenTracker = FenStateTracker()
                            sameFenCooldownUntilMs = 0L
                            consecutiveValidationFailures = 0
                            forceCleanCapture = true
                            AnalysisRepository.updateState {
                                it.copy(
                                    boardRect = null,
                                    detectedPalette = null,
                                    validCellsCount = 0,
                                    isBoardLocked = false,
                                    latestBoard = null,
                                    arrows = emptyList(),
                                    bestMoveShort = "",
                                    evalText = "--",
                                    latestEvalCp = null,
                                    latestEvalMate = null,
                                    statusMessage = "Tema/papan berubah (>=5 frame gagal), scan ulang Auto..."
                                )
                            }
                            withContext(Dispatchers.Main) { pushOverlayUpdate() }
                            withTimeoutOrNull(50L) { immediateRescanSignal.receive() }
                        } else {
                            // Pertahankan fenTracker.previousGrid & lastActiveTurn agar giliran tidak salah jatuh ke highlight
                            AnalysisRepository.updateState {
                                it.copy(
                                    validCellsCount = validCells,
                                    statusMessage = "Validasi papan ($validCells/64 · gagal $consecutiveValidationFailures/$REDETECT_FAILURE_THRESHOLD)"
                                )
                            }
                            withContext(Dispatchers.Main) { pushOverlayUpdate() }
                            withTimeoutOrNull(pollInterval) { immediateRescanSignal.receive() }
                        }
                        continue
                    } else {
                        consecutiveValidationFailures = 0
                    }
                }

                // Ekstrak kandidat sample bersih ke buffer ROI tersendiri
                val candidateCleanSample = ChessComBoardDetector.captureBoardRoiSampleInto(
                    cleanPixels, cw, activeRect, ROI_GRID_SAMPLES, roiSampleClean
                )
                roiSampleClean = candidateCleanSample

                val snapshot = ChessComBoardDetector.classifyBoard(
                    pixels = cleanPixels,
                    imgWidth = cw,
                    imgHeight = ch,
                    boardRect = activeRect,
                    theme = effectiveTheme,
                    templateStore = templateStore
                )

                if (snapshot.missingTemplates) {
                    AnalysisRepository.updateState {
                        it.copy(
                            validCellsCount = snapshot.validCheckerboardCells,
                            arrows = emptyList(),
                            bestMoveShort = "",
                            matchDiagText = "",
                            statusMessage = templateStore.templateSource.ifEmpty {
                                "Template Neo belum lengkap. Ekstrak 12 template di aplikasi."
                            },
                            diagnostics = it.diagnostics.copy(
                                templatesAvailable = false,
                                templateSource = templateStore.templateSource,
                                missingTemplates = templateStore.missingFiles
                            )
                        )
                    }
                    withContext(Dispatchers.Main) { pushOverlayUpdate() }
                    withTimeoutOrNull(pollInterval) { immediateRescanSignal.receive() }
                    continue
                }

                val currentState = AnalysisRepository.state.value
                val fenResult = FenBuilder.buildFen(
                    snapshot = snapshot,
                    tracker = fenTracker,
                    manualFlipOverride = currentState.manualFlipOverride,
                    manualTurnOverride = currentState.turnOverride
                )

                if (fenResult.isTransientIncompleteMove) {
                    // Perubahan hanya 1 petak (mid-animation / user baru mengangkat bidak) -> tunggu frame berikutnya tanpa merusak baseline/previousGrid
                    if (isConfirmedChange) withContext(Dispatchers.Main) { pushOverlayUpdate() }
                    withTimeoutOrNull(60L) { immediateRescanSignal.receive() }
                    continue
                }

                if (!fenResult.isValid) {
                    consecutiveInvalidFenFrames++
                    // Jangan timpa lastStableBoardSample saat FEN ilegal
                    val clearArrows = consecutiveInvalidFenFrames >= 3
                    AnalysisRepository.updateState {
                        it.copy(
                            validCellsCount = snapshot.validCheckerboardCells,
                            currentFen = fenResult.fen,
                            matchDiagText = snapshot.matchDiagSummary,
                            latestBoard = if (clearArrows) null else it.latestBoard,
                            arrows = if (clearArrows) emptyList() else it.arrows,
                            bestMoveShort = if (clearArrows) "" else it.bestMoveShort,
                            evalText = if (clearArrows) "--" else it.evalText,
                            statusMessage = "FEN ilegal: ${fenResult.validationError}"
                        )
                    }
                    withContext(Dispatchers.Main) { pushOverlayUpdate() }
                    withTimeoutOrNull(pollInterval) { immediateRescanSignal.receive() }
                    continue
                }

                // Commit baseline menggunakan salinan terisolasi (zero risiko aliasing antar buffer)
                val stableBuf = lastStableBoardSample
                lastStableBoardSample = if (stableBuf != null && stableBuf.size == candidateCleanSample.size) {
                    candidateCleanSample.copyInto(stableBuf)
                    stableBuf
                } else {
                    candidateCleanSample.clone()
                }
                consecutiveInvalidFenFrames = 0
                fenTracker = fenResult.nextTracker

                val openingMatch = OpeningBook.lookup(fenResult.fen, engineCfg.preferredOpening)
                val threatened = ThreatDetector.findAttackedFriendlyPieces(
                    board = fenResult.canonicalBoard,
                    friendlyIsWhite = fenResult.activeTurn == 'w'
                )

                val boardOrTurnChanged = fenResult.fen != lastAnalyzedFen || fenResult.activeTurn != lastActiveTurn
                if (boardOrTurnChanged || configChanged) {
                    if (boardOrTurnChanged) {
                        stockfishEngine.cancelSearch()
                    }
                    sameFenCooldownUntilMs = 0L
                    lastAnalyzedFen = fenResult.fen
                    lastActiveTurn = fenResult.activeTurn
                    lastConfigKey = currentConfigKey

                    // Kosongkan panah lama segera saat papan atau giliran berubah
                    AnalysisRepository.updateState {
                        it.copy(
                            validCellsCount = snapshot.validCheckerboardCells,
                            currentFen = fenResult.fen,
                            isFlipped = fenResult.isFlipped,
                            activeTurn = fenResult.activeTurn,
                            latestBoard = fenResult.canonicalBoard,
                            boardRect = activeRect,
                            detectedPalette = activeDetectedPalette,
                            openingName = openingMatch?.name.orEmpty(),
                            openingIsTheoryPriority = openingMatch?.matchesPreferred == true,
                            threatenedSquares = threatened,
                            matchDiagText = snapshot.matchDiagSummary,
                            arrows = if (boardOrTurnChanged) emptyList() else it.arrows,
                            bestMoveShort = if (boardOrTurnChanged) "" else it.bestMoveShort,
                            evalText = if (boardOrTurnChanged) "--" else it.evalText,
                            latestEvalCp = if (boardOrTurnChanged) null else it.latestEvalCp,
                            latestEvalMate = if (boardOrTurnChanged) null else it.latestEvalMate,
                            statusMessage = "Menganalisis (${if (fenResult.activeTurn == 'w') "Putih" else "Hitam"})..."
                        )
                    }
                    withContext(Dispatchers.Main) { pushOverlayUpdate() }

                    // Jalankan position fen -> go dalam satu jalur (Hash hangat tanpa ucinewgame)
                    val fenForSeed = fenResult.fen.hashCode()
                    stockfishEngine.analyzePosition(fenResult.fen, engineCfg) { searchResult ->
                        if (!StockfishEngine.shouldAcceptResult(
                                activeGeneration = stockfishEngine.currentGeneration(),
                                resultGeneration = searchResult.generation,
                                expectedFen = lastAnalyzedFen,
                                resultFen = searchResult.fen
                            )
                        ) {
                            return@analyzePosition
                        }

                        val consistentCandidates = searchResult.arrows.filter { arrow ->
                            FenBuilder.isMoveConsistentWithBoard(fenResult.canonicalBoard, fenResult.activeTurn, arrow)
                        }
                        if (consistentCandidates.isEmpty()) {
                            AnalysisRepository.updateState {
                                it.copy(
                                    arrows = emptyList(),
                                    bestMoveShort = "",
                                    evalText = "--",
                                    statusMessage = "Mismatch / Scan ulang"
                                )
                            }
                            mainHandler.post { pushOverlayUpdate() }
                            return@analyzePosition
                        }

                        val reranked = PlayStyleReranker.rerank(
                            candidates = consistentCandidates,
                            board = fenResult.canonicalBoard,
                            activeTurn = fenResult.activeTurn,
                            style = engineCfg.playStyle,
                            humanCalibrationEnabled = engineCfg.humanCalibrationEnabled,
                            humanCalibrationPct = engineCfg.humanCalibrationPct,
                            maxArrows = engineCfg.multiPv.coerceIn(1, 5),
                            seedHash = fenForSeed
                        )

                        val topArrow = reranked.first()
                        val shortMove = FenBuilder.formatShortMove(fenResult.canonicalBoard, topArrow)
                        val evalStr = topArrow.formatEval()

                        AnalysisRepository.updateState {
                            it.copy(
                                arrows = reranked,
                                evalText = evalStr,
                                latestEvalCp = topArrow.scoreCp,
                                latestEvalMate = topArrow.scoreMate,
                                latestDepth = topArrow.depth,
                                bestMoveShort = shortMove,
                                statusMessage = if (searchResult.isFinal) "Siap" else "Menganalisis d${topArrow.depth}..."
                            )
                        }
                        mainHandler.post { pushOverlayUpdate() }
                    }
                } else {
                    // Anti-loop baseline reset: FEN ternyata sama setelah re-check -> pulihkan panah & cooldown 750 ms
                    sameFenCooldownUntilMs = System.currentTimeMillis() + SAME_FEN_COOLDOWN_MS
                    AnalysisRepository.updateState {
                        it.copy(
                            validCellsCount = snapshot.validCheckerboardCells,
                            latestBoard = fenResult.canonicalBoard,
                            detectedPalette = activeDetectedPalette,
                            openingName = openingMatch?.name.orEmpty(),
                            openingIsTheoryPriority = openingMatch?.matchesPreferred == true,
                            threatenedSquares = threatened,
                            matchDiagText = snapshot.matchDiagSummary
                        )
                    }
                    if (isConfirmedChange) {
                        withContext(Dispatchers.Main) { pushOverlayUpdate() }
                    }
                }

                withTimeoutOrNull(pollInterval) {
                    immediateRescanSignal.receive()
                }
            }
        }
    }

    private fun buildEngineConfigKey(cfg: com.chessvision.analyzer.data.EngineConfig): String {
        return "${cfg.useMoveTime}|${cfg.depth}|${cfg.moveTimeMs}|${cfg.multiPv}|${cfg.threads}|${cfg.hashMb}|" +
            "${cfg.strengthMode}|${cfg.targetElo}|${cfg.skillLevel}|${cfg.playStyle}|${cfg.humanCalibrationEnabled}|${cfg.humanCalibrationPct}"
    }

    private fun pushOverlayUpdate() {
        overlayManager.updateOverlay(
            state = AnalysisRepository.state.value,
            visualConfig = AnalysisRepository.visualConfig.value,
            engineConfig = AnalysisRepository.engineConfig.value,
            sourceWidth = screenWidth,
            sourceHeight = screenHeight
        )
    }

    private data class CapturedFrame(
        val pixels: IntArray,
        val width: Int,
        val height: Int,
        val timestampNs: Long
    )

    private fun captureScreenPixelsDirect(slot: Int): CapturedFrame? {
        val reader = imageReader ?: return null
        return readLatestImagePixelsReusable(reader, slot)
    }

    private suspend fun captureScreenPixelsWithAntiSelfCapture(
        preHideTimestampNs: Long,
        preArrows: List<com.chessvision.analyzer.data.SearchArrow>,
        boardRectForCheck: Rect?,
        isFlipped: Boolean,
        suppressArrowsOnRestore: Boolean = false
    ): CapturedFrame? {
        val reader = imageReader ?: return null
        return overlayManager.withArrowsHidden(
            onDrainStale = { drainStaleImages(reader) },
            suppressArrowsOnRestore = suppressArrowsOnRestore
        ) {
            acquireVerifiedCleanFrame(
                preHideTimestampNs = preHideTimestampNs,
                maxRetries = MAX_CLEAN_CAPTURE_RETRIES,
                retryDelayMs = CLEAN_RETRY_DELAY_MS,
                onDrain = { drainStaleImages(reader) },
                acquire = { readLatestImagePixelsReusable(reader, slot = 2) },
                timestampOf = { it.timestampNs },
                isDirty = { frame ->
                    ChessComBoardDetector.hasDominantArrowPaletteResidue(
                        pixels = frame.pixels,
                        imgWidth = frame.width,
                        imgHeight = frame.height,
                        boardRect = boardRectForCheck,
                        arrows = preArrows,
                        isFlipped = isFlipped
                    )
                }
            )
        }
    }

    private fun readLatestImagePixelsReusable(reader: ImageReader, slot: Int): CapturedFrame? {
        var image: Image? = null
        return try {
            image = reader.acquireLatestImage() ?: return null
            val width = image.width
            val height = image.height
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * width

            val paddedWidth = width + rowPadding / pixelStride
            var bmp = reusableBitmap
            if (bmp == null || bmp.isRecycled || reusableBitmapW != paddedWidth || reusableBitmapH != height) {
                bmp?.recycle()
                bmp = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
                reusableBitmap = bmp
                reusableBitmapW = paddedWidth
                reusableBitmapH = height
            }
            bmp.copyPixelsFromBuffer(buffer)

            val needed = width * height
            val pixels = when (slot) {
                0 -> {
                    val cur = directPixelsA
                    if (cur != null && cur.size == needed) cur else IntArray(needed).also { directPixelsA = it }
                }
                1 -> {
                    val cur = directPixelsB
                    if (cur != null && cur.size == needed) cur else IntArray(needed).also { directPixelsB = it }
                }
                else -> {
                    val cur = cleanPixelsBuf
                    if (cur != null && cur.size == needed) cur else IntArray(needed).also { cleanPixelsBuf = it }
                }
            }
            val timestampNs = image.timestamp
            bmp.getPixels(pixels, 0, width, 0, 0, width, height)
            CapturedFrame(pixels, width, height, timestampNs)
        } catch (_: Exception) {
            null
        } finally {
            image?.close()
        }
    }

    private fun drainStaleImages(reader: ImageReader) {
        runCatching { reader.acquireLatestImage()?.close() }
    }

    private fun refreshDiagnostics() {
        val sfDiag = stockfishEngine.checkAvailability()
        val tmplDiag = templateStore.reload()
        AnalysisRepository.updateState {
            it.copy(
                diagnostics = sfDiag.copy(
                    templatesAvailable = tmplDiag.templatesAvailable,
                    templateSource = tmplDiag.templateSource,
                    missingTemplates = tmplDiag.missingTemplates
                )
            )
        }
    }

    private fun releaseProjectionResources(stopProjection: Boolean) {
        isSessionActive = false
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        reusableBitmap?.recycle()
        reusableBitmap = null
        reusableBitmapW = 0
        reusableBitmapH = 0
        directPixelsA = null
        directPixelsB = null
        cleanPixelsBuf = null
        lastStableBoardSample = null
        roiSamplePoll = null
        roiSampleConfirm = null
        roiSampleClean = null
        if (stopProjection) {
            runCatching { mediaProjection?.stop() }
        }
        mediaProjection = null
    }

    private fun stopCaptureAndSelf(
        fromProjectionStop: Boolean = false,
        reason: String = "Layanan dihentikan"
    ) {
        isSessionActive = false
        captureLoopJob?.cancel()
        commandJob?.cancel()
        capsJob?.cancel()
        visualConfigJob?.cancel()
        themeConfigJob?.cancel()
        serviceScope.launch { stockfishEngine.shutdown() }
        overlayManager.hideAll()
        releaseProjectionResources(stopProjection = !fromProjectionStop)

        AnalysisRepository.updateState {
            it.copy(
                isServiceRunning = false,
                isPaused = false,
                latestBoard = null,
                arrows = emptyList(),
                bestMoveShort = "",
                evalText = "--",
                latestEvalCp = null,
                latestEvalMate = null,
                threatenedSquares = emptyList(),
                statusMessage = reason
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        overlayManager.hideAll()
        releaseProjectionResources(stopProjection = true)
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, ScreenCaptureService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("ChessVision Overlay Aktif")
            .setContentText(text)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .setOngoing(true)
            .build()
    }
}
