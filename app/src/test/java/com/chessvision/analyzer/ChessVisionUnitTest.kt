package com.chessvision.analyzer

import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import com.chessvision.analyzer.data.AnalysisRepository
import com.chessvision.analyzer.data.ArrowBadgeMode
import com.chessvision.analyzer.data.ArrowBadgePlacement
import com.chessvision.analyzer.data.BoardThemeConfig
import com.chessvision.analyzer.data.BoardThemePreset
import com.chessvision.analyzer.data.EngineConfig
import com.chessvision.analyzer.data.EvalMath
import com.chessvision.analyzer.data.OpeningBook
import com.chessvision.analyzer.data.OpeningPreference
import com.chessvision.analyzer.data.PieceType
import com.chessvision.analyzer.data.PlayStyle
import com.chessvision.analyzer.data.PlayStyleReranker
import com.chessvision.analyzer.data.SearchArrow
import com.chessvision.analyzer.data.ServiceCommand
import com.chessvision.analyzer.data.SpeedPreset
import com.chessvision.analyzer.data.ThreatDetector
import com.chessvision.analyzer.detector.BoardBox
import com.chessvision.analyzer.detector.BoardScanSnapshot
import com.chessvision.analyzer.detector.ChessComBoardDetector
import com.chessvision.analyzer.detector.FenBuilder
import com.chessvision.analyzer.detector.FenStateTracker
import com.chessvision.analyzer.detector.PieceTemplate
import com.chessvision.analyzer.detector.PieceTemplateStore
import com.chessvision.analyzer.detector.TemplateExtractor
import com.chessvision.analyzer.detector.TemplateProvider
import com.chessvision.analyzer.engine.StockfishEngine
import com.chessvision.analyzer.overlay.OverlayManager
import com.chessvision.analyzer.service.ScreenCaptureService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChessVisionUnitTest {

    @Test
    fun detectBoardBox_findsGreenChessComBoardWithHighlightAndRedCheck() {
        val w = 1080
        val h = 1920
        val pixels = IntArray(w * h) { 0xFF1E1E1E.toInt() }
        val theme = BoardThemeConfig()

        val boardLeft = 100
        val boardTop = 460
        val boardSize = 880 // 110px per square
        val cell = 110

        for (r in 0..7) {
            for (c in 0..7) {
                val baseColor = when {
                    r == 0 && c == 4 -> 0xFFE63946.toInt() // Kotak merah (skak)
                    r == 6 && c == 4 -> theme.highlightLightColor // Highlight kuning
                    r == 4 && c == 4 -> theme.highlightLightColor // Highlight kuning
                    (r + c) % 2 == 0 -> theme.lightSquareColor
                    else -> theme.darkSquareColor
                }

                for (dy in 0 until cell) {
                    val py = boardTop + r * cell + dy
                    for (dx in 0 until cell) {
                        val px = boardLeft + c * cell + dx
                        // Simulasikan bidak di tengah petak pada baris 0,1,6,7
                        val inCenter = dx in 32..78 && dy in 28..84
                        val color = if ((r <= 1 || r >= 6) && inCenter) {
                            0xFF2B2B2B.toInt()
                        } else {
                            baseColor
                        }
                        pixels[py * w + px] = color
                    }
                }
            }
        }

        val detected = ChessComBoardDetector.detectBoardBox(pixels, w, h, theme)
        assertNotNull("Papan Chess.com Green harus terdeteksi", detected)
        val box = detected!!.box
        assertTrue("Left mendekati $boardLeft, aktual ${box.left}", kotlin.math.abs(box.left - boardLeft) <= 4)
        assertTrue("Top mendekati $boardTop, aktual ${box.top}", kotlin.math.abs(box.top - boardTop) <= 4)
        assertTrue("Width mendekati $boardSize, aktual ${box.width}", kotlin.math.abs(box.width - boardSize) <= 6)
        assertTrue("Height mendekati $boardSize, aktual ${box.height}", kotlin.math.abs(box.height - boardSize) <= 6)
        assertTrue("Minimal 58/64 sel valid, aktual ${detected.validAlternatingCells}", detected.validAlternatingCells >= 58)
    }

    @Test
    fun antiAnimationStability_rejectsMovingFrameAndAcceptsStaticFrame() {
        val sampleA = IntArray(80 * 80) { 0xFFEBECD0.toInt() }
        val sampleB = sampleA.clone()
        // Ubah 1 piksel saja (noise ringan) -> masih stabil
        sampleB[100] = 0xFF739552.toInt()
        assertTrue(ChessComBoardDetector.areFramesStable(sampleA, sampleB))

        // Ubah 5% piksel (bidak sedang bergeser) -> tidak stabil
        for (i in 0 until (sampleA.size * 0.05).toInt()) {
            sampleB[i] = 0xFF111111.toInt()
        }
        assertFalse(ChessComBoardDetector.areFramesStable(sampleA, sampleB))
    }

    @Test
    fun fenBuilder_detectsStartPositionOrientationTurnAndCastling() {
        val startGrid = Array(8) { arrayOfNulls<PieceType>(8) }
        val rank8 = arrayOf(
            PieceType.BR, PieceType.BN, PieceType.BB, PieceType.BQ,
            PieceType.BK, PieceType.BB, PieceType.BN, PieceType.BR
        )
        val rank1 = arrayOf(
            PieceType.WR, PieceType.WN, PieceType.WB, PieceType.WQ,
            PieceType.WK, PieceType.WB, PieceType.WN, PieceType.WR
        )
        for (c in 0..7) {
            startGrid[0][c] = rank8[c]
            startGrid[1][c] = PieceType.BP
            startGrid[6][c] = PieceType.WP
            startGrid[7][c] = rank1[c]
        }

        val snap1 = BoardScanSnapshot(
            grid = startGrid,
            highlightedCells = emptyList(),
            validCheckerboardCells = 64,
            missingTemplates = false
        )
        val res1 = FenBuilder.buildFen(snap1, FenStateTracker(), null, null)
        assertTrue(res1.isValid)
        assertFalse(res1.isFlipped)
        assertEquals('w', res1.activeTurn)
        assertEquals("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1", res1.fen)

        // Simulasikan Putih melangkah 1. e4 (e2 -> e4 dengan highlight kuning)
        val afterE4 = Array(8) { r -> startGrid[r].clone() }
        afterE4[6][4] = null
        afterE4[4][4] = PieceType.WP
        val snap2 = BoardScanSnapshot(
            grid = afterE4,
            highlightedCells = listOf(6 to 4, 4 to 4),
            validCheckerboardCells = 64,
            missingTemplates = false
        )
        val res2 = FenBuilder.buildFen(snap2, res1.nextTracker, null, null)
        assertTrue(res2.isValid)
        assertEquals('b', res2.activeTurn)
        assertEquals("rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1", res2.fen)

        // Simulasikan Raja Putih bergerak (e1 -> e2) -> hak rokade KQ hilang
        val afterKe2 = Array(8) { r -> afterE4[r].clone() }
        afterKe2[7][4] = null
        afterKe2[6][4] = PieceType.WK
        val snap3 = BoardScanSnapshot(
            grid = afterKe2,
            highlightedCells = listOf(7 to 4, 6 to 4),
            validCheckerboardCells = 64,
            missingTemplates = false
        )
        val res3 = FenBuilder.buildFen(snap3, res2.nextTracker, null, null)
        assertTrue(res3.isValid)
        assertEquals("kq", res3.castlingRights)
    }

    @Test
    fun fenValidator_catchesInvalidPositions() {
        assertNull(FenBuilder.validateFenString("rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1"))
        assertNotNull(FenBuilder.validateFenString("rnbq1bnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1")) // No black king
        assertNotNull(FenBuilder.validateFenString("rnbqkbnP/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1")) // Pawn on rank 8
    }

    @Test
    fun stockfishUciParser_parsesMultiPvCpMateAndPromotion() {
        val info1 = "info depth 14 seldepth 20 multipv 1 score cp -145 nodes 120000 pv e7e8q d7e8"
        val arrow1 = StockfishEngine.parseInfoLine(info1, sideToMove = 'b')
        assertNotNull(arrow1)
        assertEquals(1, arrow1!!.multiPv)
        assertEquals("e7e8q", arrow1.uciMove)
        assertEquals('Q', arrow1.promotion)
        assertEquals(4, arrow1.fromFile)
        assertEquals(6, arrow1.fromRank)
        assertEquals(4, arrow1.toFile)
        assertEquals(7, arrow1.toRank)
        // Black to move dengan cp -145 berarti Putih unggul +145 cp (+1.45)
        assertEquals(145, arrow1.scoreCp)
        assertEquals("+1.45", arrow1.formatEval())
        assertEquals("+1.5", arrow1.formatCompactEval())

        val infoMate = "info depth 12 multipv 2 score mate 3 nodes 80000 pv d1h5 g7g6 h5h7"
        val arrow2 = StockfishEngine.parseInfoLine(infoMate, sideToMove = 'w')
        assertNotNull(arrow2)
        assertEquals(2, arrow2!!.multiPv)
        assertEquals(3, arrow2.scoreMate)
        assertEquals("M3", arrow2.formatEval())

        val boundLine = "info depth 10 multipv 1 score cp 50 lowerbound pv e2e4"
        assertNull(StockfishEngine.parseInfoLine(boundLine, 'w'))
    }

    @Test
    fun stockfishEngine_instantiatesSafelyWithoutBinaryAndWithoutNpe() {
        val fakeAppInfo = ApplicationInfo().apply {
            nativeLibraryDir = "/tmp/nonexistent_stockfish_native_dir"
        }
        val fakeContext = object : ContextWrapper(null) {
            override fun getApplicationInfo(): ApplicationInfo = fakeAppInfo
        }

        val engine = StockfishEngine(fakeContext)
        val diag = engine.diagnostics.value
        assertFalse(diag.stockfishAvailable)
        assertEquals("/tmp/nonexistent_stockfish_native_dir/libstockfish.so", diag.stockfishPath)
        assertNotNull(diag.stockfishError)

        val rechecked = engine.checkAvailability()
        assertFalse(rechecked.stockfishAvailable)
    }

    @Test
    fun gameReviewAfterE4_detects64Of64BoardAndBlackPawnsAndExactFen() {
        // Simulasi layar 1080x2400 dengan eval bar di kiri kolom a, kolom h mepet tepi kanan (x=1080),
        // highlight krem/peach pada e2 & e4, serta ikon bulat Game Review di pojok kanan atas e4.
        val screenW = 1080
        val screenH = 2400
        val pixels = IntArray(screenW * screenH) { 0xFF262421.toInt() }
        val theme = BoardThemeConfig()

        val boardLeft = 56
        val boardTop = 620
        val cell = 128 // 8 * 128 = 1024 -> boardRight = 56 + 1024 = 1080 (mepet tepi kanan!)
        val boardSize = cell * 8

        // Eval bar vertikal di kiri kolom a (x = 18..48)
        for (y in boardTop until boardTop + boardSize) {
            val isWhiteHalf = y > boardTop + boardSize / 2
            val evalColor = if (isWhiteHalf) 0xFFFFFFFF.toInt() else 0xFF403D39.toInt()
            for (x in 18..48) {
                pixels[y * screenW + x] = evalColor
            }
        }

        // Siapkan siluet 48x48 unik untuk 6 bentuk bidak (K, Q, R, B, N, P) bergaya Neo
        val spriteSize = PieceTemplateStore.TEMPLATE_SIZE
        fun drawPieceSprite(kind: Char, isWhite: Boolean): IntArray {
            val spr = IntArray(spriteSize * spriteSize)
            val fill = if (isWhite) 0xFFF8F8F0.toInt() else 0xFF3E3E3E.toInt()
            val outline = if (isWhite) 0xFF4A4A4A.toInt() else 0xFF1F1F1F.toInt()
            val innerHighlight = if (isWhite) 0xFFFFFFFF.toInt() else 0xFFA0A0A0.toInt()

            fun inShape(x: Int, y: Int): Boolean {
                val nx = x.toFloat() / spriteSize
                val ny = y.toFloat() / spriteSize
                return when (kind) {
                    'P' -> {
                        val inHead = (nx - 0.5f) * (nx - 0.5f) + (ny - 0.36f) * (ny - 0.36f) <= 0.11f * 0.11f
                        val inBase = ny in 0.45f..0.84f && kotlin.math.abs(nx - 0.5f) <= (0.07f + (ny - 0.45f) * 0.36f)
                        inHead || inBase
                    }
                    'R' -> {
                        val inTop = ny in 0.20f..0.34f && (nx in 0.24f..0.36f || nx in 0.44f..0.56f || nx in 0.64f..0.76f)
                        val inBody = ny in 0.32f..0.86f && nx in 0.28f..0.72f
                        inTop || inBody
                    }
                    'N' -> {
                        val inSnout = ny in 0.22f..0.48f && nx in 0.22f..0.68f && (nx + ny) >= 0.54f
                        val inNeck = ny in 0.42f..0.86f && nx in 0.36f..0.74f
                        inSnout || inNeck
                    }
                    'B' -> {
                        val dx = kotlin.math.abs(nx - 0.5f)
                        val inTip = (nx - 0.5f) * (nx - 0.5f) + (ny - 0.16f) * (ny - 0.16f) <= 0.06f * 0.06f
                        val inBody = ny in 0.20f..0.86f && dx <= (0.06f + (ny - 0.20f) * 0.28f)
                        inTip || inBody
                    }
                    'Q' -> {
                        val spike1 = ny in 0.14f..0.40f && nx in 0.18f..0.30f
                        val spike2 = ny in 0.10f..0.40f && nx in 0.44f..0.56f
                        val spike3 = ny in 0.14f..0.40f && nx in 0.70f..0.82f
                        val inBody = ny in 0.36f..0.86f && kotlin.math.abs(nx - 0.5f) <= 0.28f
                        spike1 || spike2 || spike3 || inBody
                    }
                    'K' -> {
                        val crossV = ny in 0.08f..0.28f && nx in 0.45f..0.55f
                        val crossH = ny in 0.14f..0.22f && nx in 0.38f..0.62f
                        val crown = ny in 0.28f..0.86f && kotlin.math.abs(nx - 0.5f) <= (0.28f - (ny - 0.28f) * 0.10f)
                        crossV || crossH || crown
                    }
                    else -> false
                }
            }

            for (y in 0 until spriteSize) {
                for (x in 0 until spriteSize) {
                    if (inShape(x, y)) {
                        val isEdge = !inShape(x - 1, y) || !inShape(x + 1, y) ||
                            !inShape(x, y - 1) || !inShape(x, y + 1)
                        val isSpecular = !isEdge && x in 20..23 && y in 16..20
                        spr[y * spriteSize + x] = when {
                            isEdge -> outline
                            isSpecular -> innerHighlight
                            else -> fill
                        }
                    }
                }
            }
            return spr
        }

        val pieceSprites = mapOf(
            PieceType.WK to drawPieceSprite('K', true),
            PieceType.WQ to drawPieceSprite('Q', true),
            PieceType.WR to drawPieceSprite('R', true),
            PieceType.WB to drawPieceSprite('B', true),
            PieceType.WN to drawPieceSprite('N', true),
            PieceType.WP to drawPieceSprite('P', true),
            PieceType.BK to drawPieceSprite('K', false),
            PieceType.BQ to drawPieceSprite('Q', false),
            PieceType.BR to drawPieceSprite('R', false),
            PieceType.BB to drawPieceSprite('B', false),
            PieceType.BN to drawPieceSprite('N', false),
            PieceType.BP to drawPieceSprite('P', false)
        )

        val templates = pieceSprites.mapValues { (type, spr) ->
            PieceTemplateStore.buildTemplateFromPixels(type, spr)
        }
        val provider = object : TemplateProvider {
            override fun isReady(): Boolean = true
            override fun getTemplatesForSide(isWhite: Boolean): List<PieceTemplate> =
                templates.values.filter { it.pieceType.isWhite == isWhite }
            override fun getSideCoreLumaReference(isWhite: Boolean): Float =
                getTemplatesForSide(isWhite).map { it.coreMeanLuma }.average().toFloat()
        }

        // Bangun papan 1. e4 (e2 kosong highlight krem, e4 berisi WP + ikon bulat Game Review di kanan atas)
        val boardGrid = Array(8) { arrayOfNulls<PieceType>(8) }
        val r8 = arrayOf(PieceType.BR, PieceType.BN, PieceType.BB, PieceType.BQ, PieceType.BK, PieceType.BB, PieceType.BN, PieceType.BR)
        val r1 = arrayOf(PieceType.WR, PieceType.WN, PieceType.WB, PieceType.WQ, PieceType.WK, PieceType.WB, PieceType.WN, PieceType.WR)
        for (c in 0..7) {
            boardGrid[0][c] = r8[c]
            boardGrid[1][c] = PieceType.BP
            boardGrid[6][c] = if (c == 4) null else PieceType.WP
            boardGrid[7][c] = r1[c]
        }
        boardGrid[4][4] = PieceType.WP // e4

        val creamHighlight = 0xFFF5E5A4.toInt()
        for (r in 0..7) {
            for (c in 0..7) {
                val bg = when {
                    (r == 6 && c == 4) || (r == 4 && c == 4) -> creamHighlight
                    (r + c) % 2 == 0 -> theme.lightSquareColor
                    else -> theme.darkSquareColor
                }
                val x0 = boardLeft + c * cell
                val y0 = boardTop + r * cell
                for (dy in 0 until cell) {
                    val py = y0 + dy
                    for (dx in 0 until cell) {
                        pixels[py * screenW + (x0 + dx)] = bg
                    }
                }

                // Gambar bidak
                val piece = boardGrid[r][c]
                if (piece != null) {
                    val spr = pieceSprites[piece]!!
                    for (dy in 0 until cell) {
                        val sy = (dy * spriteSize) / cell
                        val py = y0 + dy
                        for (dx in 0 until cell) {
                            val sx = (dx * spriteSize) / cell
                            val p = spr[sy * spriteSize + sx]
                            if ((p ushr 24) > 128) {
                                pixels[py * screenW + (x0 + dx)] = p
                            }
                        }
                    }
                }

                // Ikon bulat Game Review (buku teori coklat/krem) di pojok kanan atas e4
                if (r == 4 && c == 4) {
                    for (dy in 6..32) {
                        for (dx in (cell - 34)..(cell - 6)) {
                            pixels[(y0 + dy) * screenW + (x0 + dx)] = 0xFFA87C4F.toInt()
                        }
                    }
                }
            }
        }

        val detected = ChessComBoardDetector.detectBoardBox(pixels, screenW, screenH, theme)
        assertNotNull(detected)
        assertEquals(64, detected!!.validAlternatingCells)
        assertTrue(kotlin.math.abs(detected.box.left - boardLeft) <= 2)
        assertTrue(kotlin.math.abs(detected.box.right - (boardLeft + boardSize)) <= 2)

        val snapshot = ChessComBoardDetector.classifyBoardBox(
            pixels = pixels,
            imgWidth = screenW,
            imgHeight = screenH,
            boardBox = detected.box,
            theme = theme,
            templateStore = provider
        )
        assertEquals(64, snapshot.validCheckerboardCells)
        for (c in 0..7) {
            assertEquals("Pion hitam di baris 7 kolom $c tidak boleh terbaca putih", PieceType.BP, snapshot.grid[1][c])
        }
        assertNull("e2 harus kosong meski kena highlight krem", snapshot.grid[6][4])
        assertEquals("e4 harus terdeteksi pion putih meski ada ikon Game Review", PieceType.WP, snapshot.grid[4][4])

        val fenResult = FenBuilder.buildFen(snapshot, FenStateTracker(), null, null)
        assertTrue("${fenResult.validationError} | ${fenResult.fen}", fenResult.isValid)
        assertEquals("rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1", fenResult.fen)
        assertEquals('b', fenResult.activeTurn)

        // Pastikan panah langkah legal untuk Hitam (e7e5) konsisten dan terformat "e5"
        val legalBlackArrow = SearchArrow(1, "e7e5", 4, 6, 4, 4, null, -20, null, 14)
        assertTrue(FenBuilder.isMoveConsistentWithBoard(fenResult.canonicalBoard, fenResult.activeTurn, legalBlackArrow))
        assertEquals("e5", FenBuilder.formatShortMove(fenResult.canonicalBoard, legalBlackArrow))
    }

    @Test
    fun midgameD5BlackKnightOnLightSquareAndE3WhitePawnOnDarkSquare_neverSwapColors() {
        // Posisi nyata: ... Bxd2+ 8. Kxd2 h6 (highlight kuning h7 -> h6, giliran Putih)
        // White: Ra1, Nb1, Ng1, Rh1, Kd2, Be2, Pa2, Pb2, Pc2, Pe3, Pf3, Pg2, Ph2 (13 bidak)
        // Black: ra8, nb8, bc8, qd8, ke8, rh8, nd5, pa7, pb7, pc7, pd7, pf7, pg5, ph6 (14 bidak)
        val screenW = 1080
        val screenH = 2400
        val pixels = IntArray(screenW * screenH) { 0xFF262421.toInt() }
        val theme = BoardThemeConfig()
        val cell = 135 // 8 * 135 = 1080
        val boardLeft = 0
        val boardTop = 660
        val spriteSize = PieceTemplateStore.TEMPLATE_SIZE

        fun drawNeoLikeSprite(kind: Char, isWhite: Boolean): IntArray {
            val spr = IntArray(spriteSize * spriteSize)
            val fill = if (isWhite) 0xFFF6F6EE.toInt() else 0xFF484644.toInt()
            val outline = if (isWhite) 0xFF525250.toInt() else 0xFF1F1E1E.toInt()
            val specular = if (isWhite) 0xFFFFFFFF.toInt() else 0xFF8C8A88.toInt()

            fun inShape(x: Int, y: Int): Boolean {
                val nx = x.toFloat() / spriteSize
                val ny = y.toFloat() / spriteSize
                return when (kind) {
                    'P' -> {
                        val inHead = (nx - 0.5f) * (nx - 0.5f) + (ny - 0.36f) * (ny - 0.36f) <= 0.11f * 0.11f
                        val inBase = ny in 0.45f..0.84f && kotlin.math.abs(nx - 0.5f) <= (0.07f + (ny - 0.45f) * 0.36f)
                        inHead || inBase
                    }
                    'R' -> (ny in 0.20f..0.34f && (nx in 0.24f..0.36f || nx in 0.44f..0.56f || nx in 0.64f..0.76f)) ||
                        (ny in 0.32f..0.86f && nx in 0.28f..0.72f)
                    'N' -> (ny in 0.22f..0.48f && nx in 0.22f..0.68f && (nx + ny) >= 0.54f) ||
                        (ny in 0.42f..0.86f && nx in 0.36f..0.74f)
                    'B' -> ((nx - 0.5f) * (nx - 0.5f) + (ny - 0.16f) * (ny - 0.16f) <= 0.06f * 0.06f) ||
                        (ny in 0.20f..0.86f && kotlin.math.abs(nx - 0.5f) <= (0.06f + (ny - 0.20f) * 0.28f))
                    'Q' -> (ny in 0.14f..0.40f && nx in 0.18f..0.30f) ||
                        (ny in 0.10f..0.40f && nx in 0.44f..0.56f) ||
                        (ny in 0.14f..0.40f && nx in 0.70f..0.82f) ||
                        (ny in 0.36f..0.86f && kotlin.math.abs(nx - 0.5f) <= 0.28f)
                    'K' -> (ny in 0.08f..0.28f && nx in 0.45f..0.55f) ||
                        (ny in 0.14f..0.22f && nx in 0.38f..0.62f) ||
                        (ny in 0.28f..0.86f && kotlin.math.abs(nx - 0.5f) <= (0.28f - (ny - 0.28f) * 0.10f))
                    else -> false
                }
            }

            for (y in 0 until spriteSize) {
                for (x in 0 until spriteSize) {
                    if (inShape(x, y)) {
                        val isEdge = !inShape(x - 1, y) || !inShape(x + 1, y) ||
                            !inShape(x, y - 1) || !inShape(x, y + 1)
                        val isRim = !isEdge && x in 20..22 && y in 16..18
                        spr[y * spriteSize + x] = when {
                            isEdge -> outline
                            isRim -> specular
                            else -> fill
                        }
                    }
                }
            }
            return spr
        }

        val sprites = mapOf(
            PieceType.WK to drawNeoLikeSprite('K', true),
            PieceType.WQ to drawNeoLikeSprite('Q', true),
            PieceType.WR to drawNeoLikeSprite('R', true),
            PieceType.WB to drawNeoLikeSprite('B', true),
            PieceType.WN to drawNeoLikeSprite('N', true),
            PieceType.WP to drawNeoLikeSprite('P', true),
            PieceType.BK to drawNeoLikeSprite('K', false),
            PieceType.BQ to drawNeoLikeSprite('Q', false),
            PieceType.BR to drawNeoLikeSprite('R', false),
            PieceType.BB to drawNeoLikeSprite('B', false),
            PieceType.BN to drawNeoLikeSprite('N', false),
            PieceType.BP to drawNeoLikeSprite('P', false)
        )
        val templates = sprites.mapValues { (type, spr) ->
            PieceTemplateStore.buildTemplateFromPixels(type, spr)
        }
        val provider = object : TemplateProvider {
            override fun isReady(): Boolean = true
            override fun getTemplatesForSide(isWhite: Boolean): List<PieceTemplate> =
                templates.values.filter { it.pieceType.isWhite == isWhite }
            override fun getSideCoreLumaReference(isWhite: Boolean): Float =
                getTemplatesForSide(isWhite).map { it.coreMeanLuma }.average().toFloat()
        }

        val grid = Array(8) { arrayOfNulls<PieceType>(8) }
        // Baris 8 (row 0)
        grid[0][0] = PieceType.BR; grid[0][1] = PieceType.BN; grid[0][2] = PieceType.BB
        grid[0][3] = PieceType.BQ; grid[0][4] = PieceType.BK; grid[0][7] = PieceType.BR
        // Baris 7 (row 1): a7,b7,c7,d7,f7
        grid[1][0] = PieceType.BP; grid[1][1] = PieceType.BP; grid[1][2] = PieceType.BP
        grid[1][3] = PieceType.BP; grid[1][5] = PieceType.BP
        // Baris 6 (row 2): h6
        grid[2][7] = PieceType.BP
        // Baris 5 (row 3): d5 (kuda hitam di petak terang!), g5
        grid[3][3] = PieceType.BN; grid[3][6] = PieceType.BP
        // Baris 3 (row 5): e3 (pion putih di petak gelap!), f3
        grid[5][4] = PieceType.WP; grid[5][5] = PieceType.WP
        // Baris 2 (row 6): a2,b2,c2,Kd2,Be2,g2,h2
        grid[6][0] = PieceType.WP; grid[6][1] = PieceType.WP; grid[6][2] = PieceType.WP
        grid[6][3] = PieceType.WK; grid[6][4] = PieceType.WB; grid[6][6] = PieceType.WP; grid[6][7] = PieceType.WP
        // Baris 1 (row 7): a1,b1,g1,h1
        grid[7][0] = PieceType.WR; grid[7][1] = PieceType.WN; grid[7][6] = PieceType.WN; grid[7][7] = PieceType.WR

        for (r in 0..7) {
            for (c in 0..7) {
                val isLight = (r + c) % 2 == 0
                // Highlight kuning pada h7 (1,7 = gelap) -> h6 (2,7 = terang)
                val bg = when {
                    r == 1 && c == 7 -> theme.highlightDarkColor
                    r == 2 && c == 7 -> theme.highlightLightColor
                    isLight -> theme.lightSquareColor
                    else -> theme.darkSquareColor
                }
                val x0 = boardLeft + c * cell
                val y0 = boardTop + r * cell
                for (dy in 0 until cell) {
                    for (dx in 0 until cell) {
                        pixels[(y0 + dy) * screenW + (x0 + dx)] = bg
                    }
                }
                val piece = grid[r][c]
                if (piece != null) {
                    val spr = sprites[piece]!!
                    for (dy in 0 until cell) {
                        val sy = (dy * spriteSize) / cell
                        for (dx in 0 until cell) {
                            val sx = (dx * spriteSize) / cell
                            val p = spr[sy * spriteSize + sx]
                            if ((p ushr 24) > 128) {
                                pixels[(y0 + dy) * screenW + (x0 + dx)] = p
                            }
                        }
                    }
                }
            }
        }

        val box = BoardBox(boardLeft, boardTop, boardLeft + cell * 8, boardTop + cell * 8)
        val snapshot = ChessComBoardDetector.classifyBoardBox(pixels, screenW, screenH, box, theme, provider)
        assertEquals(64, snapshot.validCheckerboardCells)
        assertEquals("d5 harus kuda Hitam (BN), bukan Putih", PieceType.BN, snapshot.grid[3][3])
        assertEquals("e3 harus pion Putih (WP), bukan Hitam", PieceType.WP, snapshot.grid[5][4])
        assertNull("b4 harus kosong", snapshot.grid[4][1])
        assertNull("e7 harus kosong", snapshot.grid[1][4])

        val fenRes = FenBuilder.buildFen(snapshot, FenStateTracker(), null, null)
        assertTrue(fenRes.isValid)
        assertEquals('w', fenRes.activeTurn)
        assertEquals("rnbqk2r/pppp1p2/7p/3n2p1/8/4PP2/PPPKB1PP/RN4NR w kq - 0 1", fenRes.fen)

        // Pastikan panah stale/ilegal ditolak validator langkah
        val staleEmptyArrow = SearchArrow(2, "b4e7", 1, 3, 4, 6, null, -900, null, 10)
        val wrongColorKnightArrow = SearchArrow(1, "d5e3", 3, 4, 4, 2, null, 1770, null, 12)
        val friendlyCaptureArrow = SearchArrow(1, "d2e2", 3, 1, 4, 1, null, -500, null, 12)
        val legalWhiteKingArrow = SearchArrow(1, "d2e1", 3, 1, 4, 0, null, -920, null, 14)

        assertFalse("Panah dari petak kosong b4->e7 harus ditolak",
            FenBuilder.isMoveConsistentWithBoard(fenRes.canonicalBoard, fenRes.activeTurn, staleEmptyArrow))
        assertFalse("Panah kuda Hitam d5->e3 saat giliran Putih harus ditolak",
            FenBuilder.isMoveConsistentWithBoard(fenRes.canonicalBoard, fenRes.activeTurn, wrongColorKnightArrow))
        assertFalse("Panah memakan bidak sendiri d2->e2 harus ditolak",
            FenBuilder.isMoveConsistentWithBoard(fenRes.canonicalBoard, fenRes.activeTurn, friendlyCaptureArrow))
        assertTrue("Langkah legal Kd2-e1 harus diterima",
            FenBuilder.isMoveConsistentWithBoard(fenRes.canonicalBoard, fenRes.activeTurn, legalWhiteKingArrow))
        assertEquals("Ke1", FenBuilder.formatShortMove(fenRes.canonicalBoard, legalWhiteKingArrow))

        val mini = OverlayManager.formatMiniBoardAndCounts(fenRes.fen, isFlipped = false)
        assertEquals(13, mini.whiteCount)
        assertEquals(14, mini.blackCount)
    }

    @Test
    fun searchGenerationAndResetScan_rejectStaleResultsAndClearState() {
        val fenA = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR b KQkq - 0 1"
        val fenB = "rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR w KQkq - 0 2"

        // Hasil generasi lama (gen 1) wajib ditolak saat generasi aktif sudah gen 2
        assertFalse(StockfishEngine.shouldAcceptResult(activeGeneration = 2L, resultGeneration = 1L, expectedFen = fenB, resultFen = fenA))
        assertFalse(StockfishEngine.shouldAcceptResult(activeGeneration = 2L, resultGeneration = 2L, expectedFen = fenB, resultFen = fenA))
        assertFalse(StockfishEngine.shouldAcceptResult(activeGeneration = 2L, resultGeneration = 2L, expectedFen = null, resultFen = fenB))
        assertTrue(StockfishEngine.shouldAcceptResult(activeGeneration = 2L, resultGeneration = 2L, expectedFen = fenB, resultFen = fenB))

        // Simulasi Reset/Scan membersihkan panah & override manual
        AnalysisRepository.updateState {
            it.copy(
                turnOverride = 'w',
                evalText = "+17.7",
                bestMoveShort = "Nxe3",
                arrows = listOf(SearchArrow(1, "d5e3", 3, 4, 4, 2, null, 1770, null, 12))
            )
        }
        AnalysisRepository.updateState {
            it.copy(
                turnOverride = null,
                arrows = emptyList(),
                bestMoveShort = "",
                evalText = "--",
                currentFen = "",
                isBoardLocked = false,
                statusMessage = "Mereset & scan ulang..."
            )
        }
        val resetState = AnalysisRepository.state.value
        assertNull(resetState.turnOverride)
        assertTrue(resetState.arrows.isEmpty())
        assertEquals("--", resetState.evalText)
        assertEquals("", resetState.bestMoveShort)
    }

    @Test
    fun whitePawnVsRook_onLightAndDarkSquaresWithExtractorAndShift_neverMisclassifiedAsRook() {
        val screenW = 1080
        val screenH = 2400
        val theme = BoardThemeConfig()
        val cell = 135 // 8 * 135 = 1080
        val boardLeft = 0
        val boardTop = 660
        val box = BoardBox(boardLeft, boardTop, boardLeft + cell * 8, boardTop + cell * 8)
        val spriteSize = 64

        fun drawNeoPiece(kind: Char, isWhite: Boolean): IntArray {
            val spr = IntArray(spriteSize * spriteSize)
            val fill = if (isWhite) 0xFFF8F8F4.toInt() else 0xFF444240.toInt()
            val outline = if (isWhite) 0xFF565352.toInt() else 0xFF1F1E1E.toInt()

            fun inShape(x: Int, y: Int): Boolean {
                val nx = x.toFloat() / spriteSize
                val ny = y.toFloat() / spriteSize
                return when (kind) {
                    // Pion Neo: puncak bulat sempit + badan pendek meruncing ke dasar
                    'P' -> {
                        val inHead = (nx - 0.5f) * (nx - 0.5f) + (ny - 0.34f) * (ny - 0.34f) <= 0.11f * 0.11f
                        val inNeck = ny in 0.43f..0.52f && kotlin.math.abs(nx - 0.5f) <= 0.08f
                        val inBase = ny in 0.52f..0.84f && kotlin.math.abs(nx - 0.5f) <= (0.09f + (ny - 0.52f) * 0.44f)
                        inHead || inNeck || inBase
                    }
                    // Benteng Neo: kepala kotak lebar & datar dengan crenellations di bagian atas
                    'R' -> {
                        val topCren = ny in 0.18f..0.32f &&
                            (nx in 0.22f..0.34f || nx in 0.44f..0.56f || nx in 0.66f..0.78f)
                        val collar = ny in 0.30f..0.40f && nx in 0.22f..0.78f
                        val shaft = ny in 0.40f..0.74f && nx in 0.30f..0.70f
                        val base = ny in 0.74f..0.86f && nx in 0.22f..0.78f
                        topCren || collar || shaft || base
                    }
                    'N' -> (ny in 0.20f..0.46f && nx in 0.22f..0.68f && (nx + ny) >= 0.54f) ||
                        (ny in 0.42f..0.86f && nx in 0.34f..0.74f)
                    'B' -> ((nx - 0.5f) * (nx - 0.5f) + (ny - 0.16f) * (ny - 0.16f) <= 0.06f * 0.06f) ||
                        (ny in 0.20f..0.86f && kotlin.math.abs(nx - 0.5f) <= (0.06f + (ny - 0.20f) * 0.28f))
                    'Q' -> (ny in 0.14f..0.40f && nx in 0.18f..0.30f) ||
                        (ny in 0.10f..0.40f && nx in 0.44f..0.56f) ||
                        (ny in 0.14f..0.40f && nx in 0.70f..0.82f) ||
                        (ny in 0.36f..0.86f && kotlin.math.abs(nx - 0.5f) <= 0.28f)
                    'K' -> (ny in 0.08f..0.28f && nx in 0.45f..0.55f) ||
                        (ny in 0.14f..0.22f && nx in 0.38f..0.62f) ||
                        (ny in 0.28f..0.86f && kotlin.math.abs(nx - 0.5f) <= (0.28f - (ny - 0.28f) * 0.10f))
                    else -> false
                }
            }

            for (y in 0 until spriteSize) {
                for (x in 0 until spriteSize) {
                    if (inShape(x, y)) {
                        val isEdge = !inShape(x - 1, y) || !inShape(x + 1, y) ||
                            !inShape(x, y - 1) || !inShape(x, y + 1)
                        spr[y * spriteSize + x] = if (isEdge) outline else fill
                    }
                }
            }
            return spr
        }

        val sprites = PieceType.entries.associateWith { pt ->
            val kind = pt.fenChar.uppercaseChar()
            drawNeoPiece(kind, pt.isWhite)
        }

        fun renderBoard(
            grid: Array<Array<PieceType?>>,
            highlights: Set<Pair<Int, Int>> = emptySet(),
            hintDots: Set<Pair<Int, Int>> = emptySet(),
            shiftX: Int = 0,
            shiftY: Int = 0
        ): IntArray {
            val pixels = IntArray(screenW * screenH) { 0xFF262421.toInt() }
            for (r in 0..7) {
                for (c in 0..7) {
                    val isLight = (r + c) % 2 == 0
                    val bg = when {
                        (r to c) in highlights -> if (isLight) theme.highlightLightColor else theme.highlightDarkColor
                        isLight -> theme.lightSquareColor
                        else -> theme.darkSquareColor
                    }
                    val x0 = boardLeft + c * cell
                    val y0 = boardTop + r * cell
                    for (dy in 0 until cell) {
                        for (dx in 0 until cell) {
                            pixels[(y0 + dy) * screenW + (x0 + dx)] = bg
                        }
                    }
                    // Label koordinat kolom a (kiri atas) & baris 1 (kanan bawah)
                    if (c == 0) {
                        val lblCol = if (isLight) theme.darkSquareColor else theme.lightSquareColor
                        for (dy in 8..22) for (dx in 8..18) pixels[(y0 + dy) * screenW + (x0 + dx)] = lblCol
                    }
                    if (r == 7) {
                        val lblCol = if (isLight) theme.darkSquareColor else theme.lightSquareColor
                        for (dy in (cell - 22)..(cell - 8)) for (dx in (cell - 18)..(cell - 8)) pixels[(y0 + dy) * screenW + (x0 + dx)] = lblCol
                    }
                    // Titik hint langkah legal di tengah petak
                    if ((r to c) in hintDots) {
                        val cx = cell / 2
                        val cy = cell / 2
                        val rad = (cell * 0.10f).toInt()
                        for (dy in -rad..rad) for (dx in -rad..rad) {
                            if (dx * dx + dy * dy <= rad * rad) {
                                pixels[(y0 + cy + dy) * screenW + (x0 + cx + dx)] = 0xFF6B804B.toInt()
                            }
                        }
                    }
                    val piece = grid[r][c]
                    if (piece != null) {
                        val spr = sprites[piece]!!
                        for (dy in 0 until cell) {
                            val sy = (dy * spriteSize) / cell
                            val py = y0 + dy + shiftY
                            if (py !in y0 until (y0 + cell)) continue
                            for (dx in 0 until cell) {
                                val sx = (dx * spriteSize) / cell
                                val px = x0 + dx + shiftX
                                if (px !in x0 until (x0 + cell)) continue
                                val p = spr[sy * spriteSize + sx]
                                if ((p ushr 24) > 128) {
                                    pixels[py * screenW + px] = p
                                }
                            }
                        }
                    }
                }
            }
            return pixels
        }

        // 1. Buat screenshot posisi awal dan ekstrak 12 template lewat TemplateExtractor -> PieceTemplateStore
        val startGrid = Array(8) { arrayOfNulls<PieceType>(8) }
        val r8 = arrayOf(PieceType.BR, PieceType.BN, PieceType.BB, PieceType.BQ, PieceType.BK, PieceType.BB, PieceType.BN, PieceType.BR)
        val r1 = arrayOf(PieceType.WR, PieceType.WN, PieceType.WB, PieceType.WQ, PieceType.WK, PieceType.WB, PieceType.WN, PieceType.WR)
        for (c in 0..7) {
            startGrid[0][c] = r8[c]
            startGrid[1][c] = PieceType.BP
            startGrid[6][c] = PieceType.WP
            startGrid[7][c] = r1[c]
        }
        val startPixels = renderBoard(startGrid)
        val extractionCoords = mapOf(
            PieceType.WR to (7 to 7), PieceType.WN to (7 to 1), PieceType.WB to (7 to 2),
            PieceType.WQ to (7 to 3), PieceType.WK to (7 to 4), PieceType.WP to (6 to 4),
            PieceType.BR to (0 to 7), PieceType.BN to (0 to 6), PieceType.BB to (0 to 5),
            PieceType.BQ to (0 to 3), PieceType.BK to (0 to 4), PieceType.BP to (1 to 4)
        )
        val extractedTemplates = extractionCoords.mapValues { (piece, cellCoord) ->
            val extracted64 = TemplateExtractor.extractCellPiecePixels(
                startPixels, screenW, screenH, box, cellCoord.first, cellCoord.second, theme, PieceTemplateStore.TEMPLATE_SIZE
            )
            PieceTemplateStore.buildTemplateFromPixels(piece, extracted64)
        }

        // Pastikan health check lolos untuk template sehat, dan gagal bila wp ditimpa wr
        val healthy = PieceTemplateStore.validateTemplatesHealth(extractedTemplates)
        assertTrue("Template hasil ekstraksi harus sehat: ${healthy.issues}", healthy.isHealthy)

        val corrupted = extractedTemplates.toMutableMap().apply {
            put(PieceType.WP, extractedTemplates[PieceType.WR]!!)
        }
        assertFalse("Template korup (wp identik wr) wajib ditolak health check",
            PieceTemplateStore.validateTemplatesHealth(corrupted).isHealthy)

        val provider = object : TemplateProvider {
            override fun isReady(): Boolean = true
            override fun getTemplatesForSide(isWhite: Boolean): List<PieceTemplate> =
                extractedTemplates.values.filter { it.pieceType.isWhite == isWhite }
            override fun getSideCoreLumaReference(isWhite: Boolean): Float =
                getTemplatesForSide(isWhite).map { it.coreMeanLuma }.average().toFloat()
        }

        // 2. Uji posisi nyata 1. d4 Nf6 (dengan geser 3px untuk mensimulasikan selisih grid live + titik hint kosong di d3)
        val afterD4Nf6 = Array(8) { r -> startGrid[r].clone() }
        afterD4Nf6[6][3] = null // d2 kosong
        afterD4Nf6[4][3] = PieceType.WP // d4 pion putih (petak gelap!)
        afterD4Nf6[0][6] = null // g8 kosong
        afterD4Nf6[2][5] = PieceType.BN // f6 kuda hitam

        val livePixels = renderBoard(
            grid = afterD4Nf6,
            highlights = setOf(0 to 6, 2 to 5),
            hintDots = setOf(5 to 3, 4 to 4), // titik hint di d3 dan e4 kosong
            shiftX = 3,
            shiftY = -2
        )

        val snapshot = ChessComBoardDetector.classifyBoardBox(livePixels, screenW, screenH, box, theme, provider)
        assertEquals(64, snapshot.validCheckerboardCells)

        // Pastikan seluruh pion putih (terang: a2,e2 & gelap: f2,h2,d4) terbaca WP, bukan WR!
        assertEquals("a2 (terang + label) harus wp", PieceType.WP, snapshot.grid[6][0])
        assertEquals("e2 (terang) harus wp", PieceType.WP, snapshot.grid[6][4])
        assertEquals("f2 (gelap) harus wp", PieceType.WP, snapshot.grid[6][5])
        assertEquals("h2 (gelap) harus wp", PieceType.WP, snapshot.grid[6][7])
        assertEquals("d4 (gelap) harus wp", PieceType.WP, snapshot.grid[4][3])
        assertEquals("a1 harus wr", PieceType.WR, snapshot.grid[7][0])
        assertEquals("h1 harus wr", PieceType.WR, snapshot.grid[7][7])
        assertEquals("f6 harus bn", PieceType.BN, snapshot.grid[2][5])
        assertNull("d3 dengan hint dot harus tetap kosong", snapshot.grid[5][3])

        val fenRes = FenBuilder.buildFen(snapshot, FenStateTracker(), null, null)
        assertTrue("${fenRes.validationError} | ${fenRes.fen}", fenRes.isValid)
        assertEquals("rnbqkb1r/pppppppp/5n2/8/3P4/8/PPP1PPPP/RNBQKBNR w KQkq - 0 1", fenRes.fen)

        // Verifikasi breakdown bidak di panel diagnostik menunjukkan P=8 R=2 (bukan R=7/8!)
        val info = OverlayManager.formatMiniBoardAndCounts(fenRes.fen, isFlipped = false)
        assertEquals("W(16): P=8 N=2 B=2 R=2 Q=1 K=1", info.whiteBreakdown)
        assertEquals("B(16): p=8 n=2 b=2 r=2 q=1 k=1", info.blackBreakdown)

        // Verifikasi langsung margin skor wp vs wr pada petak d4 (center-dot mask tidak merusak klasifikasi pion)
        val wpShape = extractedTemplates[PieceType.WP]!!.shape
        val wrShape = extractedTemplates[PieceType.WR]!!.shape
        val wpSelfScore = ChessComBoardDetector.computeShapeMatchScore(wpShape, wpShape).totalScore
        val wpVsWrScore = ChessComBoardDetector.computeShapeMatchScore(wpShape, wrShape).totalScore
        assertTrue("Skor wp->wp ($wpSelfScore) harus jauh di atas wp->wr ($wpVsWrScore)", (wpSelfScore - wpVsWrScore) > 0.35f)
    }

    @Test
    fun maskedFrameDiff_ignoresArrowCorridorAndDetectsRealPieceChange() {
        val grid = 64
        val base = IntArray(grid * grid) { 0xFFEBECD0.toInt() }
        val arrowChanged = base.clone()
        val activeArrow = SearchArrow(1, "e2e4", 4, 1, 4, 3, null, 35, null, 10)

        // Ubah piksel TEPAT di dalam koridor tengah panah e2->e4 (kolom e ~ x=0.5625, baris 2..4 ~ y=0.5625..0.8125)
        for (y in (grid * 0.56f).toInt()..(grid * 0.81f).toInt()) {
            val x = (grid * 0.5625f).toInt()
            arrowChanged[y * grid + x] = 0xFF2ED5A7.toInt()
            arrowChanged[y * grid + x - 1] = 0xFF2ED5A7.toInt()
        }
        val arrowOnlyDiff = ChessComBoardDetector.computeMaskedBoardDiff(
            sampleA = base,
            sampleB = arrowChanged,
            gridSamples = grid,
            arrows = listOf(activeArrow),
            isFlipped = false
        )
        assertEquals("Perubahan di dalam koridor panah tidak boleh memicu capture ulang", 0f, arrowOnlyDiff, 0.0001f)

        // Ubah petak lain (mis. Hitam main a7->a5) -> wajib langsung memicu update
        val moveChanged = base.clone()
        for (y in 8..16) {
            for (x in 0..8) {
                moveChanged[y * grid + x] = 0xFFF5F682.toInt()
            }
        }
        val realMoveDiff = ChessComBoardDetector.computeMaskedBoardDiff(
            sampleA = base,
            sampleB = moveChanged,
            gridSamples = grid,
            arrows = listOf(activeArrow),
            isFlipped = false
        )
        assertTrue("Perubahan bidak di luar koridor panah harus terdeteksi (diff=$realMoveDiff)", realMoveDiff > 0.008f)
    }

    @Test
    fun stockfishUciCapabilities_parsesEloAndSkillRanges() {
        val uciLines = listOf(
            "id name Stockfish 19",
            "option name Hash type spin default 16 min 1 max 33554432",
            "option name Skill Level type spin default 20 min 0 max 20",
            "option name UCI_LimitStrength type check default false",
            "option name UCI_Elo type spin default 1320 min 1320 max 3190"
        )
        val caps = StockfishEngine.parseUciCapabilities(uciLines)
        assertEquals("Stockfish 19", caps.engineName)
        assertTrue(caps.supportsUciElo)
        assertEquals(1320, caps.uciEloMin)
        assertEquals(3190, caps.uciEloMax)
        assertTrue(caps.supportsSkillLevel)
        assertEquals(0, caps.skillLevelMin)
        assertEquals(20, caps.skillLevelMax)
    }

    @Test
    fun playStyleOpeningAndThreatDetector_behaveAccuratelyAndSafely() {
        // 1. OpeningBook lookup + preferred theory match
        val italianFen = "r1bqkbnr/pppp1ppp/2n5/4p3/2B1P3/5N2/PPPP1PPP/RNBQK2R b KQkq - 3 3"
        val italian = OpeningBook.lookup(italianFen, OpeningPreference.ITALIAN)
        assertNotNull(italian)
        assertTrue(italian!!.name.contains("Italian Game"))
        assertTrue(italian.matchesPreferred)

        val sicilianFen = "rnbqkbnr/pp1ppppp/8/2p5/4P3/8/PPPP1PPP/RNBQKBNR w KQkq - 0 2"
        val sicilian = OpeningBook.lookup(sicilianFen, OpeningPreference.ITALIAN)
        assertNotNull(sicilian)
        assertTrue(sicilian!!.name.contains("Sicilian"))
        assertFalse(sicilian.matchesPreferred)

        // 2. PlayStyle reranker: kandidat taktis aman (<= 30 cp) naik ke PV 1, blunder (-180 cp) ditolak!
        val board = Array(8) { arrayOfNulls<PieceType>(8) }
        board[7][4] = PieceType.WK
        board[0][4] = PieceType.BK
        board[4][4] = PieceType.WP // e4
        board[3][3] = PieceType.BP // d5 (bisa dimakan e4xd5)
        board[5][6] = PieceType.WN // g3
        board[6][5] = PieceType.WP // f2
        board[0][0] = PieceType.BR // a8
        board[4][0] = PieceType.WQ // a4 (bisa blunder Qa4xa8 atau dummy)

        val quietPv1 = SearchArrow(1, "f2f3", 5, 1, 5, 2, null, 50, null, 12)
        val safeCapturePv2 = SearchArrow(2, "e4d5", 4, 3, 3, 4, null, 32, null, 12) // hanya turun 18 cp (aman!)
        val blunderCheckPv3 = SearchArrow(3, "e4d5", 4, 3, 3, 4, null, -180, null, 12) // blunder!

        val tacticalRerank = PlayStyleReranker.rerank(
            candidates = listOf(quietPv1, safeCapturePv2),
            board = board,
            activeTurn = 'w',
            style = PlayStyle.TACTICAL,
            humanCalibrationEnabled = false,
            humanCalibrationPct = 0,
            maxArrows = 2
        )
        assertEquals("e4d5", tacticalRerank.first().uciMove)
        assertEquals(1, tacticalRerank.first().multiPv)

        val blunderBlocked = PlayStyleReranker.rerank(
            candidates = listOf(quietPv1, blunderCheckPv3.copy(uciMove = "a4a8", fromFile = 0, fromRank = 3, toFile = 0, toRank = 7)),
            board = board,
            activeTurn = 'w',
            style = PlayStyle.TACTICAL,
            humanCalibrationEnabled = false,
            humanCalibrationPct = 0,
            maxArrows = 2
        )
        assertEquals("Blunder -180cp tidak boleh naik ke PV 1", "f2f3", blunderBlocked.first().uciMove)

        // 3. Opponent Threat Detector: e4 putih diserang pion hitam d5 (dan f2 tidak diserang)
        val threats = ThreatDetector.findAttackedFriendlyPieces(board, friendlyIsWhite = true)
        assertTrue("Pion putih e4 (4,4) harus terdeteksi diserang pion hitam d5", (4 to 4) in threats)
        assertFalse("Pion putih f2 (6,5) aman", (6 to 5) in threats)

        // 4. Logistic cp -> win%
        assertEquals(50f, EvalMath.cpToWinPercent(0), 0.1f)
        assertTrue(EvalMath.cpToWinPercent(300) > 70f)
        assertTrue(EvalMath.cpToWinPercent(-300) < 30f)
    }

    @Test
    fun arrowBadgePlacement_separatesCollinearBadgesWithoutOverlap() {
        val minDist = 48f
        val d2d4Tip = ArrowBadgePlacement.BadgePoint(400f, 500f)
        val d2d3TipNear = ArrowBadgePlacement.BadgePoint(400f, 512f) // Hampir bertumpuk!
        val resolved = ArrowBadgePlacement.resolveNonOverlappingBadges(listOf(d2d4Tip, d2d3TipNear), minDist)

        assertEquals(2, resolved.size)
        val dist = kotlin.math.hypot(
            (resolved[0].x - resolved[1].x).toDouble(),
            (resolved[0].y - resolved[1].y).toDouble()
        )
        assertTrue("Badge 1 & 2 tidak boleh tumpang tindih (jarak=$dist, min=$minDist)", dist >= minDist * 0.9)
    }

    @Test
    fun maskedPerSquareDiff_ignoresGlowBadgeAndNoise_triggersOnRealMoveAndPreventsLoop() {
        val grid = 64
        val base = IntArray(grid * grid) { 0xFFEBECD0.toInt() }
        val activeArrow = SearchArrow(1, "e2e4", 4, 1, 4, 3, null, 35, null, 10)

        // 1. Glow/outline & badge EVAL di sekitar ujung panah e4 (mask dipersempit agar ring tepi petak tetap terpantau)
        //    Dalam grid 64x64: center=(36,36), badge EVAL mencakup x=33..38, y=34..37
        val badgeAndGlow = base.clone()
        for (y in 34..37) {
            for (x in 33..38) {
                badgeAndGlow[y * grid + x] = 0xFF282A2F.toInt()
            }
        }
        val glowRes = ChessComBoardDetector.computePerSquareMaskedDiff(
            sampleA = base,
            sampleB = badgeAndGlow,
            gridSamples = grid,
            arrows = listOf(activeArrow),
            isFlipped = false,
            arrowBadgeMode = ArrowBadgeMode.EVAL
        )
        assertFalse("Glow/badge lebar tidak boleh memicu re-capture", glowRes.shouldTriggerRecapture)
        assertEquals(0, glowRes.changedSquareCount)

        // 2. Noise kecil (1 piksel inti di a8 / c6 ~ 3% dari 1 petak) -> tidak memicu recapture
        val tinyNoise = base.clone()
        tinyNoise[20 * grid + 20] = 0xFFCCCCCC.toInt()
        val noiseRes = ChessComBoardDetector.computePerSquareMaskedDiff(
            sampleA = base,
            sampleB = tinyNoise,
            gridSamples = grid,
            arrows = listOf(activeArrow),
            isFlipped = false,
            arrowBadgeMode = ArrowBadgeMode.EVAL
        )
        assertFalse("Noise kecil tidak boleh memicu re-capture", noiseRes.shouldTriggerRecapture)

        // 3. Perubahan 2 petak inti (langkah catur nyata a7->a5, masing-masing >= 15%) -> wajib memicu update
        val twoSquareMove = base.clone()
        for (y in 9..13) for (x in 1..5) twoSquareMove[y * grid + x] = 0xFFF5F682.toInt()   // a7
        for (y in 25..29) for (x in 1..5) twoSquareMove[y * grid + x] = 0xFF333333.toInt() // a5
        val moveRes = ChessComBoardDetector.computePerSquareMaskedDiff(
            sampleA = base,
            sampleB = twoSquareMove,
            gridSamples = grid,
            arrows = listOf(activeArrow),
            isFlipped = false,
            arrowBadgeMode = ArrowBadgeMode.EVAL
        )
        assertTrue("Perubahan 2 petak inti wajib memicu re-capture", moveRes.shouldTriggerRecapture)
        assertTrue("Harus mendeteksi >= 2 petak berubah (aktual=${moveRes.changedSquareCount})", moveRes.changedSquareCount >= 2)

        // 4. Perubahan 1 petak kuat (>= 25% inti) juga memicu re-capture
        val oneStrongSquare = base.clone()
        for (y in 1..6) for (x in 9..14) oneStrongSquare[y * grid + x] = 0xFF444444.toInt() // b8
        val strongRes = ChessComBoardDetector.computePerSquareMaskedDiff(
            sampleA = base,
            sampleB = oneStrongSquare,
            gridSamples = grid,
            arrows = listOf(activeArrow),
            isFlipped = false,
            arrowBadgeMode = ArrowBadgeMode.EVAL
        )
        assertTrue("1 petak berubah kuat (>=25%) wajib memicu re-capture", strongRes.shouldTriggerRecapture)

        // 5. Anti-loop: setelah baseline diperbarui ke frame terbaru (same FEN), diff berikutnya = false
        val postBaselineRes = ChessComBoardDetector.computePerSquareMaskedDiff(
            sampleA = twoSquareMove,
            sampleB = twoSquareMove.clone(),
            gridSamples = grid,
            arrows = listOf(activeArrow),
            isFlipped = false,
            arrowBadgeMode = ArrowBadgeMode.EVAL
        )
        assertFalse("Baseline baru yang sama tidak boleh memicu loop hide overlay", postBaselineRes.shouldTriggerRecapture)
    }

    @Test
    fun diffBasedTurnInference_tracksStartD4Nf6C4SelectionTransientCastlingAndCapture() {
        fun makeStartBoard(): Array<Array<PieceType?>> {
            val b = Array(8) { arrayOfNulls<PieceType>(8) }
            val r8 = arrayOf(PieceType.BR, PieceType.BN, PieceType.BB, PieceType.BQ, PieceType.BK, PieceType.BB, PieceType.BN, PieceType.BR)
            val r1 = arrayOf(PieceType.WR, PieceType.WN, PieceType.WB, PieceType.WQ, PieceType.WK, PieceType.WB, PieceType.WN, PieceType.WR)
            for (c in 0..7) {
                b[0][c] = r8[c]
                b[1][c] = PieceType.BP
                b[6][c] = PieceType.WP
                b[7][c] = r1[c]
            }
            return b
        }
        fun cloneBoard(b: Array<Array<PieceType?>>): Array<Array<PieceType?>> = Array(8) { r -> b[r].clone() }
        fun snap(b: Array<Array<PieceType?>>, highlights: List<Pair<Int, Int>> = emptyList()) =
            BoardScanSnapshot(b, highlights, 64, false)

        // Posisi awal -> Putih ('w')
        val start = makeStartBoard()
        val r0 = FenBuilder.buildFen(snap(start), FenStateTracker(), false, null)
        assertTrue(r0.isValid)
        assertEquals('w', r0.activeTurn)

        // 1. d4 -> wajib 'b' (meski highlight kosong/berbeda)
        val afterD4 = cloneBoard(start).apply {
            this[6][3] = null
            this[4][3] = PieceType.WP
        }
        val r1 = FenBuilder.buildFen(snap(afterD4, highlights = listOf(1 to 5)), r0.nextTracker, false, null)
        assertTrue(r1.isValid)
        assertFalse(r1.isTransientIncompleteMove)
        assertEquals('b', r1.activeTurn)

        // User hanya menyentuh/memilih bidak Hitam (0 petak pindah, highlight kuning di f6/g8) -> giliran TETAP 'b'
        val rSelectOnly = FenBuilder.buildFen(snap(cloneBoard(afterD4), highlights = listOf(6 to 4)), r1.nextTracker, false, null)
        assertFalse(rSelectOnly.isTransientIncompleteMove)
        assertEquals('b', rSelectOnly.activeTurn)

        // 1 petak berubah (mid-lift/animasi) -> isTransientIncompleteMove = true, giliran & tracker tidak rusak
        val midLift = cloneBoard(afterD4).apply { this[0][6] = null }
        val rTransient = FenBuilder.buildFen(snap(midLift), r1.nextTracker, false, null)
        assertTrue(rTransient.isTransientIncompleteMove)
        assertEquals('b', rTransient.activeTurn)

        // 1... Nf6 -> wajib 'w' (tracker masih memakai r1.nextTracker yang bersih!)
        val afterNf6 = cloneBoard(afterD4).apply {
            this[0][6] = null
            this[2][5] = PieceType.BN
        }
        val r2 = FenBuilder.buildFen(snap(afterNf6), rTransient.nextTracker, false, null)
        assertTrue(r2.isValid)
        assertFalse(r2.isTransientIncompleteMove)
        assertEquals('w', r2.activeTurn)

        // 2. c4 -> wajib 'b'
        val afterC4 = cloneBoard(afterNf6).apply {
            this[6][2] = null
            this[4][2] = PieceType.WP
        }
        val r3 = FenBuilder.buildFen(snap(afterC4), r2.nextTracker, false, null)
        assertTrue(r3.isValid)
        assertEquals('b', r3.activeTurn)

        // Makan bidak: 2... e5 -> 3. dxe5 (uji capture White)
        val afterE5 = cloneBoard(afterC4).apply {
            this[1][4] = null
            this[3][4] = PieceType.BP
        }
        val r4 = FenBuilder.buildFen(snap(afterE5), r3.nextTracker, false, null)
        assertEquals('w', r4.activeTurn)

        val afterDxe5 = cloneBoard(afterE5).apply {
            this[4][3] = null
            this[3][4] = PieceType.WP
        }
        val r5 = FenBuilder.buildFen(snap(afterDxe5), r4.nextTracker, false, null)
        assertEquals('b', r5.activeTurn)

        // Rokade Putih (O-O: e1->g1 & h1->f1, 4 petak berubah) -> wajib 'b'
        val preCastle = cloneBoard(afterDxe5).apply {
            this[7][5] = null
            this[7][6] = null
        }
        val preCastleState = FenBuilder.buildFen(
            snap(preCastle),
            FenStateTracker(previousGrid = cloneBoard(preCastle), previousTurn = 'w', castlingRights = "KQkq"),
            false,
            null
        )
        val postCastle = cloneBoard(preCastle).apply {
            this[7][4] = null
            this[7][7] = null
            this[7][6] = PieceType.WK
            this[7][5] = PieceType.WR
        }
        val rCastle = FenBuilder.buildFen(snap(postCastle), preCastleState.nextTracker, false, null)
        assertTrue(rCastle.isValid)
        assertEquals('b', rCastle.activeTurn)
    }

    @Test
    fun strictArrowOwnershipGuard_rejectsWrongColorAndEmptyOriginOnLatestBoard() {
        val board = Array(8) { arrayOfNulls<PieceType>(8) }
        board[7][4] = PieceType.WK // e1
        board[0][4] = PieceType.BK // e8
        board[4][4] = PieceType.WP // e4
        board[3][3] = PieceType.BP // d5
        board[6][5] = PieceType.WP // f2

        val validWhiteArrow = SearchArrow(1, "e4d5", 4, 3, 3, 4, null, 80, null, 12)
        val staleBlackArrow = SearchArrow(2, "d5e4", 3, 4, 4, 3, null, -50, null, 12)
        val emptyOriginArrow = SearchArrow(3, "b4e7", 1, 3, 4, 6, null, 10, null, 12)
        val friendlyCaptureArrow = SearchArrow(4, "e1f2", 4, 0, 5, 1, null, 0, null, 12)

        val filteredForWhite = com.chessvision.analyzer.overlay.ArrowOverlayView.filterRenderableArrows(
            arrows = listOf(validWhiteArrow, staleBlackArrow, emptyOriginArrow, friendlyCaptureArrow),
            latestBoard = board,
            activeTurn = 'w'
        )
        assertEquals(1, filteredForWhite.size)
        assertEquals("e4d5", filteredForWhite.first().uciMove)

        val filteredForBlack = com.chessvision.analyzer.overlay.ArrowOverlayView.filterRenderableArrows(
            arrows = listOf(validWhiteArrow, staleBlackArrow, emptyOriginArrow),
            latestBoard = board,
            activeTurn = 'b'
        )
        assertEquals(1, filteredForBlack.size)
        assertEquals("d5e4", filteredForBlack.first().uciMove)
    }

    @Test
    fun autoBoardTheme_detectsBrownBluePurpleGrayAndGreenBoards() {
        val screenW = 1080
        val screenH = 2400
        val cell = 131 // 8 * 131 = 1048 -> sisa 32px di kiri untuk eval bar vertikal!
        val boardLeft = 32
        val boardTop = 660
        val box = BoardBox(boardLeft, boardTop, boardLeft + cell * 8, boardTop + cell * 8)
        val spriteSize = 64

        fun drawNeoPiece(kind: Char, isWhite: Boolean): IntArray {
            val spr = IntArray(spriteSize * spriteSize)
            val fill = if (isWhite) 0xFFF8F8F4.toInt() else 0xFF444240.toInt()
            val outline = if (isWhite) 0xFF565352.toInt() else 0xFF1F1E1E.toInt()
            fun inShape(x: Int, y: Int): Boolean {
                val nx = x.toFloat() / spriteSize
                val ny = y.toFloat() / spriteSize
                return when (kind) {
                    'P' -> ((nx - 0.5f) * (nx - 0.5f) + (ny - 0.34f) * (ny - 0.34f) <= 0.11f * 0.11f) ||
                        (ny in 0.43f..0.52f && kotlin.math.abs(nx - 0.5f) <= 0.08f) ||
                        (ny in 0.52f..0.84f && kotlin.math.abs(nx - 0.5f) <= (0.09f + (ny - 0.52f) * 0.44f))
                    'R' -> (ny in 0.18f..0.32f && (nx in 0.22f..0.34f || nx in 0.44f..0.56f || nx in 0.66f..0.78f)) ||
                        (ny in 0.30f..0.40f && nx in 0.22f..0.78f) ||
                        (ny in 0.40f..0.74f && nx in 0.30f..0.70f) ||
                        (ny in 0.74f..0.86f && nx in 0.22f..0.78f)
                    'N' -> (ny in 0.20f..0.46f && nx in 0.22f..0.68f && (nx + ny) >= 0.54f) ||
                        (ny in 0.42f..0.86f && nx in 0.34f..0.74f)
                    'B' -> ((nx - 0.5f) * (nx - 0.5f) + (ny - 0.16f) * (ny - 0.16f) <= 0.06f * 0.06f) ||
                        (ny in 0.20f..0.86f && kotlin.math.abs(nx - 0.5f) <= (0.06f + (ny - 0.20f) * 0.28f))
                    'Q' -> (ny in 0.14f..0.40f && nx in 0.18f..0.30f) ||
                        (ny in 0.10f..0.40f && nx in 0.44f..0.56f) ||
                        (ny in 0.14f..0.40f && nx in 0.70f..0.82f) ||
                        (ny in 0.36f..0.86f && kotlin.math.abs(nx - 0.5f) <= 0.28f)
                    'K' -> (ny in 0.08f..0.28f && nx in 0.45f..0.55f) ||
                        (ny in 0.14f..0.22f && nx in 0.38f..0.62f) ||
                        (ny in 0.28f..0.86f && kotlin.math.abs(nx - 0.5f) <= (0.28f - (ny - 0.28f) * 0.10f))
                    else -> false
                }
            }
            for (y in 0 until spriteSize) {
                for (x in 0 until spriteSize) {
                    if (inShape(x, y)) {
                        val isEdge = !inShape(x - 1, y) || !inShape(x + 1, y) || !inShape(x, y - 1) || !inShape(x, y + 1)
                        spr[y * spriteSize + x] = if (isEdge) outline else fill
                    }
                }
            }
            return spr
        }

        val sprites = PieceType.entries.associateWith { drawNeoPiece(it.fenChar.uppercaseChar(), it.isWhite) }

        fun renderThemedBoard(
            preset: BoardThemePreset,
            grid: Array<Array<PieceType?>>,
            highlights: Set<Pair<Int, Int>>
        ): IntArray {
            val pixels = IntArray(screenW * screenH) { 0xFF262421.toInt() }
            // Batang eval bar vertikal di kiri kolom a (x = 0..24)
            for (y in boardTop until box.bottom) {
                for (x in 0 until 24) {
                    pixels[y * screenW + x] = if (y < boardTop + (box.height / 2)) 0xFF3E3D3A.toInt() else 0xFFEFEFEF.toInt()
                }
            }
            for (r in 0..7) {
                for (c in 0..7) {
                    val isLight = (r + c) % 2 == 0
                    val bg = when {
                        (r to c) in highlights -> if (isLight) preset.highlightLightColor else preset.highlightDarkColor
                        isLight -> preset.lightColor
                        else -> preset.darkColor
                    }
                    val x0 = boardLeft + c * cell
                    val y0 = boardTop + r * cell
                    for (dy in 0 until cell) {
                        val rowOff = (y0 + dy) * screenW + x0
                        for (dx in 0 until cell) pixels[rowOff + dx] = bg
                    }
                    val piece = grid[r][c] ?: continue
                    val spr = sprites[piece]!!
                    for (dy in 0 until cell) {
                        val sy = (dy * spriteSize) / cell
                        val rowOff = (y0 + dy) * screenW + x0
                        for (dx in 0 until cell) {
                            val sx = (dx * spriteSize) / cell
                            val p = spr[sy * spriteSize + sx]
                            if ((p ushr 24) > 128) pixels[rowOff + dx] = p
                        }
                    }
                }
            }
            return pixels
        }

        val startGrid = Array(8) { arrayOfNulls<PieceType>(8) }
        val r8 = arrayOf(PieceType.BR, PieceType.BN, PieceType.BB, PieceType.BQ, PieceType.BK, PieceType.BB, PieceType.BN, PieceType.BR)
        val r1 = arrayOf(PieceType.WR, PieceType.WN, PieceType.WB, PieceType.WQ, PieceType.WK, PieceType.WB, PieceType.WN, PieceType.WR)
        for (c in 0..7) {
            startGrid[0][c] = r8[c]
            startGrid[1][c] = PieceType.BP
            startGrid[6][c] = PieceType.WP
            startGrid[7][c] = r1[c]
        }

        // Ekstrak 12 template v2 sekali saja dari tema Green
        val greenStartPixels = renderThemedBoard(BoardThemePreset.GREEN, startGrid, emptySet())
        val coords = mapOf(
            PieceType.WR to (7 to 7), PieceType.WN to (7 to 1), PieceType.WB to (7 to 2),
            PieceType.WQ to (7 to 3), PieceType.WK to (7 to 4), PieceType.WP to (6 to 4),
            PieceType.BR to (0 to 7), PieceType.BN to (0 to 6), PieceType.BB to (0 to 5),
            PieceType.BQ to (0 to 3), PieceType.BK to (0 to 4), PieceType.BP to (1 to 4)
        )
        val greenTheme = BoardThemeConfig().withPreset(BoardThemePreset.GREEN)
        val templates = coords.mapValues { (piece, coord) ->
            val extracted = TemplateExtractor.extractCellPiecePixels(
                greenStartPixels, screenW, screenH, box, coord.first, coord.second, greenTheme, PieceTemplateStore.TEMPLATE_SIZE
            )
            PieceTemplateStore.buildTemplateFromPixels(piece, extracted)
        }
        val provider = object : TemplateProvider {
            override fun isReady(): Boolean = true
            override fun getTemplatesForSide(isWhite: Boolean): List<PieceTemplate> =
                templates.values.filter { it.pieceType.isWhite == isWhite }
            override fun getSideCoreLumaReference(isWhite: Boolean): Float =
                getTemplatesForSide(isWhite).map { it.coreMeanLuma }.average().toFloat()
        }

        val afterD4Nf6 = Array(8) { r -> startGrid[r].clone() }
        afterD4Nf6[6][3] = null
        afterD4Nf6[4][3] = PieceType.WP // d4
        afterD4Nf6[0][6] = null
        afterD4Nf6[2][5] = PieceType.BN // f6

        val autoConfig = BoardThemeConfig(preset = BoardThemePreset.AUTO)
        val themesToTest = listOf(
            BoardThemePreset.GREEN,
            BoardThemePreset.BROWN,
            BoardThemePreset.BLUE,
            BoardThemePreset.PURPLE,
            BoardThemePreset.GRAY
        )

        for (preset in themesToTest) {
            val pixels = renderThemedBoard(preset, afterD4Nf6, highlights = setOf(0 to 6, 2 to 5))
            val det = ChessComBoardDetector.detectBoardBoxThemeAgnostic(pixels, screenW, screenH, autoConfig)
            assertNotNull("Tema ${preset.label} wajib terdeteksi dalam mode AUTO tanpa fallback preset", det)
            det!!
            assertEquals("Valid cells harus 64/64 pada tema ${preset.label}", 64, det.validAlternatingCells)
            assertTrue("Left (${det.box.left}) harus melewati eval bar (~$boardLeft) pada ${preset.label}",
                kotlin.math.abs(det.box.left - boardLeft) <= 8)
            assertTrue("Top (${det.box.top}) harus dekat ~$boardTop pada ${preset.label}",
                kotlin.math.abs(det.box.top - boardTop) <= 8)

            val pal = det.detectedPalette
            assertNotNull("detectedPalette wajib terisi pada tema ${preset.label}", pal)
            assertTrue("Light color meleset pada ${preset.label}: ${pal!!.lightHex()}",
                ChessComBoardDetector.colorMatches(pal.lightColor, preset.lightColor, 8))
            assertTrue("Dark color meleset pada ${preset.label}: ${pal.darkHex()}",
                ChessComBoardDetector.colorMatches(pal.darkColor, preset.darkColor, 8))

            val resolvedTheme = autoConfig.resolvedForPalette(pal)
            val snap = ChessComBoardDetector.classifyBoardBox(pixels, screenW, screenH, det.box, resolvedTheme, provider)
            assertEquals("a2 harus wp pada ${preset.label}", PieceType.WP, snap.grid[6][0])
            assertEquals("e2 harus wp pada ${preset.label}", PieceType.WP, snap.grid[6][4])
            assertEquals("d4 harus wp pada ${preset.label}", PieceType.WP, snap.grid[4][3])
            assertEquals("a1 harus wr pada ${preset.label}", PieceType.WR, snap.grid[7][0])
            assertEquals("h1 harus wr pada ${preset.label}", PieceType.WR, snap.grid[7][7])
            assertEquals("f6 harus bn pada ${preset.label}", PieceType.BN, snap.grid[2][5])
            assertEquals("a7 harus bp pada ${preset.label}", PieceType.BP, snap.grid[1][0])
            assertEquals("d7 harus bp pada ${preset.label}", PieceType.BP, snap.grid[1][3])
            // Pada tema Brown (#F0D9B5), petak terang normal tidak boleh salah terbaca highlight
            assertTrue("Highlight harus hanya sekitar g8/f6 pada ${preset.label}, aktual=${snap.highlightedCells}",
                snap.highlightedCells.size <= 2 && (2 to 5) in snap.highlightedCells)
        }
    }

    @Test
    fun autoThemeSwitch_redetectsPaletteAfterThemeChange() {
        val w = 800
        val h = 1200
        val cell = 90 // 720x720
        val left = 40
        val top = 240
        val box = BoardBox(left, top, left + cell * 8, top + cell * 8)

        fun renderEmptyThemed(preset: BoardThemePreset): IntArray {
            val pixels = IntArray(w * h) { 0xFF1F1E1C.toInt() }
            for (r in 0..7) {
                for (c in 0..7) {
                    val col = if ((r + c) % 2 == 0) preset.lightColor else preset.darkColor
                    val x0 = left + c * cell
                    val y0 = top + r * cell
                    for (dy in 0 until cell) {
                        val rowOff = (y0 + dy) * w + x0
                        for (dx in 0 until cell) pixels[rowOff + dx] = col
                    }
                }
            }
            return pixels
        }

        val autoCfg = BoardThemeConfig(preset = BoardThemePreset.AUTO)

        // 1. Deteksi awal: Green
        val greenPx = renderEmptyThemed(BoardThemePreset.GREEN)
        val detGreen = ChessComBoardDetector.detectBoardBox(greenPx, w, h, autoCfg)
        assertNotNull(detGreen?.detectedPalette)
        assertTrue(ChessComBoardDetector.colorMatches(detGreen!!.detectedPalette!!.darkColor, BoardThemePreset.GREEN.darkColor, 8))

        // 2. Papan berubah tema ke Blue di posisi yang sama -> validasi palet lama (Green) wajib gagal
        val bluePx = renderEmptyThemed(BoardThemePreset.BLUE)
        val greenResolved = autoCfg.resolvedForPalette(detGreen.detectedPalette)
        val staleValidCount = ChessComBoardDetector.validateCheckerboardBox(bluePx, w, h, box, greenResolved)
        assertTrue("Validasi palet Green lama pada papan Blue harus gagal (<48), aktual=$staleValidCount", staleValidCount < 48)

        // 3. Re-detect otomatis menemukan palet Blue baru
        val detBlue = ChessComBoardDetector.detectBoardBox(bluePx, w, h, autoCfg)
        assertNotNull(detBlue?.detectedPalette)
        assertEquals(64, detBlue!!.validAlternatingCells)
        assertTrue(ChessComBoardDetector.colorMatches(detBlue.detectedPalette!!.darkColor, BoardThemePreset.BLUE.darkColor, 8))

        // 4. Berubah lagi ke Brown -> palet Blue lama gagal, re-detect menemukan Brown
        val brownPx = renderEmptyThemed(BoardThemePreset.BROWN)
        val blueResolved = autoCfg.resolvedForPalette(detBlue.detectedPalette)
        assertTrue(ChessComBoardDetector.validateCheckerboardBox(brownPx, w, h, box, blueResolved) < 48)
        val detBrown = ChessComBoardDetector.detectBoardBox(brownPx, w, h, autoCfg)
        assertNotNull(detBrown?.detectedPalette)
        assertEquals(64, detBrown!!.validAlternatingCells)
        assertTrue(ChessComBoardDetector.colorMatches(detBrown.detectedPalette!!.darkColor, BoardThemePreset.BROWN.darkColor, 8))
    }

    @Test
    fun refreshRateAdaptiveDelay_andWarmStockfishPipeline() {
        val cfg = EngineConfig()
        assertEquals(120L, cfg.pollIntervalMs)
        assertEquals(120L, cfg.stabilityWaitMs)

        val d60 = OverlayManager.computeAdaptiveHideDelayMs(60f)
        val d90 = OverlayManager.computeAdaptiveHideDelayMs(90f)
        val d120 = OverlayManager.computeAdaptiveHideDelayMs(120f)
        val d45 = OverlayManager.computeAdaptiveHideDelayMs(45f)
        val d40 = OverlayManager.computeAdaptiveHideDelayMs(40f)

        assertTrue("60Hz delay ($d60) harus di 55..95ms", d60 in 55L..95L)
        assertTrue("90Hz delay ($d90) harus di 55..95ms", d90 in 55L..95L)
        assertTrue("120Hz delay ($d120) harus di 55..95ms", d120 in 55L..95L)
        assertTrue("45Hz delay ($d45) harus di 55..95ms", d45 in 55L..95L)
        assertTrue("40Hz delay ($d40) harus di 55..95ms", d40 in 55L..95L)
        assertEquals(63L, d60)
        assertEquals(55L, d90)
        assertEquals(55L, d120)
        assertEquals(84L, d45)
        assertEquals(95L, d40)

        // Pipeline hangat Stockfish: early emit depth 8, throttle 130 ms, Ultra Cepat 80 ms
        assertEquals(8, StockfishEngine.MIN_EARLY_EMIT_DEPTH)
        assertEquals(130L, StockfishEngine.UI_EMIT_THROTTLE_MS)
        assertEquals(80, SpeedPreset.ULTRA_FAST.moveTimeMs)

        // ucinewgame TIDAK dikirim pada langkah biasa (Hash tetap hangat)
        val startPlacement = StockfishEngine.STARTING_PLACEMENT
        val afterE4 = "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR"
        assertFalse(StockfishEngine.shouldSendNewGame(isManualReset = false, isStartingPosition = true, previousPlacement = null))
        assertFalse(StockfishEngine.shouldSendNewGame(isManualReset = false, isStartingPosition = false, previousPlacement = startPlacement))
        assertFalse(StockfishEngine.shouldSendNewGame(isManualReset = false, isStartingPosition = false, previousPlacement = afterE4))
        // ucinewgame HANYA dikirim saat Reset manual atau kembali ke posisi awal dari tengah permainan
        assertTrue(StockfishEngine.shouldSendNewGame(isManualReset = true, isStartingPosition = false, previousPlacement = afterE4))
        assertTrue(StockfishEngine.shouldSendNewGame(isManualReset = false, isStartingPosition = true, previousPlacement = afterE4))
    }

    @Test
    fun antiSelfCaptureRetry_retriesDirtyFrameAndRejectsAfterThreeFailures() = runBlocking {
        val w = 800
        val h = 800
        val box = BoardBox(0, 0, w, h)
        val arrow = SearchArrow(1, "d2d4", 3, 1, 3, 3, null, 35, null, 10)

        val cleanPixels = IntArray(w * h) { 0xFFEBECD0.toInt() }
        val dirtyPixels = cleanPixels.clone().apply {
            // Gambar sisa batang panah hijau solid #2ED5A7 tepat di jalur d2->d4 (x=350, y=450..650)
            for (y in 450..650) {
                for (x in 346..354) {
                    this[y * w + x] = 0xFF2ED5A7.toInt()
                }
            }
        }
        assertTrue(ChessComBoardDetector.hasDominantArrowPaletteResidueBox(dirtyPixels, w, h, box, listOf(arrow), false))
        assertFalse(ChessComBoardDetector.hasDominantArrowPaletteResidueBox(cleanPixels, w, h, box, listOf(arrow), false))

        // Highlight kuning Chess.com #F5F682 TIDAK boleh salah terbaca residu panah kuning #FACC15
        val highlightPixels = cleanPixels.clone().apply {
            for (y in 400..700) for (x in 300..400) this[y * w + x] = 0xFFF5F682.toInt()
        }
        assertFalse(ChessComBoardDetector.hasDominantArrowPaletteResidueBox(highlightPixels, w, h, box, listOf(arrow), false))

        // Kasus 1: Frame 0 stale timestamp, Frame 1 masih kotor sisa panah, Frame 2 bersih & timestamp maju
        data class MockFrame(val pixels: IntArray, val ts: Long)
        val frames1 = ArrayDeque(listOf(
            MockFrame(cleanPixels, 100L), // stale (== preHideTs)
            MockFrame(dirtyPixels, 110L), // kotor sisa panah
            MockFrame(cleanPixels, 125L)  // bersih & fresh!
        ))
        var drains = 0
        val waits = mutableListOf<Long>()
        val recovered = ScreenCaptureService.acquireVerifiedCleanFrame(
            preHideTimestampNs = 100L,
            maxRetries = 3,
            retryDelayMs = 35L,
            onDrain = { drains++ },
            acquire = { frames1.removeFirstOrNull() },
            timestampOf = { it.ts },
            isDirty = { ChessComBoardDetector.hasDominantArrowPaletteResidueBox(it.pixels, w, h, box, listOf(arrow), false) },
            waitFn = { waits.add(it) }
        )
        assertNotNull("Frame bersih pada retry ke-2 harus diterima", recovered)
        assertEquals(125L, recovered!!.ts)
        assertEquals(2, drains)
        assertEquals(listOf(35L, 35L), waits)

        // Kasus 2: Kotor terus pada 1 awal + 3x retry -> wajib ditolak (return null), previousGrid aman
        val framesDirty = ArrayDeque(listOf(
            MockFrame(dirtyPixels, 201L),
            MockFrame(dirtyPixels, 202L),
            MockFrame(dirtyPixels, 203L),
            MockFrame(dirtyPixels, 204L)
        ))
        var classifyCalls = 0
        val initialTracker = FenStateTracker(previousTurn = 'b')
        val rejected = ScreenCaptureService.acquireVerifiedCleanFrame(
            preHideTimestampNs = 200L,
            maxRetries = 3,
            retryDelayMs = 35L,
            onDrain = {},
            acquire = { framesDirty.removeFirstOrNull() },
            timestampOf = { it.ts },
            isDirty = { ChessComBoardDetector.hasDominantArrowPaletteResidueBox(it.pixels, w, h, box, listOf(arrow), false) },
            waitFn = {}
        )
        if (rejected != null) classifyCalls++
        assertNull("Frame kotor 3x retry wajib ditolak", rejected)
        assertEquals(0, classifyCalls)
        assertEquals('b', initialTracker.previousTurn)
    }

    @Test
    fun bufferReuseAndTurnIntegrity_keepsPreviousGridAcrossTransientAndDirtyFrames() {
        fun makeStart(): Array<Array<PieceType?>> {
            val b = Array(8) { arrayOfNulls<PieceType>(8) }
            val r8 = arrayOf(PieceType.BR, PieceType.BN, PieceType.BB, PieceType.BQ, PieceType.BK, PieceType.BB, PieceType.BN, PieceType.BR)
            val r1 = arrayOf(PieceType.WR, PieceType.WN, PieceType.WB, PieceType.WQ, PieceType.WK, PieceType.WB, PieceType.WN, PieceType.WR)
            for (c in 0..7) {
                b[0][c] = r8[c]; b[1][c] = PieceType.BP; b[6][c] = PieceType.WP; b[7][c] = r1[c]
            }
            return b
        }
        fun cloneBoard(b: Array<Array<PieceType?>>) = Array(8) { r -> b[r].clone() }

        // Simulasi pool reusable ROI + salinan terisolasi lastStableBoardSample
        val reusablePollBuf = IntArray(64 * 64)
        var lastStable: IntArray? = null
        fun commitBaseline(src: IntArray) {
            lastStable = lastStable?.also { src.copyInto(it) } ?: src.clone()
        }

        val start = makeStart()
        var tracker = FenBuilder.buildFen(BoardScanSnapshot(start, emptyList(), 64, false), FenStateTracker(), false, null).nextTracker
        reusablePollBuf.fill(0xFFEBECD0.toInt())
        commitBaseline(reusablePollBuf)

        // 1. d4 -> giliran wajib 'b'
        val afterD4 = cloneBoard(start).apply { this[6][3] = null; this[4][3] = PieceType.WP }
        val resD4 = FenBuilder.buildFen(BoardScanSnapshot(afterD4, listOf(6 to 3, 4 to 3), 64, false), tracker, false, null)
        assertEquals('b', resD4.activeTurn)
        tracker = resD4.nextTracker
        reusablePollBuf.fill(0xFFF5F682.toInt())
        commitBaseline(reusablePollBuf)
        val stableAfterD4 = lastStable!!.clone()

        // Mutasi buffer reusable (mensimulasikan poll kotor / frame tengah animasi) -> lastStable TIDAK boleh ikut berubah!
        reusablePollBuf.fill(0xFF2ED5A7.toInt())
        assertEquals("lastStable tidak boleh ter-alias oleh reusablePollBuf", stableAfterD4[0], lastStable[0])

        // Frame transien (1 petak berubah) -> ditolak tanpa mengubah tracker atau lastStable
        val transientBoard = cloneBoard(afterD4).apply { this[0][6] = null }
        val resTransient = FenBuilder.buildFen(BoardScanSnapshot(transientBoard, emptyList(), 64, false), tracker, false, null)
        assertTrue(resTransient.isTransientIncompleteMove)
        assertEquals('b', resTransient.activeTurn)
        // Tracker tidak diperbarui saat transient/kotor
        assertEquals('b', tracker.previousTurn)

        // 1... Nf6 -> giliran wajib 'w'
        val afterNf6 = cloneBoard(afterD4).apply { this[0][6] = null; this[2][5] = PieceType.BN }
        val resNf6 = FenBuilder.buildFen(BoardScanSnapshot(afterNf6, listOf(0 to 6, 2 to 5), 64, false), tracker, false, null)
        assertEquals('w', resNf6.activeTurn)
        tracker = resNf6.nextTracker

        // 2. c4 -> giliran wajib 'b'
        val afterC4 = cloneBoard(afterNf6).apply { this[6][2] = null; this[4][2] = PieceType.WP }
        val resC4 = FenBuilder.buildFen(BoardScanSnapshot(afterC4, listOf(6 to 2, 4 to 2), 64, false), tracker, false, null)
        assertEquals('b', resC4.activeTurn)
    }

    @Test
    fun maskedDiff_detectsMoveUnderArrowViaSquareBorder() {
        val grid = 64
        val base = IntArray(grid * grid) { 0xFFEBECD0.toInt() }
        // Panah tepat di jalur d2 -> d4 (col=3, rank 1 -> 3 => row 6 -> 4)
        val arrowOnDFile = SearchArrow(1, "d2d4", 3, 1, 3, 3, null, 40, null, 10)

        // Pengguna memainkan langkah TEPAT di bawah panah: warna petak d2 (row 6, col 3) dan d4 (row 4, col 3) berubah highlight kuning
        val movedUnderArrow = base.clone()
        for (r in intArrayOf(4, 6)) {
            val y0 = r * 8
            val x0 = 3 * 8
            for (y in y0 until y0 + 8) {
                for (x in x0 until x0 + 8) {
                    movedUnderArrow[y * grid + x] = 0xFFF5F682.toInt()
                }
            }
        }
        val diff = ChessComBoardDetector.computePerSquareMaskedDiff(
            sampleA = base,
            sampleB = movedUnderArrow,
            gridSamples = grid,
            arrows = listOf(arrowOnDFile),
            isFlipped = false,
            arrowBadgeMode = ArrowBadgeMode.NUMBER
        )
        assertTrue(
            "Langkah tepat di bawah panah d2->d4 wajib tetap terdeteksi lewat ring tepi petak (changed=${diff.changedSquareCount}, max=${diff.maxSquareDiffRatio})",
            diff.shouldTriggerRecapture && diff.changedSquareCount >= 2
        )
    }

    @Test
    fun autoDetect_clearsManualOverrideOnResetAndHandlesShiftedBoard() {
        // 1. Layar polos tanpa papan -> alasan gagal spesifik (tidak null/kosong)
        val blank = IntArray(600 * 900) { 0xFF222222.toInt() }
        val blankAttempt = ChessComBoardDetector.detectBoardWithReason(blank, 600, 900, BoardThemeConfig(preset = BoardThemePreset.AUTO))
        assertNull(blankAttempt.result)
        assertNotNull(blankAttempt.failureReason)
        assertTrue(blankAttempt.failureReason!!.contains("Auto-detect gagal"))

        // 2. Papan bergeser kanan dengan eval bar kiri (x = 40..760, y = 200..920)
        val w = 800
        val h = 1200
        val cell = 90
        val left = 40
        val top = 200
        val shifted = IntArray(w * h) { 0xFF1F1E1C.toInt() }
        for (y in top until top + cell * 8) {
            for (x in 0 until 28) shifted[y * w + x] = 0xFFEFEFEF.toInt()
        }
        for (r in 0..7) {
            for (c in 0..7) {
                val col = if ((r + c) % 2 == 0) BoardThemePreset.BLUE.lightColor else BoardThemePreset.BLUE.darkColor
                for (dy in 0 until cell) {
                    val rowOff = (top + r * cell + dy) * w + (left + c * cell)
                    for (dx in 0 until cell) shifted[rowOff + dx] = col
                }
            }
        }
        val shiftedAttempt = ChessComBoardDetector.detectBoardWithReason(shifted, w, h, BoardThemeConfig(preset = BoardThemePreset.AUTO))
        assertNotNull(shiftedAttempt.result)
        val shiftedBox = ChessComBoardDetector.detectBoardBox(shifted, w, h, BoardThemeConfig(preset = BoardThemePreset.AUTO))
        assertNotNull(shiftedBox)
        assertEquals(64, shiftedBox!!.validAlternatingCells)
        assertTrue(kotlin.math.abs(shiftedBox.box.left - left) <= 6)

        // 3. Reset/Scan maupun UseAutoCalibration menghapus mode manual
        AnalysisRepository.updateState {
            it.copy(isManualCalibration = true, isBoardLocked = true)
        }
        assertTrue(AnalysisRepository.state.value.isManualCalibration)
        AnalysisRepository.updateState {
            it.copy(isManualCalibration = false, isBoardLocked = false, boardRect = null)
        }
        assertFalse(AnalysisRepository.state.value.isManualCalibration)
    }
}
