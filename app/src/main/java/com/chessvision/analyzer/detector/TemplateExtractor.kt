package com.chessvision.analyzer.detector

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.chessvision.analyzer.data.BoardThemeConfig
import com.chessvision.analyzer.data.PieceType
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class TemplateExtractionResult(
    val success: Boolean,
    val isFlipped: Boolean,
    val boardRect: Rect?,
    val savedFiles: List<String>,
    val message: String
)

/**
 * Ekstraktor 1-klik untuk menghasilkan 12 template bidak (wk..bp) transparan
 * langsung dari screenshot posisi awal papan Chess.com.
 */
object TemplateExtractor {

    private const val OUTPUT_SIZE = 64

    fun extractFromStartingScreenshot(
        context: Context,
        screenshot: Bitmap,
        theme: BoardThemeConfig,
        overrideRect: Rect? = null
    ): TemplateExtractionResult {
        val width = screenshot.width
        val height = screenshot.height
        val pixels = IntArray(width * height)
        screenshot.getPixels(pixels, 0, width, 0, 0, width, height)

        val detected = if (overrideRect == null) {
            ChessComBoardDetector.detectBoard(pixels, width, height, theme)
        } else {
            null
        }
        val boardRect = overrideRect ?: detected?.boardRect
            ?: return TemplateExtractionResult(
                success = false,
                isFlipped = false,
                boardRect = null,
                savedFiles = emptyList(),
                message = "Papan Chess.com tidak terdeteksi di gambar. Pastikan posisi awal terlihat penuh atau atur kalibrasi manual."
            )
        val effectiveTheme = theme.resolvedForPalette(detected?.detectedPalette)

        // Deteksi orientasi dari rata-rata luminansi bidak di baris bawah (row 7) vs baris atas (row 0)
        val topLuma = averageRowForegroundLuma(pixels, width, height, boardRect, row = 0, theme = effectiveTheme)
        val bottomLuma = averageRowForegroundLuma(pixels, width, height, boardRect, row = 7, theme = effectiveTheme)
        val isFlipped = bottomLuma < topLuma

        val pieceSquares: Map<PieceType, Pair<Int, Int>> = if (!isFlipped) {
            mapOf(
                PieceType.WR to (7 to 7), // h1
                PieceType.WN to (7 to 1), // b1
                PieceType.WB to (7 to 2), // c1
                PieceType.WQ to (7 to 3), // d1
                PieceType.WK to (7 to 4), // e1
                PieceType.WP to (6 to 4), // e2 (bebas koordinat)
                PieceType.BR to (0 to 7), // h8 (bebas koordinat)
                PieceType.BN to (0 to 6), // g8
                PieceType.BB to (0 to 5), // f8
                PieceType.BQ to (0 to 3), // d8
                PieceType.BK to (0 to 4), // e8
                PieceType.BP to (1 to 4)  // e7 (bebas koordinat)
            )
        } else {
            mapOf(
                PieceType.WR to (0 to 0), // h1
                PieceType.WN to (0 to 1), // g1
                PieceType.WB to (0 to 2), // f1
                PieceType.WK to (0 to 3), // e1
                PieceType.WQ to (0 to 4), // d1
                PieceType.WP to (1 to 3), // e2
                PieceType.BR to (7 to 7), // a8
                PieceType.BN to (7 to 6), // b8
                PieceType.BB to (7 to 5), // c8
                PieceType.BK to (7 to 3), // e8
                PieceType.BQ to (7 to 4), // d8
                PieceType.BP to (6 to 3)  // e7
            )
        }

        val outDir = File(context.filesDir, "templates/neo").apply { mkdirs() }
        val saved = mutableListOf<String>()
        val builtTemplates = mutableMapOf<PieceType, PieceTemplate>()

        for ((piece, cell) in pieceSquares) {
            val (row, col) = cell
            val extracted = extractCellPieceBitmap(pixels, width, height, boardRect, row, col, effectiveTheme)
            builtTemplates[piece] = PieceTemplateStore.buildTemplate(piece, extracted)
            val file = File(outDir, "${piece.code}.png")
            FileOutputStream(file).use { fos ->
                extracted.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }
            extracted.recycle()
            saved.add(file.name)
        }

        val health = PieceTemplateStore.validateTemplatesHealth(builtTemplates)
        if (!health.isHealthy) {
            // Hapus file hasil ekstraksi yang tidak sehat agar tidak merusak deteksi live
            saved.forEach { name -> runCatching { File(outDir, name).delete() } }
            runCatching { File(outDir, PieceTemplateStore.SCHEMA_FILE_NAME).delete() }
            return TemplateExtractionResult(
                success = false,
                isFlipped = isFlipped,
                boardRect = boardRect,
                savedFiles = emptyList(),
                message = "Ekstraksi gagal validasi kesehatan: ${health.issues.joinToString("; ")}. Pastikan screenshot berupa papan posisi awal bersih."
            )
        }

        File(outDir, PieceTemplateStore.SCHEMA_FILE_NAME)
            .writeText(PieceTemplateStore.TEMPLATE_SCHEMA_VERSION.toString())

        return TemplateExtractionResult(
            success = true,
            isFlipped = isFlipped,
            boardRect = boardRect,
            savedFiles = saved,
            message = "Berhasil mengekstrak 12 template bidak v${PieceTemplateStore.TEMPLATE_SCHEMA_VERSION} (${if (isFlipped) "Hitam di bawah" else "Putih di bawah"})."
        )
    }

    private fun averageRowForegroundLuma(
        pixels: IntArray,
        imgWidth: Int,
        imgHeight: Int,
        boardRect: Rect,
        row: Int,
        theme: BoardThemeConfig
    ): Float {
        var totalLuma = 0f
        var count = 0
        val cellW = boardRect.width() / 8f
        val cellH = boardRect.height() / 8f

        for (col in 1..6) {
            val xStart = max(0, (boardRect.left + col * cellW).roundToInt())
            val xEnd = min(imgWidth, (boardRect.left + (col + 1) * cellW).roundToInt())
            val yStart = max(0, (boardRect.top + row * cellH).roundToInt())
            val yEnd = min(imgHeight, (boardRect.top + (row + 1) * cellH).roundToInt())
            val cw = max(1, xEnd - xStart)
            val ch = max(1, yEnd - yStart)
            val cellBuf = IntArray(cw * ch)
            for (y in 0 until ch) {
                System.arraycopy(pixels, (yStart + y) * imgWidth + xStart, cellBuf, y * cw, cw)
            }
            val localBg = estimateLocalSquareBackground(cellBuf, cw, ch, row, col)
            val x0 = (cw * 0.25f).roundToInt()
            val x1 = (cw * 0.75f).roundToInt()
            val y0 = (ch * 0.25f).roundToInt()
            val y1 = (ch * 0.75f).roundToInt()

            for (y in y0 until y1 step 2) {
                for (x in x0 until x1 step 2) {
                    val p = cellBuf[y * cw + x]
                    if (!colorMatches(p, localBg, theme.colorTolerance + 4)) {
                        val r = (p ushr 16) and 0xFF
                        val g = (p ushr 8) and 0xFF
                        val b = p and 0xFF
                        totalLuma += 0.299f * r + 0.587f * g + 0.114f * b
                        count++
                    }
                }
            }
        }
        return if (count > 0) totalLuma / count else 128f
    }

    /**
     * Memotong 1 petak (tanpa center-dot mask!), melakukan flood-fill ketat dari tepi petak
     * untuk menghapus warna latar aktual tanpa merusak isi bidak putih, membersihkan koordinat
     * & noise terisolasi, lalu mengembalikan Bitmap ARGB_8888 64x64 transparan.
     */
    fun extractCellPieceBitmap(
        pixels: IntArray,
        imgWidth: Int,
        imgHeight: Int,
        boardRect: Rect,
        row: Int,
        col: Int,
        theme: BoardThemeConfig
    ): Bitmap {
        val box = BoardBox(boardRect.left, boardRect.top, boardRect.right, boardRect.bottom)
        val outPixels = extractCellPiecePixels(
            pixels = pixels,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            boardBox = box,
            row = row,
            col = col,
            theme = theme,
            outputSize = OUTPUT_SIZE
        )
        return Bitmap.createBitmap(outPixels, OUTPUT_SIZE, OUTPUT_SIZE, Bitmap.Config.ARGB_8888)
    }

    /**
     * Versi pure-Kotlin (tanpa Android Bitmap) agar pipeline TemplateExtractor -> PieceTemplateStore
     * -> ChessComBoardDetector dapat diuji penuh lewat unit test JVM.
     */
    fun extractCellPiecePixels(
        pixels: IntArray,
        imgWidth: Int,
        imgHeight: Int,
        boardBox: BoardBox,
        row: Int,
        col: Int,
        theme: BoardThemeConfig,
        outputSize: Int = PieceTemplateStore.TEMPLATE_SIZE
    ): IntArray {
        val cellW = boardBox.width / 8f
        val cellH = boardBox.height / 8f
        val xStart = max(0, (boardBox.left + col * cellW).roundToInt())
        val xEnd = min(imgWidth, (boardBox.left + (col + 1) * cellW).roundToInt())
        val yStart = max(0, (boardBox.top + row * cellH).roundToInt())
        val yEnd = min(imgHeight, (boardBox.top + (row + 1) * cellH).roundToInt())

        val w = max(1, xEnd - xStart)
        val h = max(1, yEnd - yStart)
        val cellPixels = IntArray(w * h)

        for (y in 0 until h) {
            System.arraycopy(pixels, (yStart + y) * imgWidth + xStart, cellPixels, y * w, w)
        }

        val bgColor = estimateLocalSquareBackground(cellPixels, w, h, row, col)
        val floodTol = computeSafeFloodTolerance(bgColor, theme.colorTolerance)
        val isBg = floodFillBackground(cellPixels, w, h, bgColor, floodTol)
        val bgLuma = computeLuma(bgColor)
        val bgChroma = computeChroma(bgColor)
        val isNeutralDarkBg = bgLuma < 135f && bgChroma <= 24
        val residualTol = if (bgLuma > 180f || isNeutralDarkBg) {
            min(14, theme.colorTolerance)
        } else {
            min(16, theme.colorTolerance)
        }

        val fgMask = BooleanArray(w * h)
        for (y in 0 until h) {
            val ny = y.toFloat() / h
            for (x in 0 until w) {
                val nx = x.toFloat() / w
                val idx = y * w + x
                val inRankCoord = col == 0 && nx < 0.28f && ny < 0.30f
                val inFileCoord = row == 7 && nx > 0.72f && ny > 0.70f
                val inReviewBadge = nx > 0.76f && ny < 0.28f
                val inOuterBorder = nx < 0.05f || nx > 0.95f || ny < 0.05f || ny > 0.95f

                // CATATAN: center-dot mask sengaja TIDAK dipakai di sini agar inti bidak utuh
                if (!isBg[idx] && !inRankCoord && !inFileCoord && !inReviewBadge && !inOuterBorder) {
                    val p = cellPixels[idx]
                    val r = (p ushr 16) and 0xFF
                    val g = (p ushr 8) and 0xFF
                    val b = p and 0xFF
                    val chroma = max(r, max(g, b)) - min(r, min(g, b))
                    val luma = 0.299f * r + 0.587f * g + 0.114f * b
                    val isPureWhiteInterior = r > 224 && g > 224 && b > 220 && chroma <= 20
                    val isNeutralDarkInterior = bgLuma > 92f && luma <= 88f && chroma <= 24
                    // Buang piksel sisa warna latar aktual petak ini sambil melindungi inti putih & hitam netral
                    val nearActualBg = !isPureWhiteInterior && !isNeutralDarkInterior &&
                        colorMatches(p, bgColor, residualTol)
                    if (!nearActualBg || hasSolidForegroundNeighbors(isBg, w, h, x, y)) {
                        fgMask[idx] = true
                    }
                }
            }
        }

        // Bersihkan bintik noise terisolasi dan jaga piksel interior tetap solid (alpha = 255)
        val cleanedPixels = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val idx = y * w + x
                if (!fgMask[idx] || countFgNeighbors(fgMask, w, h, x, y) < 2) {
                    cleanedPixels[idx] = Color.TRANSPARENT
                } else {
                    cleanedPixels[idx] = (0xFF shl 24) or (cellPixels[idx] and 0x00FFFFFF)
                }
            }
        }

        return resampleNearest(cleanedPixels, w, h, outputSize, outputSize)
    }

    private fun resampleNearest(src: IntArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int): IntArray {
        val out = IntArray(dstW * dstH)
        for (y in 0 until dstH) {
            val sy = ((y + 0.5f) * srcH / dstH).toInt().coerceIn(0, srcH - 1)
            val srcRow = sy * srcW
            val dstRow = y * dstW
            for (x in 0 until dstW) {
                val sx = ((x + 0.5f) * srcW / dstW).toInt().coerceIn(0, srcW - 1)
                out[dstRow + x] = src[srcRow + sx]
            }
        }
        return out
    }

    private fun hasSolidForegroundNeighbors(isBg: BooleanArray, w: Int, h: Int, x: Int, y: Int): Boolean {
        var fg = 0
        for (dy in -1..1) {
            val yy = y + dy
            if (yy !in 0 until h) continue
            for (dx in -1..1) {
                val xx = x + dx
                if (xx in 0 until w && !isBg[yy * w + xx]) fg++
            }
        }
        return fg >= 6
    }

    private fun countFgNeighbors(fgMask: BooleanArray, w: Int, h: Int, x: Int, y: Int): Int {
        var c = 0
        for (dy in -1..1) {
            val yy = y + dy
            if (yy !in 0 until h) continue
            for (dx in -1..1) {
                if (dx == 0 && dy == 0) continue
                val xx = x + dx
                if (xx in 0 until w && fgMask[yy * w + xx]) c++
            }
        }
        return c
    }

    /**
     * Sampel warna latar aktual langsung dari 4 sisi tepi dalam sel (median RGB per channel),
     * mengabaikan area tengah bidak, pojok label koordinat a-h/1-8, dan ikon Game Review.
     * Tahan semua tema papan (Green, Brown, Blue, Purple, Gray) maupun highlight apa pun.
     */
    internal fun estimateLocalSquareBackground(
        cellPixels: IntArray,
        w: Int,
        h: Int,
        row: Int,
        col: Int
    ): Int {
        val rs = ArrayList<Int>(w + h)
        val gs = ArrayList<Int>(w + h)
        val bs = ArrayList<Int>(w + h)

        val stepX = max(1, w / 28)
        val stepY = max(1, h / 28)
        val topY = max(0, (h * 0.05f).toInt())
        val botY = min(h - 1, (h * 0.94f).toInt())
        val leftX = max(0, (w * 0.05f).toInt())
        val rightX = min(w - 1, (w * 0.94f).toInt())

        fun addSample(x: Int, y: Int) {
            val nx = x.toFloat() / w
            val ny = y.toFloat() / h
            if (col == 0 && nx < 0.28f && ny < 0.30f) return
            if (row == 7 && nx > 0.72f && ny > 0.70f) return
            if (nx > 0.76f && ny < 0.28f) return
            val p = cellPixels[y * w + x]
            rs.add((p ushr 16) and 0xFF)
            gs.add((p ushr 8) and 0xFF)
            bs.add(p and 0xFF)
        }

        for (x in leftX..rightX step stepX) {
            addSample(x, topY)
            addSample(x, botY)
        }
        for (y in topY..botY step stepY) {
            addSample(leftX, y)
            addSample(rightX, y)
        }

        if (rs.isEmpty()) return cellPixels[0]
        rs.sort()
        gs.sort()
        bs.sort()
        val mid = rs.size / 2
        return (0xFF shl 24) or (rs[mid] shl 16) or (gs[mid] shl 8) or bs[mid]
    }

    internal fun computeSafeFloodTolerance(bgColor: Int, baseTolerance: Int): Int {
        val bgLuma = computeLuma(bgColor)
        val bgChroma = computeChroma(bgColor)
        return when {
            bgLuma > 180f -> min(14, baseTolerance)
            bgLuma < 135f && bgChroma <= 24 -> min(12, baseTolerance) // lindungi bidak hitam di papan abu-abu/gelap
            else -> baseTolerance + 6
        }
    }

    internal fun computeLuma(pixel: Int): Float {
        val r = (pixel ushr 16) and 0xFF
        val g = (pixel ushr 8) and 0xFF
        val b = pixel and 0xFF
        return 0.299f * r + 0.587f * g + 0.114f * b
    }

    internal fun computeChroma(pixel: Int): Int {
        val r = (pixel ushr 16) and 0xFF
        val g = (pixel ushr 8) and 0xFF
        val b = pixel and 0xFF
        return max(r, max(g, b)) - min(r, min(g, b))
    }

    internal fun estimateCellBackgroundColor(
        cellPixels: IntArray,
        w: Int,
        h: Int,
        isLightParity: Boolean,
        theme: BoardThemeConfig
    ): Int {
        return estimateLocalSquareBackground(cellPixels, w, h, row = 3, col = 3)
    }

    /**
     * Flood-fill BFS dari keempat sisi tepi petak dengan proteksi gradien tepi agar latar belakang
     * terhapus bersih tanpa menembus sisi dalam bidak putih (petak terang) maupun bidak hitam
     * (petak abu-abu/gelap).
     */
    internal fun floodFillBackground(
        cellPixels: IntArray,
        w: Int,
        h: Int,
        bgColor: Int,
        tolerance: Int
    ): BooleanArray {
        val total = w * h
        val visited = BooleanArray(total)
        val queue = IntArray(total)
        var head = 0
        var tail = 0
        val bgLuma = computeLuma(bgColor)
        val bgChroma = computeChroma(bgColor)
        val strictEdgeStep = if (bgLuma < 135f && bgChroma <= 24) 10 else 22

        fun tryEnqueue(idx: Int, fromPixel: Int?) {
            if (visited[idx]) return
            val p = cellPixels[idx]
            if (!colorMatches(p, bgColor, tolerance)) return
            if (fromPixel != null && maxChannelDiff(p, fromPixel) > strictEdgeStep) return
            visited[idx] = true
            queue[tail++] = idx
        }

        for (x in 0 until w) {
            tryEnqueue(x, null)
            tryEnqueue((h - 1) * w + x, null)
        }
        for (y in 0 until h) {
            tryEnqueue(y * w, null)
            tryEnqueue(y * w + (w - 1), null)
        }

        while (head < tail) {
            val idx = queue[head++]
            val curPixel = cellPixels[idx]
            val x = idx % w
            val y = idx / w
            if (x > 0) tryEnqueue(idx - 1, curPixel)
            if (x + 1 < w) tryEnqueue(idx + 1, curPixel)
            if (y > 0) tryEnqueue(idx - w, curPixel)
            if (y + 1 < h) tryEnqueue(idx + w, curPixel)
        }
        return visited
    }

    private fun colorMatches(c1: Int, c2: Int, tol: Int): Boolean {
        return maxChannelDiff(c1, c2) <= tol
    }

    private fun maxChannelDiff(c1: Int, c2: Int): Int {
        val dr = abs(((c1 ushr 16) and 0xFF) - ((c2 ushr 16) and 0xFF))
        val dg = abs(((c1 ushr 8) and 0xFF) - ((c2 ushr 8) and 0xFF))
        val db = abs((c1 and 0xFF) - (c2 and 0xFF))
        return max(dr, max(dg, db))
    }
}
