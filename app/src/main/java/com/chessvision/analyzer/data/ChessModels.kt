package com.chessvision.analyzer.data

import android.graphics.Color
import android.graphics.Rect

enum class PieceType(
    val code: String,
    val fenChar: Char,
    val isWhite: Boolean
) {
    WK("wk", 'K', true),
    WQ("wq", 'Q', true),
    WR("wr", 'R', true),
    WB("wb", 'B', true),
    WN("wn", 'N', true),
    WP("wp", 'P', true),
    BK("bk", 'k', false),
    BQ("bq", 'q', false),
    BR("br", 'r', false),
    BB("bb", 'b', false),
    BN("bn", 'n', false),
    BP("bp", 'p', false);

    companion object {
        fun fromCode(code: String): PieceType? = entries.firstOrNull { it.code == code }
        fun fromFenChar(c: Char): PieceType? = entries.firstOrNull { it.fenChar == c }
    }
}

enum class BoardThemePreset(
    val label: String,
    val lightColor: Int,
    val darkColor: Int,
    val highlightLightColor: Int,
    val highlightDarkColor: Int
) {
    AUTO("Otomatis", 0xFFEBECD0.toInt(), 0xFF739552.toInt(), 0xFFF5F682.toInt(), 0xFFB9CA43.toInt()),
    GREEN("Green", 0xFFEBECD0.toInt(), 0xFF739552.toInt(), 0xFFF5F682.toInt(), 0xFFB9CA43.toInt()),
    BROWN("Brown", 0xFFF0D9B5.toInt(), 0xFFB58863.toInt(), 0xFFCDD26A.toInt(), 0xFFAAA23A.toInt()),
    BLUE("Blue", 0xFFDEE3E6.toInt(), 0xFF6C8EAD.toInt(), 0xFF93CBEB.toInt(), 0xFF3E82B8.toInt()),
    PURPLE("Purple", 0xFFE8E3F0.toInt(), 0xFF8877B7.toInt(), 0xFFD2B4F5.toInt(), 0xFF684FA3.toInt()),
    GRAY("Gray", 0xFFCBCBCB.toInt(), 0xFF7D7D7D.toInt(), 0xFFD9C878.toInt(), 0xFFAFA256.toInt()),
    CUSTOM("Kustom", 0xFFEBECD0.toInt(), 0xFF739552.toInt(), 0xFFF5F682.toInt(), 0xFFB9CA43.toInt())
}

data class DetectedBoardPalette(
    val lightColor: Int,
    val darkColor: Int,
    val source: String = "Auto"
) {
    fun lightHex(): String = String.format("#%06X", 0xFFFFFF and lightColor)
    fun darkHex(): String = String.format("#%06X", 0xFFFFFF and darkColor)
    fun summary(): String = "$source (${lightHex()} / ${darkHex()})"
}

data class BoardThemeConfig(
    val lightSquareColor: Int = 0xFFEBECD0.toInt(),
    val darkSquareColor: Int = 0xFF739552.toInt(),
    val highlightLightColor: Int = 0xFFF5F682.toInt(),
    val highlightDarkColor: Int = 0xFFB9CA43.toInt(),
    val colorTolerance: Int = 20,
    val preset: BoardThemePreset = BoardThemePreset.AUTO
) {
    fun toHex(color: Int): String = String.format("#%06X", 0xFFFFFF and color)

    fun resolvedForPalette(palette: DetectedBoardPalette?): BoardThemeConfig {
        return if (palette != null && preset == BoardThemePreset.AUTO) {
            copy(
                lightSquareColor = palette.lightColor,
                darkSquareColor = palette.darkColor
            )
        } else {
            this
        }
    }

    fun withPreset(nextPreset: BoardThemePreset): BoardThemeConfig {
        return if (nextPreset == BoardThemePreset.CUSTOM || nextPreset == BoardThemePreset.AUTO) {
            copy(preset = nextPreset)
        } else {
            copy(
                preset = nextPreset,
                lightSquareColor = nextPreset.lightColor,
                darkSquareColor = nextPreset.darkColor,
                highlightLightColor = nextPreset.highlightLightColor,
                highlightDarkColor = nextPreset.highlightDarkColor
            )
        }
    }

    companion object {
        fun parseHexOrDefault(hex: String, fallback: Int): Int {
            return try {
                val normalized = if (hex.startsWith("#")) hex else "#$hex"
                Color.parseColor(normalized)
            } catch (_: IllegalArgumentException) {
                fallback
            }
        }
    }
}

data class EngineConfig(
    val speedPreset: SpeedPreset = SpeedPreset.BALANCED,
    val useMoveTime: Boolean = true,
    val depth: Int = 12,
    val moveTimeMs: Int = 300,
    val threads: Int = 2,
    val hashMb: Int = 64,
    val multiPv: Int = 2,
    val strengthMode: StrengthMode = StrengthMode.MAX,
    val targetElo: Int = 1800,
    val skillLevel: Int = 10,
    val playStyle: PlayStyle = PlayStyle.BALANCED,
    val preferredOpening: OpeningPreference = OpeningPreference.AUTO,
    val humanCalibrationEnabled: Boolean = false,
    val humanCalibrationPct: Int = 15,
    val pollIntervalMs: Long = 120L,
    val stabilityWaitMs: Long = 120L,
    val captureIntervalMs: Long = 120L
) {
    fun activeModeSummary(eloMin: Int = 1320, eloMax: Int = 3190): String {
        val strength = when (strengthMode) {
            StrengthMode.MAX -> "Max"
            StrengthMode.ELO -> "Elo ${targetElo.coerceIn(eloMin, eloMax)}"
            StrengthMode.SKILL_LEVEL -> "Skill $skillLevel"
        }
        val limit = if (useMoveTime) "${moveTimeMs}ms" else "d$depth"
        return "$strength · ${playStyle.label} · $limit · PV$multiPv"
    }
}

data class VisualConfig(
    val arrowBadgeMode: ArrowBadgeMode = ArrowBadgeMode.NUMBER,
    val evalBarMode: EvalBarMode = EvalBarMode.ON_BOARD,
    val showOpeningName: Boolean = true,
    val showThreatDetector: Boolean = true,
    val fullScreenMode: Boolean = false,
    val appThemeMode: AppThemeMode = AppThemeMode.SYSTEM,
    val dynamicColorEnabled: Boolean = true
)

data class UciCapabilities(
    val engineName: String = "Stockfish 19 (arm64-v8a)",
    val supportsUciElo: Boolean = true,
    val uciEloMin: Int = 1320,
    val uciEloMax: Int = 3190,
    val supportsSkillLevel: Boolean = true,
    val skillLevelMin: Int = 0,
    val skillLevelMax: Int = 20
)

data class SearchArrow(
    val multiPv: Int,
    val uciMove: String,
    val fromFile: Int, // 0..7 (a..h)
    val fromRank: Int, // 0..7 (rank 1..8)
    val toFile: Int,   // 0..7 (a..h)
    val toRank: Int,   // 0..7 (rank 1..8)
    val promotion: Char? = null,
    val scoreCp: Int? = null,   // Normalized to White perspective
    val scoreMate: Int? = null, // Normalized to White perspective
    val depth: Int = 0
) {
    fun formatEval(): String {
        scoreMate?.let { mate ->
            return if (mate >= 0) "M$mate" else "-M${-mate}"
        }
        scoreCp?.let { cp ->
            val pawns = cp / 100.0
            return if (cp >= 0) String.format("+%.2f", pawns) else String.format("%.2f", pawns)
        }
        return "--"
    }

    fun formatCompactEval(): String {
        scoreMate?.let { mate ->
            return if (mate >= 0) "M$mate" else "-M${-mate}"
        }
        scoreCp?.let { cp ->
            val pawns = cp / 100.0
            return if (cp >= 0) String.format("+%.1f", pawns) else String.format("%.1f", pawns)
        }
        return "--"
    }
}

data class BoardDetectionResult(
    val boardRect: Rect,
    val confidence: Float,
    val validAlternatingCells: Int,
    val detectedPalette: DetectedBoardPalette? = null
)

data class DiagnosticStatus(
    val stockfishAvailable: Boolean = false,
    val stockfishPath: String = "",
    val stockfishError: String? = null,
    val templatesAvailable: Boolean = false,
    val templateSource: String = "Belum ada",
    val missingTemplates: List<String> = PieceType.entries.map { "${it.code}.png" }
)

data class AnalysisState(
    val isServiceRunning: Boolean = false,
    val isPaused: Boolean = false,
    val arrowsVisible: Boolean = true,
    val showDebugGrid: Boolean = false,
    val isFlipped: Boolean = false,
    val manualFlipOverride: Boolean? = null,
    val turnOverride: Char? = null, // null = auto, 'w' or 'b'
    val activeTurn: Char = 'w',
    val boardRect: Rect? = null,
    val validCellsCount: Int = 0,
    val isManualCalibration: Boolean = false,
    val isBoardLocked: Boolean = false,
    val detectedPalette: DetectedBoardPalette? = null,
    val currentFen: String = "",
    val evalText: String = "--",
    val latestEvalCp: Int? = null,
    val latestEvalMate: Int? = null,
    val latestDepth: Int = 0,
    val bestMoveShort: String = "",
    val openingName: String = "",
    val openingIsTheoryPriority: Boolean = false,
    val threatenedSquares: List<Pair<Int, Int>> = emptyList(), // canonical (row, col)
    val latestBoard: Array<Array<PieceType?>>? = null,
    val matchDiagText: String = "",
    val arrows: List<SearchArrow> = emptyList(),
    val statusMessage: String = "Siap memulai analisis",
    val uciCapabilities: UciCapabilities = UciCapabilities(),
    val diagnostics: DiagnosticStatus = DiagnosticStatus()
)

sealed interface ServiceCommand {
    data object RescanBoard : ServiceCommand
    data object TogglePause : ServiceCommand
    data object ToggleArrows : ServiceCommand
    data object ToggleDebugGrid : ServiceCommand
    data object ToggleFlip : ServiceCommand
    data object CycleTurnOverride : ServiceCommand
    data class SetTurnOverride(val turn: Char?) : ServiceCommand
    data class SetFlipOverride(val flip: Boolean?) : ServiceCommand
    data object OpenManualCalibration : ServiceCommand
    data class ApplyManualCalibration(val rect: Rect) : ServiceCommand
    data object UseAutoCalibration : ServiceCommand
    data object StopService : ServiceCommand
}
