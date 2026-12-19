package com.chessvision.analyzer.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.chessvision.analyzer.data.AnalysisRepository
import com.chessvision.analyzer.data.AnalysisState
import com.chessvision.analyzer.data.BoardThemeConfig
import com.chessvision.analyzer.data.EngineConfig
import com.chessvision.analyzer.data.OpeningBook
import com.chessvision.analyzer.data.SearchArrow
import com.chessvision.analyzer.data.VisualConfig
import com.chessvision.analyzer.detector.FenBuilder
import com.chessvision.analyzer.detector.PieceTemplateStore
import com.chessvision.analyzer.detector.TemplateExtractor
import com.chessvision.analyzer.engine.StockfishEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ManualTestResult(
    val fen: String = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1",
    val evalText: String = "--",
    val openingName: String = "",
    val arrows: List<SearchArrow> = emptyList(),
    val infoMessage: String = ""
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val templateStore = PieceTemplateStore(application)
    private val localEngine = StockfishEngine(application)

    val analysisState: StateFlow<AnalysisState> = AnalysisRepository.state
    val engineConfig: StateFlow<EngineConfig> = AnalysisRepository.engineConfig
    val visualConfig: StateFlow<VisualConfig> = AnalysisRepository.visualConfig
    val themeConfig: StateFlow<BoardThemeConfig> = AnalysisRepository.themeConfig

    private val _manualTest = MutableStateFlow(ManualTestResult())
    val manualTest: StateFlow<ManualTestResult> = _manualTest.asStateFlow()

    init {
        refreshDiagnostics()
    }

    fun refreshDiagnostics() {
        viewModelScope.launch(Dispatchers.IO) {
            val sf = localEngine.checkAvailability()
            val tmpl = templateStore.reload()
            val caps = localEngine.capabilities.value
            AnalysisRepository.updateState {
                it.copy(
                    uciCapabilities = caps,
                    diagnostics = sf.copy(
                        templatesAvailable = tmpl.templatesAvailable,
                        templateSource = tmpl.templateSource,
                        missingTemplates = tmpl.missingTemplates
                    )
                )
            }
        }
    }

    fun updateEngineConfig(transform: (EngineConfig) -> EngineConfig) {
        AnalysisRepository.updateEngineConfig(transform)
    }

    fun updateVisualConfig(transform: (VisualConfig) -> VisualConfig) {
        AnalysisRepository.updateVisualConfig(transform)
    }

    fun updateThemeConfig(transform: (BoardThemeConfig) -> BoardThemeConfig) {
        AnalysisRepository.updateThemeConfig(transform)
    }

    fun resetDefaultGreenTheme() {
        AnalysisRepository.updateThemeConfig { BoardThemeConfig() }
    }

    fun analyzeManualFen(fenInput: String) {
        val trimmed = fenInput.trim()
        val error = FenBuilder.validateFenString(trimmed)
        if (error != null) {
            _manualTest.update {
                it.copy(fen = trimmed, arrows = emptyList(), evalText = "--", openingName = "", infoMessage = "FEN ilegal: $error")
            }
            return
        }
        val op = OpeningBook.lookup(trimmed, engineConfig.value.preferredOpening)?.name.orEmpty()
        _manualTest.update {
            it.copy(fen = trimmed, openingName = op, arrows = emptyList(), evalText = "--", infoMessage = "Menjalankan Stockfish...")
        }
        viewModelScope.launch(Dispatchers.IO) {
            val diag = localEngine.checkAvailability()
            if (!diag.stockfishAvailable) {
                _manualTest.update {
                    it.copy(infoMessage = diag.stockfishError ?: "libstockfish.so belum tersedia.")
                }
                return@launch
            }
            localEngine.analyzePosition(trimmed, engineConfig.value) { res ->
                if (!StockfishEngine.shouldAcceptResult(
                        activeGeneration = localEngine.currentGeneration(),
                        resultGeneration = res.generation,
                        expectedFen = _manualTest.value.fen,
                        resultFen = res.fen
                    )
                ) {
                    return@analyzePosition
                }
                AnalysisRepository.updateState { it.copy(uciCapabilities = localEngine.capabilities.value) }
                _manualTest.update {
                    it.copy(
                        arrows = res.arrows.take(engineConfig.value.multiPv.coerceIn(1, 5)),
                        evalText = res.evalText,
                        infoMessage = if (res.isFinal) {
                            "Best: ${res.arrows.firstOrNull()?.uciMove ?: "-"} (${res.evalText})"
                        } else {
                            "Depth ${res.arrows.firstOrNull()?.depth ?: 0} · ${res.evalText}"
                        }
                    )
                }
            }
        }
    }

    fun extractTemplatesFromUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val bitmap = decodeScaledBitmap(uri, maxDim = 1800)
            if (bitmap == null) {
                AnalysisRepository.updateState {
                    it.copy(statusMessage = "Gagal membuka screenshot untuk ekstraksi template.")
                }
                return@launch
            }
            val res = TemplateExtractor.extractFromStartingScreenshot(
                context = getApplication(),
                screenshot = bitmap,
                theme = themeConfig.value
            )
            bitmap.recycle()

            val tmplDiag = templateStore.reload()
            val sfDiag = localEngine.checkAvailability()
            AnalysisRepository.updateState {
                it.copy(
                    statusMessage = res.message,
                    diagnostics = sfDiag.copy(
                        templatesAvailable = tmplDiag.templatesAvailable,
                        templateSource = tmplDiag.templateSource,
                        missingTemplates = tmplDiag.missingTemplates
                    )
                )
            }
        }
    }

    fun resetLocalTemplates() {
        viewModelScope.launch(Dispatchers.IO) {
            val tmplDiag = templateStore.clearLocalTemplates()
            val sfDiag = localEngine.checkAvailability()
            AnalysisRepository.updateState {
                it.copy(
                    arrows = emptyList(),
                    bestMoveShort = "",
                    evalText = "--",
                    matchDiagText = "",
                    statusMessage = "Template lokal dihapus. Ekstrak ulang 12 template Neo.",
                    diagnostics = sfDiag.copy(
                        templatesAvailable = tmplDiag.templatesAvailable,
                        templateSource = tmplDiag.templateSource,
                        missingTemplates = tmplDiag.missingTemplates
                    )
                )
            }
        }
    }

    private fun decodeScaledBitmap(uri: Uri, maxDim: Int): Bitmap? {
        return try {
            val resolver = getApplication<Application>().contentResolver
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            val longest = maxOf(opts.outWidth, opts.outHeight)
            var sampleSize = 1
            while (longest / sampleSize > maxDim) sampleSize *= 2
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
        } catch (_: Exception) {
            null
        }
    }

    override fun onCleared() {
        super.onCleared()
        viewModelScope.launch(Dispatchers.IO) { localEngine.shutdown() }
    }
}
