package com.chessvision.analyzer.data

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.roundToInt

enum class PlayStyle(val label: String, val shortDesc: String) {
    BALANCED("Seimbang", "Prioritaskan evaluasi objektif PV 1 Stockfish"),
    AGGRESSIVE("Agresif", "Utamakan tekanan ke raja, dorongan maju, dan serangan"),
    TACTICAL("Tactical", "Utamakan taktik tajam, makan bidak, skak, dan promosi"),
    SOLID("Solid", "Utamakan posisi aman, rokade, dan pertahanan rapat")
}

enum class OpeningPreference(val label: String, val keyword: String?) {
    AUTO("Otomatis / tanpa prioritas", null),
    ITALIAN("Italian Game", "Italian"),
    SICILIAN("Sicilian Defense", "Sicilian"),
    QUEENS_GAMBIT("Queen's Gambit", "Queen's Gambit"),
    LONDON("London System", "London"),
    FRENCH("French Defense", "French"),
    CARO_KANN("Caro-Kann", "Caro-Kann"),
    KINGS_INDIAN("King's Indian", "King's Indian")
}

enum class SpeedPreset(val label: String, val useMoveTime: Boolean, val moveTimeMs: Int, val depth: Int) {
    ULTRA_FAST("Ultra Cepat (80 ms)", true, 80, 8),
    FAST("Cepat (150 ms)", true, 150, 10),
    BALANCED("Seimbang (300 ms)", true, 300, 12),
    DEEP("Dalam (800 ms)", true, 800, 16),
    CUSTOM_DEPTH("Depth Manual", false, 300, 14)
}

enum class StrengthMode(val label: String) {
    MAX("Mode Max"),
    ELO("Batasi Elo"),
    SKILL_LEVEL("Skill Level")
}

enum class ArrowBadgeMode(val label: String) {
    NUMBER("Nomor"),
    EVAL("Eval"),
    WIN_PERCENT("Win%")
}

enum class EvalBarMode(val label: String) {
    ON_BOARD("Di papan"),
    IN_HEADER("Di header"),
    OFF("Mati")
}

enum class AppThemeMode(val label: String) {
    SYSTEM("Ikuti Sistem"),
    DARK("Gelap"),
    LIGHT("Terang")
}

object EvalMath {
    /**
     * Rumus logistik standar (cp -> Win% perspektif Putih, 0..100%).
     */
    fun cpToWinPercent(cp: Int): Float {
        val clamped = cp.coerceIn(-2000, 2000)
        val win = 50.0 + 50.0 * (2.0 / (1.0 + exp(-0.00368208 * clamped)) - 1.0)
        return win.toFloat().coerceIn(0f, 100f)
    }

    fun mateToWinPercent(mate: Int): Float {
        return when {
            mate > 0 -> 100f
            mate < 0 -> 0f
            else -> 50f
        }
    }

    fun formatWinPercent(scoreCp: Int?, scoreMate: Int?): String {
        scoreMate?.let { return "${mateToWinPercent(it).roundToInt()}%" }
        scoreCp?.let { return "${cpToWinPercent(it).roundToInt()}%" }
        return "--"
    }

    /**
     * Mengembalikan nilai proporsi Putih (0.04..0.96) untuk menggambar bar evaluasi.
     */
    fun whiteBarFraction(scoreCp: Int?, scoreMate: Int?): Float {
        scoreMate?.let { return if (it >= 0) 0.96f else 0.04f }
        scoreCp?.let { return (cpToWinPercent(it) / 100f).coerceIn(0.04f, 0.96f) }
        return 0.5f
    }
}

data class OpeningMatch(
    val name: String,
    val matchesPreferred: Boolean
)

/**
 * Tabel opening lokal statis (tanpa internet), dicocokkan langsung pada field piece placement FEN.
 */
object OpeningBook {

    private data class Entry(val placement: String, val name: String, val eco: String)

    private val entries = listOf(
        // Italian Game
        Entry("r1bqkbnr/pppp1ppp/2n5/4p3/2B1P3/5N2/PPPP1PPP/RNBQK2R", "Italian Game", "C50"),
        Entry("r1bqk1nr/pppp1ppp/2n5/2b1p3/2B1P3/5N2/PPPP1PPP/RNBQK2R", "Italian Game: Giuoco Piano", "C53"),
        Entry("r1bqkb1r/pppp1ppp/2n2n2/4p3/2B1P3/5N2/PPPP1PPP/RNBQK2R", "Italian Game: Two Knights", "C55"),
        Entry("r1bqk2r/pppp1ppp/2n2n2/2b1p3/2B1P3/3P1N2/PPP2PPP/RNBQK2R", "Italian Game: Giuoco Pianissimo", "C54"),
        // Ruy Lopez
        Entry("r1bqkbnr/pppp1ppp/2n5/1B2p3/4P3/5N2/PPPP1PPP/RNBQK2R", "Ruy Lopez", "C60"),
        // Sicilian Defense
        Entry("rnbqkbnr/pp1ppppp/8/2p5/4P3/8/PPPP1PPP/RNBQKBNR", "Sicilian Defense", "B20"),
        Entry("rnbqkbnr/pp1ppppp/8/2p5/4P3/5N2/PPPP1PPP/RNBQKB1R", "Sicilian Defense: Open", "B27"),
        Entry("rnbqkbnr/pp2pppp/3p4/2p5/4P3/5N2/PPPP1PPP/RNBQKB1R", "Sicilian Defense: Najdorf/Dragon Setup", "B50"),
        Entry("r1bqkbnr/pp1ppppp/2n5/2p5/4P3/5N2/PPPP1PPP/RNBQKB1R", "Sicilian Defense: Old/Classical", "B30"),
        // French Defense
        Entry("rnbqkbnr/pppp1ppp/4p3/8/4P3/8/PPPP1PPP/RNBQKBNR", "French Defense", "C00"),
        Entry("rnbqkbnr/ppp2ppp/4p3/3p4/3PP3/8/PPP2PPP/RNBQKBNR", "French Defense: Main Line", "C01"),
        // Caro-Kann Defense
        Entry("rnbqkbnr/pp1ppppp/2p5/8/4P3/8/PPPP1PPP/RNBQKBNR", "Caro-Kann Defense", "B10"),
        Entry("rnbqkbnr/pp2pppp/2p5/3p4/3PP3/8/PPP2PPP/RNBQKBNR", "Caro-Kann Defense: Main Line", "B12"),
        // Scandinavian
        Entry("rnbqkbnr/ppp1pppp/8/3p4/4P3/8/PPPP1PPP/RNBQKBNR", "Scandinavian Defense", "B01"),
        // Queen's Gambit
        Entry("rnbqkbnr/ppp1pppp/8/3p4/2PP4/8/PP2PPPP/RNBQKBNR", "Queen's Gambit", "D06"),
        Entry("rnbqkbnr/ppp2ppp/4p3/3p4/2PP4/8/PP2PPPP/RNBQKBNR", "Queen's Gambit Declined", "D30"),
        Entry("rnbqkbnr/ppp1pppp/8/8/2pP4/8/PP2PPPP/RNBQKBNR", "Queen's Gambit Accepted", "D20"),
        Entry("rnbqkbnr/pp2pppp/2p5/3p4/2PP4/8/PP2PPPP/RNBQKBNR", "Queen's Gambit: Slav Defense", "D10"),
        // London System
        Entry("rnbqkbnr/ppp1pppp/8/3p4/3P1B2/8/PPP1PPPP/RN1QKBNR", "London System", "D02"),
        Entry("rnbqkb1r/pppppppp/5n2/8/3P1B2/8/PPP1PPPP/RN1QKBNR", "London System", "A45"),
        Entry("rnbqkb1r/ppp1pppp/5n2/3p4/3P1B2/5N2/PPP1PPPP/RN1QKB1R", "London System", "D02"),
        Entry("rnbqkb1r/ppp2ppp/4pn2/3p4/3P1B2/4PN2/PPP2PPP/RN1QKB1R", "London System", "D02"),
        // King's Indian Defense
        Entry("rnbqkb1r/pppppp1p/5np1/8/2PP4/8/PP2PPPP/RNBQKBNR", "King's Indian Defense", "E60"),
        Entry("rnbqk2r/ppp1ppbp/3p1np1/8/2PPP3/2N5/PP3PPP/R1BQKBNR", "King's Indian Defense: Main Line", "E61"),
        // Early base moves
        Entry("rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR", "King's Pawn Opening", "B00"),
        Entry("rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR", "Open Game (1. e4 e5)", "C20"),
        Entry("rnbqkbnr/pppppppp/8/8/3P4/8/PPP1PPPP/RNBQKBNR", "Queen's Pawn Opening", "D00"),
        Entry("rnbqkbnr/ppp1pppp/8/3p4/3P4/8/PPP1PPPP/RNBQKBNR", "Closed Game (1. d4 d5)", "D00"),
        Entry("rnbqkb1r/pppppppp/5n2/8/3P4/8/PPP1PPPP/RNBQKBNR", "Indian Game (1. d4 Nf6)", "A45"),
        Entry("rnbqkbnr/pppppppp/8/8/2P5/8/PP1PPPPP/RNBQKBNR", "English Opening", "A10")
    ).associateBy { it.placement }

    fun lookup(fen: String, preferred: OpeningPreference = OpeningPreference.AUTO): OpeningMatch? {
        val placement = fen.trim().split(' ').firstOrNull().orEmpty()
        val entry = entries[placement] ?: return null
        val prefKey = preferred.keyword
        val matchesPref = prefKey != null && entry.name.contains(prefKey, ignoreCase = true)
        return OpeningMatch(name = "${entry.eco} · ${entry.name}", matchesPreferred = matchesPref)
    }
}

object PlayStyleReranker {

    private const val SAFE_CP_DROP = 30

    /**
     * Mengurutkan ulang kandidat langkah aman (selisih evaluasi <= 0.30 pion dari PV 1)
     * sesuai gaya main tanpa pernah memilih blunder besar atau mengorbankan mate paksa.
     */
    fun rerank(
        candidates: List<SearchArrow>,
        board: Array<Array<PieceType?>>,
        activeTurn: Char,
        style: PlayStyle,
        humanCalibrationEnabled: Boolean,
        humanCalibrationPct: Int,
        maxArrows: Int,
        seedHash: Int = 0
    ): List<SearchArrow> {
        if (candidates.isEmpty()) return emptyList()
        val sortedBase = candidates.sortedBy { it.multiPv }
        val top = sortedBase.first()

        // Jangan ubah mate paksa!
        if (top.scoreMate != null) {
            return sortedBase.take(maxArrows)
        }

        val topCp = top.scoreCp ?: return sortedBase.take(maxArrows)
        val isWhiteTurn = activeTurn == 'w'

        val safeCandidates = sortedBase.filter { cand ->
            val cp = cand.scoreCp ?: return@filter false
            val lossFromBest = if (isWhiteTurn) topCp - cp else cp - topCp
            lossFromBest <= SAFE_CP_DROP && cand.scoreMate == null
        }.ifEmpty { listOf(top) }

        val styled = if (style == PlayStyle.BALANCED || safeCandidates.size <= 1) {
            safeCandidates
        } else {
            val enemyKingPos = findKingPos(board, !isWhiteTurn)
            safeCandidates.sortedWith(
                compareByDescending<SearchArrow> { cand ->
                    scoreForStyle(cand, board, activeTurn, style, enemyKingPos)
                }.thenBy { it.multiPv }
            )
        }

        // Kalibrasi manusia: saat aktif, sesekali promosikan PV 2-3 aman sesuai persentase (0..50%)
        val calibrated = if (humanCalibrationEnabled && humanCalibrationPct > 0 && styled.size >= 2) {
            val roll = abs(seedHash) % 100
            if (roll < humanCalibrationPct.coerceIn(0, 50)) {
                val pickIdx = if (styled.size >= 3 && (abs(seedHash / 7) % 100) < 35) 2 else 1
                val picked = styled[pickIdx]
                listOf(picked) + styled.filterIndexed { idx, _ -> idx != pickIdx }
            } else {
                styled
            }
        } else {
            styled
        }

        val remaining = sortedBase.filter { base -> calibrated.none { it.uciMove == base.uciMove } }
        val combined = (calibrated + remaining).take(maxArrows.coerceIn(1, 5))
        return combined.mapIndexed { idx, arrow -> arrow.copy(multiPv = idx + 1) }
    }

    private fun scoreForStyle(
        arrow: SearchArrow,
        board: Array<Array<PieceType?>>,
        activeTurn: Char,
        style: PlayStyle,
        enemyKing: Pair<Int, Int>?
    ): Float {
        val fromRow = 7 - arrow.fromRank
        val fromCol = arrow.fromFile
        val toRow = 7 - arrow.toRank
        val toCol = arrow.toFile
        val piece = if (fromRow in 0..7 && fromCol in 0..7) board[fromRow][fromCol] else null
        val target = if (toRow in 0..7 && toCol in 0..7) board[toRow][toCol] else null
        val isWhite = activeTurn == 'w'

        val isCapture = target != null
        val isPromotion = arrow.promotion != null
        val isCastling = (piece == PieceType.WK || piece == PieceType.BK) && abs(toCol - fromCol) == 2
        val advanceDelta = if (isWhite) (arrow.toRank - arrow.fromRank) else (arrow.fromRank - arrow.toRank)
        val movesCloserToEnemyKing = enemyKing?.let { (kr, kc) ->
            val beforeDist = abs(fromRow - kr) + abs(fromCol - kc)
            val afterDist = abs(toRow - kr) + abs(toCol - kc)
            (beforeDist - afterDist).toFloat()
        } ?: 0f
        val givesCheck = deliversCheck(board, arrow, isWhite)

        return when (style) {
            PlayStyle.BALANCED -> 0f
            PlayStyle.AGGRESSIVE -> {
                (if (givesCheck) 3.0f else 0f) +
                    (if (isCapture) 1.6f else 0f) +
                    (if (isPromotion) 3.5f else 0f) +
                    (advanceDelta.coerceAtLeast(0) * 0.6f) +
                    (movesCloserToEnemyKing * 0.8f)
            }
            PlayStyle.TACTICAL -> {
                (if (givesCheck) 4.0f else 0f) +
                    (if (isCapture) 3.5f else 0f) +
                    (if (isPromotion) 5.0f else 0f)
            }
            PlayStyle.SOLID -> {
                (if (isCastling) 4.0f else 0f) +
                    (if (!isCapture && !givesCheck) 1.2f else 0f) +
                    (if (piece == PieceType.WP || piece == PieceType.BP) 0.3f else 0.5f) -
                    (if (advanceDelta >= 3) 0.8f else 0f)
            }
        }
    }

    private fun deliversCheck(board: Array<Array<PieceType?>>, arrow: SearchArrow, moverIsWhite: Boolean): Boolean {
        val sim = Array(8) { r -> board[r].clone() }
        val fr = 7 - arrow.fromRank
        val fc = arrow.fromFile
        val tr = 7 - arrow.toRank
        val tc = arrow.toFile
        if (fr !in 0..7 || fc !in 0..7 || tr !in 0..7 || tc !in 0..7) return false
        val piece = sim[fr][fc] ?: return false
        sim[fr][fc] = null
        sim[tr][tc] = arrow.promotion?.let { promo ->
            PieceType.fromFenChar(if (moverIsWhite) promo.uppercaseChar() else promo.lowercaseChar())
        } ?: piece
        val enemyKing = findKingPos(sim, !moverIsWhite) ?: return false
        return ThreatDetector.isSquareAttackedBy(sim, enemyKing.first, enemyKing.second, moverIsWhite)
    }

    private fun findKingPos(board: Array<Array<PieceType?>>, isWhite: Boolean): Pair<Int, Int>? {
        val target = if (isWhite) PieceType.WK else PieceType.BK
        for (r in 0..7) {
            for (c in 0..7) {
                if (board[r][c] == target) return r to c
            }
        }
        return null
    }
}

/**
 * Pendeteksi ancaman lawan (Opponent Threat Detector) murni dari grid 8x8 saat ini.
 * Mengembalikan koordinat [row, col] (canonical 0..7 = rank 8..1, file a..h) bidak sendiri
 * yang sedang diserang oleh minimal satu bidak lawan.
 */
object ThreatDetector {

    private val KNIGHT_DELTAS = arrayOf(
        -2 to -1, -2 to 1, -1 to -2, -1 to 2,
        1 to -2, 1 to 2, 2 to -1, 2 to 1
    )
    private val BISHOP_DIRS = arrayOf(-1 to -1, -1 to 1, 1 to -1, 1 to 1)
    private val ROOK_DIRS = arrayOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1)

    fun findAttackedFriendlyPieces(
        board: Array<Array<PieceType?>>,
        friendlyIsWhite: Boolean
    ): List<Pair<Int, Int>> {
        val threatened = mutableListOf<Pair<Int, Int>>()
        val enemyIsWhite = !friendlyIsWhite
        for (r in 0..7) {
            for (c in 0..7) {
                val p = board[r][c] ?: continue
                if (p.isWhite == friendlyIsWhite && isSquareAttackedBy(board, r, c, enemyIsWhite)) {
                    threatened.add(r to c)
                }
            }
        }
        return threatened
    }

    fun isSquareAttackedBy(
        board: Array<Array<PieceType?>>,
        targetRow: Int,
        targetCol: Int,
        attackerIsWhite: Boolean
    ): Boolean {
        // Serangan pion lawan
        val pawnRow = if (attackerIsWhite) targetRow + 1 else targetRow - 1
        val enemyPawn = if (attackerIsWhite) PieceType.WP else PieceType.BP
        if (pawnRow in 0..7) {
            if (targetCol - 1 in 0..7 && board[pawnRow][targetCol - 1] == enemyPawn) return true
            if (targetCol + 1 in 0..7 && board[pawnRow][targetCol + 1] == enemyPawn) return true
        }

        // Serangan kuda lawan
        val enemyKnight = if (attackerIsWhite) PieceType.WN else PieceType.BN
        for ((dr, dc) in KNIGHT_DELTAS) {
            val r = targetRow + dr
            val c = targetCol + dc
            if (r in 0..7 && c in 0..7 && board[r][c] == enemyKnight) return true
        }

        // Serangan raja lawan
        val enemyKing = if (attackerIsWhite) PieceType.WK else PieceType.BK
        for (dr in -1..1) {
            for (dc in -1..1) {
                if (dr == 0 && dc == 0) continue
                val r = targetRow + dr
                val c = targetCol + dc
                if (r in 0..7 && c in 0..7 && board[r][c] == enemyKing) return true
            }
        }

        // Serangan diagonal (Gajah / Menteri)
        val enemyBishop = if (attackerIsWhite) PieceType.WB else PieceType.BB
        val enemyQueen = if (attackerIsWhite) PieceType.WQ else PieceType.BQ
        for ((dr, dc) in BISHOP_DIRS) {
            var r = targetRow + dr
            var c = targetCol + dc
            while (r in 0..7 && c in 0..7) {
                val p = board[r][c]
                if (p != null) {
                    if (p == enemyBishop || p == enemyQueen) return true
                    break
                }
                r += dr
                c += dc
            }
        }

        // Serangan lurus (Benteng / Menteri)
        val enemyRook = if (attackerIsWhite) PieceType.WR else PieceType.BR
        for ((dr, dc) in ROOK_DIRS) {
            var r = targetRow + dr
            var c = targetCol + dc
            while (r in 0..7 && c in 0..7) {
                val p = board[r][c]
                if (p != null) {
                    if (p == enemyRook || p == enemyQueen) return true
                    break
                }
                r += dr
                c += dc
            }
        }

        return false
    }
}

/**
 * Menghitung posisi badge nomor/eval/win% panah yang bebas tumpang tindih
 * (mis. ketika d2->d4 dan d2->d3 berada di lajur yang sama).
 */
object ArrowBadgePlacement {

    data class BadgePoint(val x: Float, val y: Float)

    fun resolveNonOverlappingBadges(
        anchors: List<BadgePoint>,
        minDistance: Float
    ): List<BadgePoint> {
        val placed = mutableListOf<BadgePoint>()
        for ((idx, anchor) in anchors.withIndex()) {
            var candidate = anchor
            var attempt = 0
            while (attempt < 10 && placed.any { hypot((it.x - candidate.x).toDouble(), (it.y - candidate.y).toDouble()) < minDistance }) {
                attempt++
                val ring = (attempt + 1) / 2
                val sign = if (attempt % 2 == 1) 1f else -1f
                // Geser menyamping (atau diagonal bila masih bentrok) agar badge 1 & 2 terpisah rapi
                val offsetX = sign * ring * minDistance * 0.92f
                val offsetY = if (attempt >= 4) -ring * minDistance * 0.35f else 0f
                candidate = BadgePoint(anchor.x + offsetX, anchor.y + offsetY)
            }
            if (idx == 0) {
                placed.add(anchor)
            } else {
                placed.add(candidate)
            }
        }
        return placed
    }
}
