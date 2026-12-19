package com.chessvision.analyzer.detector

import com.chessvision.analyzer.data.PieceType
import com.chessvision.analyzer.data.SearchArrow

data class FenStateTracker(
    val previousGrid: Array<Array<PieceType?>>? = null,
    val previousIsFlipped: Boolean = false,
    val previousTurn: Char = 'w',
    val castlingRights: String = "KQkq",
    val fullMoveNumber: Int = 1
)

data class FenBuildResult(
    val fen: String,
    val isValid: Boolean,
    val validationError: String?,
    val isFlipped: Boolean,
    val activeTurn: Char,
    val castlingRights: String,
    val canonicalBoard: Array<Array<PieceType?>>,
    val nextTracker: FenStateTracker,
    val isTransientIncompleteMove: Boolean = false
)

/**
 * Mengubah grid bidak 8x8 hasil deteksi menjadi FEN lengkap yang tervalidasi:
 * - Auto-orientasi (Putih di bawah vs Hitam di bawah)
 * - Deteksi giliran jalan berbasis diff papan (prioritas utama), fallback highlight kuning/krem
 * - Pelacakan hak rokade KQkq otomatis dari posisi raja & benteng
 * - Validasi jumlah raja, jumlah baris, dan larangan pion di baris 1/8
 */
object FenBuilder {

    fun buildFen(
        snapshot: BoardScanSnapshot,
        tracker: FenStateTracker,
        manualFlipOverride: Boolean?,
        manualTurnOverride: Char?
    ): FenBuildResult {
        val detectedFlip = detectOrientation(snapshot.grid, tracker.previousIsFlipped)
        val isFlipped = manualFlipOverride ?: detectedFlip

        // Konversi grid layar [row][col] -> koordinat standar catur [rankIdx 0..7 = rank 8..1][fileIdx 0..7 = a..h]
        val canonicalBoard = Array(8) { arrayOfNulls<PieceType>(8) }
        for (r in 0..7) {
            for (c in 0..7) {
                val piece = snapshot.grid[r][c]
                if (!isFlipped) {
                    canonicalBoard[r][c] = piece
                } else {
                    canonicalBoard[7 - r][7 - c] = piece
                }
            }
        }

        val isStartPosition = isStartingPosition(canonicalBoard)
        val prevGrid = tracker.previousGrid
        val boardChanged = prevGrid == null || !gridsEqual(canonicalBoard, prevGrid)

        // Deteksi giliran jalan ('w' / 'b'):
        // Utamakan Diff-Based Turn Inference saat prevGrid tersedia;
        // highlight kuning/krem hanya fallback saat scan pertama / perubahan ambigu (>4 petak).
        val (detectedTurn, isTransientIncomplete) = when {
            isStartPosition -> 'w' to false
            prevGrid == null -> inferTurnFromHighlight(snapshot, isFlipped, tracker.previousTurn) to false
            !boardChanged -> tracker.previousTurn to false // Seleksi highlight tanpa pindah bidak tidak membalik giliran
            else -> inferTurnFromBoardDiff(
                prevBoard = prevGrid,
                currBoard = canonicalBoard,
                snapshot = snapshot,
                isFlipped = isFlipped,
                previousTurn = tracker.previousTurn
            )
        }
        val activeTurn = if (isTransientIncomplete) {
            manualTurnOverride ?: tracker.previousTurn
        } else {
            manualTurnOverride ?: detectedTurn
        }

        // Hak rokade (KQkq)
        val castling = updateCastlingRights(
            board = canonicalBoard,
            previousCastling = if (prevGrid == null) null else tracker.castlingRights,
            isStartPosition = isStartPosition
        )

        val placement = encodePiecePlacement(canonicalBoard)
        val validationError = validateCanonicalBoard(canonicalBoard)
        val moveNum = if (isStartPosition) {
            1
        } else if (!isTransientIncomplete && boardChanged && activeTurn == 'w' && tracker.previousTurn == 'b') {
            tracker.fullMoveNumber + 1
        } else {
            tracker.fullMoveNumber
        }

        val fen = "$placement $activeTurn $castling - 0 $moveNum"
        val nextTracker = if (isTransientIncomplete) {
            tracker
        } else {
            FenStateTracker(
                previousGrid = copyGrid(canonicalBoard),
                previousIsFlipped = isFlipped,
                previousTurn = activeTurn,
                castlingRights = castling,
                fullMoveNumber = moveNum
            )
        }

        return FenBuildResult(
            fen = fen,
            isValid = validationError == null,
            validationError = validationError,
            isFlipped = isFlipped,
            activeTurn = activeTurn,
            castlingRights = castling,
            canonicalBoard = canonicalBoard,
            nextTracker = nextTracker,
            isTransientIncompleteMove = isTransientIncomplete
        )
    }

    /**
     * Memvalidasi apakah panah langkah UCI konsisten dengan posisi papan & giliran saat ini
     * sehingga tidak pernah menggambar panah langkah ilegal di atas papan.
     */
    fun isMoveConsistentWithBoard(
        board: Array<Array<PieceType?>>,
        activeTurn: Char,
        arrow: SearchArrow
    ): Boolean {
        val fromRow = 7 - arrow.fromRank
        val fromCol = arrow.fromFile
        val toRow = 7 - arrow.toRank
        val toCol = arrow.toFile
        if (fromRow !in 0..7 || fromCol !in 0..7 || toRow !in 0..7 || toCol !in 0..7) return false
        val originPiece = board[fromRow][fromCol] ?: return false
        val expectedWhite = activeTurn == 'w'
        if (originPiece.isWhite != expectedWhite) return false
        val targetPiece = board[toRow][toCol]
        if (targetPiece != null && targetPiece.isWhite == expectedWhite) return false
        return true
    }

    /**
     * Mengubah langkah UCI (mis. "e7e5", "g8f6", "e7e8q") menjadi notasi ringkas untuk Floating Pill.
     */
    fun formatShortMove(board: Array<Array<PieceType?>>, arrow: SearchArrow): String {
        val fromRow = 7 - arrow.fromRank
        val fromCol = arrow.fromFile
        val toRow = 7 - arrow.toRank
        val toCol = arrow.toFile
        val destFile = ('a' + arrow.toFile)
        val destRank = ('1' + arrow.toRank)
        val dest = "$destFile$destRank"

        val piece = if (fromRow in 0..7 && fromCol in 0..7) board[fromRow][fromCol] else null
        val isCapture = if (toRow in 0..7 && toCol in 0..7) board[toRow][toCol] != null else false

        if ((piece == PieceType.WK || piece == PieceType.BK) && kotlin.math.abs(toCol - fromCol) == 2) {
            return if (toCol > fromCol) "O-O" else "O-O-O"
        }

        val promoSuffix = arrow.promotion?.let { "=$it" } ?: ""
        return when (piece) {
            PieceType.WP, PieceType.BP, null -> {
                if (isCapture || (fromCol != toCol && piece != null)) {
                    "${'a' + fromCol}x$dest$promoSuffix"
                } else {
                    "$dest$promoSuffix"
                }
            }
            PieceType.WN, PieceType.BN -> "N${if (isCapture) "x" else ""}$dest"
            PieceType.WB, PieceType.BB -> "B${if (isCapture) "x" else ""}$dest"
            PieceType.WR, PieceType.BR -> "R${if (isCapture) "x" else ""}$dest"
            PieceType.WQ, PieceType.BQ -> "Q${if (isCapture) "x" else ""}$dest"
            PieceType.WK, PieceType.BK -> "K${if (isCapture) "x" else ""}$dest"
        }
    }

    internal fun detectOrientation(grid: Array<Array<PieceType?>>, fallbackFlip: Boolean): Boolean {
        var bottomWhite = 0
        var bottomBlack = 0
        var topWhite = 0
        var topBlack = 0

        for (r in 6..7) {
            for (c in 0..7) {
                val p = grid[r][c] ?: continue
                if (p.isWhite) bottomWhite++ else bottomBlack++
            }
        }
        for (r in 0..1) {
            for (c in 0..7) {
                val p = grid[r][c] ?: continue
                if (p.isWhite) topWhite++ else topBlack++
            }
        }

        val normalScore = (bottomWhite + topBlack) - (bottomBlack + topWhite)
        if (normalScore >= 4) return false // Putih di bawah
        if (normalScore <= -4) return true // Hitam di bawah

        // Cek posisi raja jika sudah masuk endgame
        var whiteKingRow = -1
        var blackKingRow = -1
        for (r in 0..7) {
            for (c in 0..7) {
                when (grid[r][c]) {
                    PieceType.WK -> whiteKingRow = r
                    PieceType.BK -> blackKingRow = r
                    else -> Unit
                }
            }
        }
        if (whiteKingRow in 6..7 && blackKingRow in 0..1) return false
        if (blackKingRow in 6..7 && whiteKingRow in 0..1) return true

        return fallbackFlip
    }

    /**
     * Menentukan giliran jalan dari perbandingan array papan stabil sebelumnya dan sekarang.
     * Menangani langkah normal, makan, en passant, promosi, dan rokade (2..4 petak berubah).
     * Mengembalikan Pair(turn, isTransientIncompleteMove).
     */
    internal fun inferTurnFromBoardDiff(
        prevBoard: Array<Array<PieceType?>>,
        currBoard: Array<Array<PieceType?>>,
        snapshot: BoardScanSnapshot,
        isFlipped: Boolean,
        previousTurn: Char
    ): Pair<Char, Boolean> {
        var changedCount = 0
        var vacatedWhite = false
        var vacatedBlack = false
        var arrivedWhite = false
        var arrivedBlack = false

        for (r in 0..7) {
            for (c in 0..7) {
                val prev = prevBoard[r][c]
                val curr = currBoard[r][c]
                if (prev == curr) continue
                changedCount++
                if (curr == null && prev != null) {
                    if (prev.isWhite) vacatedWhite = true else vacatedBlack = true
                } else if (curr != null) {
                    if (curr.isWhite) arrivedWhite = true else arrivedBlack = true
                }
            }
        }

        return when {
            changedCount == 0 -> previousTurn to false
            changedCount == 1 -> previousTurn to true // Animasi belum selesai / user baru angkat bidak
            changedCount in 2..4 -> when {
                arrivedWhite && !arrivedBlack && vacatedWhite -> 'b' to false // Putih baru jalan -> giliran Hitam
                arrivedBlack && !arrivedWhite && vacatedBlack -> 'w' to false // Hitam baru jalan -> giliran Putih
                else -> inferTurnFromHighlight(snapshot, isFlipped, previousTurn) to false
            }
            else -> inferTurnFromHighlight(snapshot, isFlipped, previousTurn) to false // >4 petak / undo cepat
        }
    }

    private fun inferTurnFromHighlight(
        snapshot: BoardScanSnapshot,
        isFlipped: Boolean,
        previousTurn: Char
    ): Char {
        var foundWhiteOnHighlight = false
        var foundBlackOnHighlight = false

        for ((r, c) in snapshot.highlightedCells) {
            val piece = snapshot.grid[r][c] ?: continue
            if (piece.isWhite) foundWhiteOnHighlight = true else foundBlackOnHighlight = true
        }

        return when {
            foundWhiteOnHighlight && !foundBlackOnHighlight -> 'b'
            foundBlackOnHighlight && !foundWhiteOnHighlight -> 'w'
            // Jika kedua petak highlight terisi (mis. rokade atau bug highlight), cek petak tujuan / raja
            foundWhiteOnHighlight && foundBlackOnHighlight -> if (previousTurn == 'w') 'b' else 'w'
            else -> previousTurn
        }
    }

    internal fun updateCastlingRights(
        board: Array<Array<PieceType?>>,
        previousCastling: String?,
        isStartPosition: Boolean
    ): String {
        if (isStartPosition) return "KQkq"

        // Konservatif jika baru mulai deteksi di tengah permainan: cek keberadaan raja & benteng di petak asal
        val base = previousCastling ?: "KQkq"

        val whiteKingHome = board[7][4] == PieceType.WK
        val whiteRookH1 = board[7][7] == PieceType.WR
        val whiteRookA1 = board[7][0] == PieceType.WR

        val blackKingHome = board[0][4] == PieceType.BK
        val blackRookH8 = board[0][7] == PieceType.BR
        val blackRookA8 = board[0][0] == PieceType.BR

        val sb = StringBuilder(4)
        if ('K' in base && whiteKingHome && whiteRookH1) sb.append('K')
        if ('Q' in base && whiteKingHome && whiteRookA1) sb.append('Q')
        if ('k' in base && blackKingHome && blackRookH8) sb.append('k')
        if ('q' in base && blackKingHome && blackRookA8) sb.append('q')

        return if (sb.isEmpty()) "-" else sb.toString()
    }

    fun validateCanonicalBoard(board: Array<Array<PieceType?>>): String? {
        if (board.size != 8 || board.any { it.size != 8 }) {
            return "Dimensi grid tidak valid (harus 8x8)"
        }
        var wkCount = 0
        var bkCount = 0

        for (r in 0..7) {
            for (c in 0..7) {
                when (val p = board[r][c]) {
                    PieceType.WK -> wkCount++
                    PieceType.BK -> bkCount++
                    PieceType.WP, PieceType.BP -> {
                        if (r == 0 || r == 7) {
                            return "Posisi tidak valid: terdapat pion di baris ${8 - r}"
                        }
                    }
                    else -> Unit
                }
            }
        }

        if (wkCount != 1) return "Jumlah raja putih harus 1 (terdeteksi $wkCount)"
        if (bkCount != 1) return "Jumlah raja hitam harus 1 (terdeteksi $bkCount)"
        return null
    }

    fun validateFenString(fen: String): String? {
        val parts = fen.trim().split(Regex("\\s+"))
        if (parts.isEmpty()) return "FEN kosong"
        val ranks = parts[0].split("/")
        if (ranks.size != 8) return "FEN harus memiliki 8 baris (ditemukan ${ranks.size})"

        var wkCount = 0
        var bkCount = 0

        for ((rankIdx, rankStr) in ranks.withIndex()) {
            var fileSum = 0
            for (ch in rankStr) {
                if (ch in '1'..'8') {
                    fileSum += (ch - '0')
                } else {
                    val piece = PieceType.fromFenChar(ch)
                        ?: return "Karakter bidak tidak dikenali: '$ch'"
                    fileSum++
                    if (piece == PieceType.WK) wkCount++
                    if (piece == PieceType.BK) bkCount++
                    if ((piece == PieceType.WP || piece == PieceType.BP) && (rankIdx == 0 || rankIdx == 7)) {
                        return "Pion tidak boleh berada di baris 1 atau 8"
                    }
                }
            }
            if (fileSum != 8) {
                return "Baris ${8 - rankIdx} tidak lengkap ($fileSum/8 petak)"
            }
        }

        if (wkCount != 1) return "Jumlah raja putih harus 1 (ditemukan $wkCount)"
        if (bkCount != 1) return "Jumlah raja hitam harus 1 (ditemukan $bkCount)"
        return null
    }

    private fun encodePiecePlacement(board: Array<Array<PieceType?>>): String {
        val sb = StringBuilder(64)
        for (r in 0..7) {
            var emptyRun = 0
            for (c in 0..7) {
                val p = board[r][c]
                if (p == null) {
                    emptyRun++
                } else {
                    if (emptyRun > 0) {
                        sb.append(emptyRun)
                        emptyRun = 0
                    }
                    sb.append(p.fenChar)
                }
            }
            if (emptyRun > 0) sb.append(emptyRun)
            if (r < 7) sb.append('/')
        }
        return sb.toString()
    }

    private fun isStartingPosition(board: Array<Array<PieceType?>>): Boolean {
        val expectedRank8 = arrayOf(
            PieceType.BR, PieceType.BN, PieceType.BB, PieceType.BQ,
            PieceType.BK, PieceType.BB, PieceType.BN, PieceType.BR
        )
        val expectedRank1 = arrayOf(
            PieceType.WR, PieceType.WN, PieceType.WB, PieceType.WQ,
            PieceType.WK, PieceType.WB, PieceType.WN, PieceType.WR
        )
        for (c in 0..7) {
            if (board[0][c] != expectedRank8[c]) return false
            if (board[1][c] != PieceType.BP) return false
            if (board[6][c] != PieceType.WP) return false
            if (board[7][c] != expectedRank1[c]) return false
            for (r in 2..5) {
                if (board[r][c] != null) return false
            }
        }
        return true
    }

    private fun gridsEqual(a: Array<Array<PieceType?>>, b: Array<Array<PieceType?>>): Boolean {
        for (r in 0..7) {
            for (c in 0..7) {
                if (a[r][c] != b[r][c]) return false
            }
        }
        return true
    }

    private fun copyGrid(src: Array<Array<PieceType?>>): Array<Array<PieceType?>> {
        return Array(8) { r -> src[r].clone() }
    }
}
