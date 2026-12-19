package com.chessvision.analyzer.detector

import android.graphics.Rect
import android.util.Log
import com.chessvision.analyzer.data.ArrowBadgeMode
import com.chessvision.analyzer.data.ArrowBadgePlacement
import com.chessvision.analyzer.data.BoardDetectionResult
import com.chessvision.analyzer.data.BoardThemeConfig
import com.chessvision.analyzer.data.BoardThemePreset
import com.chessvision.analyzer.data.DetectedBoardPalette
import com.chessvision.analyzer.data.PieceType
import com.chessvision.analyzer.data.SearchArrow
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class BoardBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    fun toRect(): Rect = Rect(left, top, right, bottom)
}

data class BoardBoxDetection(
    val box: BoardBox,
    val confidence: Float,
    val validAlternatingCells: Int,
    val detectedPalette: DetectedBoardPalette? = null
)

data class BoardScanSnapshot(
    val grid: Array<Array<PieceType?>>, // [row 0..7][col 0..7] in screen order
    val highlightedCells: List<Pair<Int, Int>>,
    val validCheckerboardCells: Int,
    val missingTemplates: Boolean,
    val matchDiagSummary: String = ""
) {
    fun signature(): String {
        val sb = StringBuilder(64)
        for (r in 0..7) {
            for (c in 0..7) {
                sb.append(grid[r][c]?.fenChar ?: '.')
            }
        }
        return sb.toString()
    }
}

object ChessComBoardDetector {

    private const val EMPTY_BACKGROUND_THRESHOLD = 0.93f
    private const val HINT_DOT_MASK_RADIUS = 0.135f
    private const val STABILITY_PIXEL_TOL = 12
    private const val STABILITY_MAX_DIFF_RATIO = 0.015f

    // Warna highlight langkah Chess.com (kuning klasik & krem/peach Game Review)
    private val LAST_MOVE_LIGHT_HIGHLIGHTS = intArrayOf(
        0xFFF5F682.toInt(),
        0xFFF5E5A4.toInt(),
        0xFFF7DFB2.toInt(),
        0xFFF3D89A.toInt(),
        0xFFE9C98A.toInt(),
        0xFFEFE2A2.toInt()
    )
    private val LAST_MOVE_DARK_HIGHLIGHTS = intArrayOf(
        0xFFB9CA43.toInt(),
        0xFFB9C54B.toInt(),
        0xFFC8B968.toInt(),
        0xFFBCAE58.toInt(),
        0xFFD4B475.toInt()
    )

    // Warna highlight Game Review / Skak / Premove Chess.com (biru, hijau, oranye, merah)
    private val GAME_REVIEW_ACCENT_COLORS = intArrayOf(
        0xFF4B89DC.toInt(), // Brilliant / Great blue
        0xFF5C9ED6.toInt(),
        0xFF81B64C.toInt(), // Best green
        0xFF96BC4B.toInt(),
        0xFFE69F3E.toInt(), // Inaccuracy / Mistake orange
        0xFFE05A47.toInt(), // Blunder / Check red
        0xFFF27B6E.toInt(),
        0xFFC9493B.toInt()
    )

    // Warna solid panah PV 1-5 (harus cocok dengan ArrowPalette & ArrowOverlayView)
    private val ARROW_SOLID_PALETTE_RGB = intArrayOf(
        0xFF2ED5A7.toInt(),
        0xFF38BDF8.toInt(),
        0xFFFACC15.toInt(),
        0xFFFB923C.toInt(),
        0xFFC084FC.toInt()
    )

    data class BoardDetectionAttempt(
        val result: BoardDetectionResult?,
        val failureReason: String?
    )

    fun detectBoard(
        pixels: IntArray,
        width: Int,
        height: Int,
        theme: BoardThemeConfig
    ): BoardDetectionResult? {
        return detectBoardWithReason(pixels, width, height, theme).result
    }

    fun detectBoardWithReason(
        pixels: IntArray,
        width: Int,
        height: Int,
        theme: BoardThemeConfig
    ): BoardDetectionAttempt {
        if (width < 200 || height < 200 || pixels.size < width * height) {
            return BoardDetectionAttempt(
                result = null,
                failureReason = "Auto-detect gagal: ukuran frame tidak valid (${width}x${height})."
            )
        }
        val res = detectBoardBox(pixels, width, height, theme)
        if (res != null) {
            return BoardDetectionAttempt(
                result = BoardDetectionResult(
                    boardRect = res.box.toRect(),
                    confidence = res.confidence,
                    validAlternatingCells = res.validAlternatingCells,
                    detectedPalette = res.detectedPalette
                ),
                failureReason = null
            )
        }
        val reason = if (theme.preset == BoardThemePreset.AUTO) {
            "Auto-detect gagal: kisi 8×8 rasio 1:1 tidak ditemukan atau kontras 2 warna kurang. Pastikan papan tampil penuh atau pakai Kalibrasi Manual."
        } else {
            "Auto-detect gagal untuk preset ${theme.preset.label} maupun mode bebas tema. Coba ganti ke Otomatis atau pakai Kalibrasi Manual."
        }
        return BoardDetectionAttempt(null, reason)
    }

    /**
     * Memeriksa apakah frame hasil capture bersih masih mengandung residu warna solid
     * panah PV 1-5 di sepanjang koridor batang panah sebelumnya.
     * Toleransi ketat (±18) agar warna petak/highlight Chess.com tidak salah dianggap sisa panah.
     */
    fun hasDominantArrowPaletteResidue(
        pixels: IntArray,
        imgWidth: Int,
        imgHeight: Int,
        boardRect: Rect?,
        arrows: List<SearchArrow>,
        isFlipped: Boolean,
        colorTolerance: Int = 18
    ): Boolean {
        if (boardRect == null) return false
        return hasDominantArrowPaletteResidueBox(
            pixels = pixels,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            boardBox = BoardBox(boardRect.left, boardRect.top, boardRect.right, boardRect.bottom),
            arrows = arrows,
            isFlipped = isFlipped,
            colorTolerance = colorTolerance
        )
    }

    fun hasDominantArrowPaletteResidueBox(
        pixels: IntArray,
        imgWidth: Int,
        imgHeight: Int,
        boardBox: BoardBox,
        arrows: List<SearchArrow>,
        isFlipped: Boolean,
        colorTolerance: Int = 18
    ): Boolean {
        if (arrows.isEmpty() || imgWidth <= 0 || imgHeight <= 0) return false
        val bw = boardBox.width.toFloat()
        val bh = boardBox.height.toFloat()
        if (bw < 32f || bh < 32f) return false

        var sampled = 0
        var hits = 0
        for (arrow in arrows) {
            val fc = if (!isFlipped) arrow.fromFile else 7 - arrow.fromFile
            val fr = if (!isFlipped) 7 - arrow.fromRank else arrow.fromRank
            val tc = if (!isFlipped) arrow.toFile else 7 - arrow.toFile
            val tr = if (!isFlipped) 7 - arrow.toRank else arrow.toRank

            val x1 = boardBox.left + (fc + 0.5f) * (bw / 8f)
            val y1 = boardBox.top + (fr + 0.5f) * (bh / 8f)
            val x2 = boardBox.left + (tc + 0.5f) * (bw / 8f)
            val y2 = boardBox.top + (tr + 0.5f) * (bh / 8f)

            val dx = x2 - x1
            val dy = y2 - y1
            val len = sqrt(dx * dx + dy * dy).coerceAtLeast(1f)
            val nx = -dy / len
            val ny = dx / len
            val steps = 12
            for (s in 1 until steps) {
                val t = 0.14f + (0.72f * s) / steps
                val px = x1 + dx * t
                val py = y1 + dy * t
                for (off in intArrayOf(-2, 0, 2)) {
                    val sx = (px + nx * off).roundToInt()
                    val sy = (py + ny * off).roundToInt()
                    if (sx !in 0 until imgWidth || sy !in 0 until imgHeight) continue
                    val p = pixels[sy * imgWidth + sx]
                    sampled++
                    for (arrowColor in ARROW_SOLID_PALETTE_RGB) {
                        if (colorMatches(p, arrowColor, colorTolerance)) {
                            hits++
                            break
                        }
                    }
                }
            }
        }
        return sampled >= 4 && hits.toFloat() / sampled >= 0.18f
    }

    /**
     * Tahap 1: Auto-Detect Bounding Box Papan Chess.com (Bebas Tema + Preset Fallback):
     * - Mode Otomatis: proyeksi gradien/edge periodik 8x8 + clustering 2 warna dominan berselang-seling.
     * - Mode Preset/Kustom: coba histogram warna preset dulu; bila gagal, fallback ke auto bebas tema.
     */
    fun detectBoardBox(
        pixels: IntArray,
        width: Int,
        height: Int,
        theme: BoardThemeConfig
    ): BoardBoxDetection? {
        if (width < 200 || height < 200 || pixels.size < width * height) return null

        return if (theme.preset == BoardThemePreset.AUTO) {
            detectBoardBoxThemeAgnostic(pixels, width, height, theme)
                ?: detectBoardBoxByPresetColors(pixels, width, height, theme)
        } else {
            detectBoardBoxByPresetColors(pixels, width, height, theme)
                ?: detectBoardBoxThemeAgnostic(pixels, width, height, theme)
        }
    }

    private fun detectBoardBoxByPresetColors(
        pixels: IntArray,
        width: Int,
        height: Int,
        theme: BoardThemeConfig
    ): BoardBoxDetection? {
        if (width < 200 || height < 200 || pixels.size < width * height) return null

        val step = max(1, min(width, height) / 540)
        val tol = theme.colorTolerance

        val rowHits = IntArray(height)
        val colHits = IntArray(width)

        for (y in 0 until height step step) {
            val rowOffset = y * width
            for (x in 0 until width step step) {
                val p = pixels[rowOffset + x]
                if (isAnyBoardSquareColor(p, theme, tol)) {
                    rowHits[y]++
                    colHits[x]++
                }
            }
        }

        val maxRowHit = rowHits.maxOrNull() ?: 0
        val maxColHit = colHits.maxOrNull() ?: 0
        if (maxRowHit < 8 || maxColHit < 8) return null

        val minSpanPx = (min(width, height) * 0.35f).roundToInt()
        val rowThreshold = max(4, (maxRowHit * 0.22f).roundToInt())
        val colThreshold = max(4, (maxColHit * 0.22f).roundToInt())

        val yRuns = extractContiguousRuns(rowHits, step, rowThreshold, minSpanPx)
        val xRuns = extractContiguousRuns(colHits, step, colThreshold, minSpanPx)

        var bestResult: BoardBoxDetection? = null
        var bestScore = -1.0

        for ((y0, y1) in yRuns) {
            for ((x0, x1) in xRuns) {
                val rawBox = BoardBox(x0, y0, x1, y1)
                val ratio = rawBox.width.toFloat() / rawBox.height.coerceAtLeast(1)
                if (ratio !in 0.85f..1.15f) continue

                val refined = refineBoardEdges(pixels, width, height, rawBox, theme, tol)
                val rw = refined.width
                val rh = refined.height
                if (rw < minSpanPx || rh < minSpanPx) continue

                val finalRatio = rw.toFloat() / rh
                if (finalRatio !in 0.95f..1.05f) continue

                val validCells = validateCheckerboardBox(pixels, width, height, refined, theme)
                if (validCells >= 48) {
                    val area = rw.toDouble() * rh.toDouble()
                    val candidateScore = area * (validCells / 64.0)
                    if (candidateScore > bestScore) {
                        bestScore = candidateScore
                        bestResult = BoardBoxDetection(
                            box = refined,
                            confidence = validCells / 64f,
                            validAlternatingCells = validCells,
                            detectedPalette = DetectedBoardPalette(
                                lightColor = theme.lightSquareColor,
                                darkColor = theme.darkSquareColor,
                                source = if (theme.preset == BoardThemePreset.AUTO) "Green" else theme.preset.label
                            )
                        )
                    }
                }
            }
        }

        return bestResult
    }

    /**
     * Deteksi papan 8x8 bebas tema (Green, Brown, Blue, Purple, Gray, Slate, dll.):
     * 1. Proyeksi gradien/edge periodik (7 garis vertikal & 7 garis horizontal berspasi seragam)
     *    pada gambar downsample agar kebal terhadap eval bar kiri dan margin kanan.
     * 2. Refinement batas piksel penuh pada transisi kisi internal 8x8.
     * 3. Inferensi 2 cluster warna dominan berselang-seling dari perimeter 64 sel.
     */
    fun detectBoardBoxThemeAgnostic(
        pixels: IntArray,
        width: Int,
        height: Int,
        theme: BoardThemeConfig
    ): BoardBoxDetection? {
        if (width < 200 || height < 200 || pixels.size < width * height) return null

        val step = max(1, min(width, height) / 360)
        val dw = width / step
        val dh = height / step
        if (dw < 48 || dh < 48) return null

        val ds = IntArray(dw * dh)
        for (y in 0 until dh) {
            val srcOff = (y * step) * width
            val dstOff = y * dw
            for (x in 0 until dw) {
                ds[dstOff + x] = pixels[srcOff + x * step]
            }
        }

        // Prefix sum vertikal untuk edge vertikal tajam (mendeteksi 7 garis pembatas kolom a-h)
        val vPrefix = IntArray((dh + 1) * dw)
        val edgeThresh = 30
        for (y in 0 until dh) {
            val rowOff = y * dw
            val prevOff = y * dw
            val nextOff = (y + 1) * dw
            for (x in 0 until dw - 1) {
                val isEdge = if (manhattanRgbDiff(ds[rowOff + x], ds[rowOff + x + 1]) >= edgeThresh) 1 else 0
                vPrefix[nextOff + x] = vPrefix[prevOff + x] + isEdge
            }
        }

        fun max3(arr: IntArray, idx: Int): Int {
            var m = 0
            for (d in -1..1) {
                val i = idx + d
                if (i in arr.indices && arr[i] > m) m = arr[i]
            }
            return m
        }

        val minDim = min(dw, dh)
        val minSide = max(40, (minDim * 0.45f).toInt())
        val scaleStep = max(3, minDim / 56)

        // Jendela vertikal tumpang tindih agar papan di atas/tengah/bawah layar portrait tetap dominan
        val winHeight = min(dh, max(minSide, (dw * 1.05f).toInt()))
        val winStride = max(1, winHeight / 4)
        val winStarts = ArrayList<Int>()
        var ws = 0
        while (ws + winHeight < dh) {
            winStarts.add(ws)
            ws += winStride
        }
        winStarts.add(max(0, dh - winHeight))

        data class XCand(val left: Int, val side: Int, val score: Float)
        val xCandidates = ArrayList<XCand>()
        val colProfile = IntArray(dw)

        for (wy0 in winStarts) {
            val wy1 = min(dh, wy0 + winHeight)
            val p0 = wy0 * dw
            val p1 = wy1 * dw
            var maxCol = 0
            for (x in 0 until dw - 1) {
                val v = vPrefix[p1 + x] - vPrefix[p0 + x]
                colProfile[x] = v
                if (v > maxCol) maxCol = v
            }
            if (maxCol < (wy1 - wy0) / 8) continue

            var bestWin: XCand? = null
            val strongLineThresh = max(4, (maxCol * 0.35f).toInt())
            var side = dw
            while (side >= minSide) {
                if (side <= dh) {
                    val leftStep = if (dw - side <= 64) 1 else 2
                    var left = 0
                    while (left + side <= dw) {
                        var lineSum = 0
                        var strongLines = 0
                        for (k in 1..7) {
                            val gx = (left + (k * side) / 8f).roundToInt()
                            val v = max3(colProfile, gx)
                            lineSum += v
                            if (v >= strongLineThresh) strongLines++
                        }
                        if (strongLines >= 5) {
                            var midSum = 0
                            for (k in 0..7) {
                                val mx = (left + ((k + 0.5f) * side) / 8f).roundToInt()
                                if (mx in colProfile.indices) midSum += colProfile[mx]
                            }
                            val score = (lineSum - 0.65f * midSum) * (strongLines / 7f) * (1f + 0.15f * (side.toFloat() / dw))
                            if (bestWin == null || score > bestWin.score) {
                                bestWin = XCand(left, side, score)
                            }
                        }
                        left += leftStep
                    }
                }
                side -= scaleStep
            }

            val baseWin = bestWin
            if (baseWin != null && baseWin.score > 0f) {
                // Fine-tune X (left & side) di resolusi downsample step 1 dengan max3 agar pecahan cell/step tetap kena
                var refined: XCand = baseWin
                for (dsSide in -scaleStep..scaleStep) {
                    val s = baseWin.side + dsSide
                    if (s < minSide || s > minDim) continue
                    for (dl in -4..4) {
                        val l = baseWin.left + dl
                        if (l < 0 || l + s > dw) continue
                        var lineSum = 0
                        for (k in 1..7) {
                            val gx = (l + (k * s) / 8f).roundToInt().coerceIn(0, dw - 1)
                            lineSum += max3(colProfile, gx)
                        }
                        var midSum = 0
                        for (k in 0..7) {
                            val mx = (l + ((k + 0.5f) * s) / 8f).roundToInt().coerceIn(0, dw - 1)
                            midSum += colProfile[mx]
                        }
                        val sc = lineSum - 0.70f * midSum
                        if (sc > refined.score) refined = XCand(l, s, sc)
                    }
                }
                xCandidates.add(refined)
            }
        }

        // Deduplikasi kandidat (left, side) serupa, uji hingga 5 kandidat teratas
        val uniqueX = ArrayList<XCand>()
        for (c in xCandidates.sortedByDescending { it.score }) {
            if (uniqueX.none { abs(it.left - c.left) <= 5 && abs(it.side - c.side) <= 5 }) {
                uniqueX.add(c)
                if (uniqueX.size >= 5) break
            }
        }

        val rowProfile = IntArray(dh)
        var bestResult: BoardBoxDetection? = null
        var bestFinalScore = -1.0

        for (xc in uniqueX) {
            val s = xc.side
            val x0 = xc.left
            val x1 = min(dw, x0 + s)
            for (y in 0 until dh - 1) {
                val rOff = y * dw
                val nextOff = (y + 1) * dw
                var hits = 0
                var x = x0
                while (x < x1) {
                    if (manhattanRgbDiff(ds[rOff + x], ds[nextOff + x]) >= edgeThresh) hits++
                    x += 2
                }
                rowProfile[y] = hits
            }

            var bestTop = 0
            var bestYScore = Float.NEGATIVE_INFINITY
            val topLimit = max(0, dh - s)
            var top = 0
            while (top <= topLimit) {
                var lineSum = 0
                for (k in 1..7) {
                    val gy = (top + (k * s) / 8f).roundToInt()
                    lineSum += max3(rowProfile, gy)
                }
                var midSum = 0
                for (k in 0..7) {
                    val my = (top + ((k + 0.5f) * s) / 8f).roundToInt()
                    if (my in rowProfile.indices) midSum += rowProfile[my]
                }
                val outerSum = max3(rowProfile, top) + max3(rowProfile, min(dh - 1, top + s))
                val sc = lineSum + 0.30f * outerSum - 0.65f * midSum
                if (sc > bestYScore) {
                    bestYScore = sc
                    bestTop = top
                }
                top += 2
            }

            // Konversi kembali ke resolusi piksel penuh & rapatkan tepi
            val rawLeft = (x0 * step).coerceIn(0, width - 1)
            val rawTop = (bestTop * step).coerceIn(0, height - 1)
            val rawSide = (s * step).coerceAtMost(min(width - rawLeft, height - rawTop))
            val approx = BoardBox(rawLeft, rawTop, rawLeft + rawSide, rawTop + rawSide)
            val refinedBox = refineAutoBoardEdges(pixels, width, height, approx, searchRange = max(6, step * 2))

            val ratio = refinedBox.width.toFloat() / refinedBox.height.coerceAtLeast(1)
            if (ratio !in 0.95f..1.05f) continue

            val palette = inferPaletteFromBoardBox(pixels, width, height, refinedBox) ?: continue
            val evalTheme = theme.copy(
                preset = BoardThemePreset.AUTO,
                lightSquareColor = palette.lightColor,
                darkSquareColor = palette.darkColor
            )
            val validCells = validateCheckerboardBox(pixels, width, height, refinedBox, evalTheme)
            if (validCells < 48) continue

            val contrast = manhattanRgbDiff(palette.lightColor, palette.darkColor).toDouble() / 765.0
            val area = refinedBox.width.toDouble() * refinedBox.height.toDouble()
            val score = area * (validCells / 64.0) * (1.0 + contrast * 0.4)
            if (score > bestFinalScore) {
                bestFinalScore = score
                bestResult = BoardBoxDetection(
                    box = refinedBox,
                    confidence = validCells / 64f,
                    validAlternatingCells = validCells,
                    detectedPalette = palette
                )
            }
        }

        return bestResult
    }

    private fun refineAutoBoardEdges(
        pixels: IntArray,
        imgWidth: Int,
        imgHeight: Int,
        approx: BoardBox,
        searchRange: Int
    ): BoardBox {
        var best = approx
        var bestScore = measureTotalGridEdgeScore(pixels, imgWidth, imgHeight, approx)

        val lMin = max(0, approx.left - searchRange)
        val lMax = min(imgWidth - 80, approx.left + searchRange)
        val sMin = max(80, approx.width - searchRange)
        val sMax = min(min(imgWidth, imgHeight), approx.width + searchRange)

        // Refine horizontal (left & side) sekaligus agar grid 8x8 tidak meleset oleh pecahan downsample
        var s = sMin
        while (s <= sMax) {
            var l = lMin
            while (l <= lMax && l + s <= imgWidth) {
                val b = (best.top + s).coerceAtMost(imgHeight)
                val cand = BoardBox(l, best.top, l + s, b)
                if (cand.height >= 80) {
                    val sc = measureTotalGridEdgeScore(pixels, imgWidth, imgHeight, cand)
                    if (sc > bestScore) {
                        bestScore = sc
                        best = cand
                    }
                }
                l += 2
            }
            s += 2
        }

        val refinedSide = best.width
        val tMin = max(0, approx.top - searchRange)
        val tMax = min(imgHeight - refinedSide, approx.top + searchRange)
        for (t in tMin..tMax) {
            val cand = BoardBox(best.left, t, best.right, t + refinedSide)
            val sc = measureTotalGridEdgeScore(pixels, imgWidth, imgHeight, cand)
            if (sc > bestScore) {
                bestScore = sc
                best = cand
            }
        }
        // Fine-tune 1px sekitar (left, right)
        val flMin = max(0, best.left - 2)
        val flMax = min(imgWidth - 80, best.left + 2)
        val frMin = max(80, best.right - 2)
        val frMax = min(imgWidth, best.right + 2)
        for (l in flMin..flMax) {
            for (r in frMin..frMax) {
                val w = r - l
                if (w < 80 || best.top + w > imgHeight) continue
                val ratio = w.toFloat() / best.height.coerceAtLeast(1)
                if (ratio !in 0.95f..1.05f) continue
                val cand = BoardBox(l, best.top, r, best.top + w)
                val sc = measureTotalGridEdgeScore(pixels, imgWidth, imgHeight, cand)
                if (sc > bestScore) {
                    bestScore = sc
                    best = cand
                }
            }
        }
        return best
    }

    private fun measureTotalGridEdgeScore(
        pixels: IntArray,
        imgWidth: Int,
        imgHeight: Int,
        box: BoardBox
    ): Int {
        var score = 0
        val cellW = box.width / 8f
        val cellH = box.height / 8f

        // 7 garis vertikal internal di dekat tepi atas tiap baris (di luar kepala bidak)
        for (r in 0..7) {
            val y = (box.top + (r + 0.08f) * cellH).roundToInt().coerceIn(0, imgHeight - 1)
            val rowOff = y * imgWidth
            for (k in 1..7) {
                val bx = (box.left + k * cellW).roundToInt()
                val xl = (bx - 2).coerceIn(0, imgWidth - 1)
                val xr = (bx + 2).coerceIn(0, imgWidth - 1)
                if (manhattanRgbDiff(pixels[rowOff + xl], pixels[rowOff + xr]) >= 34) score++
            }
        }
        // 7 garis horizontal internal di dekat tepi kiri tiap kolom
        for (c in 0..7) {
            val x = (box.left + (c + 0.08f) * cellW).roundToInt().coerceIn(0, imgWidth - 1)
            for (k in 1..7) {
                val by = (box.top + k * cellH).roundToInt()
                val yt = (by - 2).coerceIn(0, imgHeight - 1)
                val yb = (by + 2).coerceIn(0, imgHeight - 1)
                if (manhattanRgbDiff(pixels[yt * imgWidth + x], pixels[yb * imgWidth + x]) >= 34) score++
            }
        }
        return score
    }

    /**
     * Mengelompokkan sampel warna perimeter 64 sel (menghindari bidak tengah & pojok koordinat)
     * menjadi 2 cluster dominan berselang-seling: lightColor dan darkColor.
     */
    internal fun inferPaletteFromBoardBox(
        pixels: IntArray,
        imgWidth: Int,
        imgHeight: Int,
        boardBox: BoardBox
    ): DetectedBoardPalette? {
        if (boardBox.left < 0 || boardBox.top < 0 ||
            boardBox.right > imgWidth || boardBox.bottom > imgHeight ||
            boardBox.width < 80 || boardBox.height < 80
        ) {
            return null
        }

        val cellW = boardBox.width / 8f
        val cellH = boardBox.height / 8f
        val evenSamples = ArrayList<Int>(256)
        val oddSamples = ArrayList<Int>(256)

        for (r in 0..7) {
            for (c in 0..7) {
                val isEven = (r + c) % 2 == 0
                val x0 = boardBox.left + c * cellW
                val y0 = boardBox.top + r * cellH
                val target = if (isEven) evenSamples else oddSamples

                val pts = arrayOf(
                    (x0 + cellW * 0.50f).roundToInt() to (y0 + cellH * 0.08f).roundToInt(),
                    (x0 + cellW * 0.50f).roundToInt() to (y0 + cellH * 0.92f).roundToInt(),
                    (x0 + cellW * 0.08f).roundToInt() to (y0 + cellH * 0.50f).roundToInt(),
                    (x0 + cellW * 0.92f).roundToInt() to (y0 + cellH * 0.50f).roundToInt(),
                    (x0 + cellW * 0.16f).roundToInt() to (y0 + cellH * 0.86f).roundToInt(),
                    (x0 + cellW * 0.86f).roundToInt() to (y0 + cellH * 0.42f).roundToInt(),
                    (x0 + cellW * 0.42f).roundToInt() to (y0 + cellH * 0.10f).roundToInt(),
                    (x0 + cellW * 0.12f).roundToInt() to (y0 + cellH * 0.40f).roundToInt()
                )
                for ((sx, sy) in pts) {
                    if (sx in 0 until imgWidth && sy in 0 until imgHeight) {
                        target.add(pixels[sy * imgWidth + sx])
                    }
                }
            }
        }

        val evenCluster = findDominantColorCluster(evenSamples, tol = 18) ?: return null
        val oddCluster = findDominantColorCluster(oddSamples, tol = 18) ?: return null
        if (evenCluster.count < 40 || oddCluster.count < 40) return null

        val lightColor = evenCluster.medianColor
        val darkColor = oddCluster.medianColor

        // Wajib memiliki kontras RGB yang cukup agar latar polos aplikasi tidak salah terdeteksi
        if (manhattanRgbDiff(lightColor, darkColor) < 48 || maxChannelDiff(lightColor, darkColor) < 22) {
            return null
        }
        // Pada papan Chess.com normal maupun flipped, pojok kiri atas (0,0) selalu petak terang
        if (TemplateExtractor.computeLuma(lightColor) <= TemplateExtractor.computeLuma(darkColor)) {
            return null
        }

        return DetectedBoardPalette(
            lightColor = lightColor,
            darkColor = darkColor,
            source = "Auto"
        )
    }

    private data class ColorClusterResult(val medianColor: Int, val count: Int)

    private fun findDominantColorCluster(samples: List<Int>, tol: Int): ColorClusterResult? {
        if (samples.isEmpty()) return null
        // Kuantisasi kasar ke bin 8-level per channel untuk mencari mode paling padat dengan cepat (O(n))
        val bins = HashMap<Int, MutableList<Int>>()
        for (p in samples) {
            val rBin = ((p ushr 16) and 0xFF) / 16
            val gBin = ((p ushr 8) and 0xFF) / 16
            val bBin = (p and 0xFF) / 16
            val key = (rBin shl 8) or (gBin shl 4) or bBin
            bins.getOrPut(key) { ArrayList() }.add(p)
        }
        val bestBin = bins.values.maxByOrNull { it.size } ?: return null
        val seed = bestBin[bestBin.size / 2]

        val rs = ArrayList<Int>(samples.size)
        val gs = ArrayList<Int>(samples.size)
        val bs = ArrayList<Int>(samples.size)
        for (p in samples) {
            if (colorMatches(p, seed, tol)) {
                rs.add((p ushr 16) and 0xFF)
                gs.add((p ushr 8) and 0xFF)
                bs.add(p and 0xFF)
            }
        }
        if (rs.isEmpty()) return null
        rs.sort(); gs.sort(); bs.sort()
        val mid = rs.size / 2
        val median = (0xFF shl 24) or (rs[mid] shl 16) or (gs[mid] shl 8) or bs[mid]
        return ColorClusterResult(median, rs.size)
    }

    private fun manhattanRgbDiff(c1: Int, c2: Int): Int {
        return abs(((c1 ushr 16) and 0xFF) - ((c2 ushr 16) and 0xFF)) +
            abs(((c1 ushr 8) and 0xFF) - ((c2 ushr 8) and 0xFF)) +
            abs((c1 and 0xFF) - (c2 and 0xFF))
    }

    private fun maxChannelDiff(c1: Int, c2: Int): Int {
        val dr = abs(((c1 ushr 16) and 0xFF) - ((c2 ushr 16) and 0xFF))
        val dg = abs(((c1 ushr 8) and 0xFF) - ((c2 ushr 8) and 0xFF))
        val db = abs((c1 and 0xFF) - (c2 and 0xFF))
        return max(dr, max(dg, db))
    }

    private fun extractContiguousRuns(
        hits: IntArray,
        step: Int,
        threshold: Int,
        minLengthPx: Int
    ): List<Pair<Int, Int>> {
        val runs = mutableListOf<Pair<Int, Int>>()
        var start = -1
        var gapCount = 0
        val maxBridgeSteps = 2

        var i = 0
        while (i < hits.size) {
            val active = hits[i] >= threshold
            if (active) {
                if (start == -1) start = i
                gapCount = 0
            } else if (start != -1) {
                gapCount++
                if (gapCount > maxBridgeSteps) {
                    val end = i - gapCount * step
                    if (end - start + 1 >= minLengthPx) {
                        runs.add(start to end)
                    }
                    start = -1
                    gapCount = 0
                }
            }
            i += step
        }

        if (start != -1) {
            val end = min(hits.size - 1, hits.size - 1 - gapCount * step)
            if (end - start + 1 >= minLengthPx) {
                runs.add(start to end)
            }
        }
        return runs
    }

    private fun refineBoardEdges(
        pixels: IntArray,
        width: Int,
        height: Int,
        approx: BoardBox,
        theme: BoardThemeConfig,
        tol: Int
    ): BoardBox {
        val searchMargin = max(8, approx.width / 28)

        fun rowMatchRatio(y: Int, x0: Int, x1: Int): Float {
            if (y !in 0 until height) return 0f
            var matches = 0
            var total = 0
            val offset = y * width
            val stride = max(1, (x1 - x0) / 48)
            var x = x0
            while (x < x1) {
                if (isAnyBoardOrHighlightColor(pixels[offset + x], theme, tol)) matches++
                total++
                x += stride
            }
            return if (total > 0) matches.toFloat() / total else 0f
        }

        fun colMatchRatio(x: Int, y0: Int, y1: Int): Float {
            if (x !in 0 until width) return 0f
            var matches = 0
            var total = 0
            val stride = max(1, (y1 - y0) / 48)
            var y = y0
            while (y < y1) {
                if (isAnyBoardOrHighlightColor(pixels[y * width + x], theme, tol)) matches++
                total++
                y += stride
            }
            return if (total > 0) matches.toFloat() / total else 0f
        }

        var top = approx.top
        for (y in max(0, approx.top - searchMargin)..min(height - 1, approx.top + searchMargin)) {
            if (rowMatchRatio(y, approx.left, approx.right) >= 0.24f) {
                top = y
                break
            }
        }

        var bottom = approx.bottom
        for (y in min(height - 1, approx.bottom + searchMargin) downTo max(0, approx.bottom - searchMargin)) {
            if (rowMatchRatio(y, approx.left, approx.right) >= 0.24f) {
                bottom = y + 1
                break
            }
        }

        var left = approx.left
        for (x in max(0, approx.left - searchMargin)..min(width - 1, approx.left + searchMargin)) {
            if (colMatchRatio(x, top, bottom) >= 0.24f) {
                left = x
                break
            }
        }

        var right = approx.right
        for (x in min(width - 1, approx.right + searchMargin) downTo max(0, approx.right - searchMargin)) {
            if (colMatchRatio(x, top, bottom) >= 0.24f) {
                right = x + 1
                break
            }
        }

        // Bila lebar/tinggi masih sedikit meleset (mis. tepi kanan kolom h mepet batas layar
        // atau border kiri eval bar menempel kolom a), rapatkan ke kisi 8x8 rasio 1:1
        val base = BoardBox(left, top, right, bottom)
        return snapEdgesToGrid(pixels, width, height, base, theme, tol)
    }

    private fun snapEdgesToGrid(
        pixels: IntArray,
        imgWidth: Int,
        imgHeight: Int,
        box: BoardBox,
        theme: BoardThemeConfig,
        tol: Int
    ): BoardBox {
        val h = box.height
        val w = box.width
        if (h < 80 || w < 80) return box
        if (abs(w - h) <= 2) return box

        // Uji kandidat persegi 1:1 di sekitar batas kiri/kanan dan atas/bawah
        val candidates = mutableListOf(box)
        if (w < h && box.right >= imgWidth - 4) {
            // Tepi kanan mepet batas layar -> cek perluasan kiri atau penyesuaian tinggi
            val side = min(imgWidth - max(0, box.right - h), h)
            candidates.add(BoardBox(max(0, box.right - side), box.top, box.right, box.top + side))
        }
        if (w > h) {
            // Jika eval bar di kiri atau border kanan ikut terjaring, uji snap width = h dari kanan dan dari kiri
            if (box.left + h <= imgWidth) {
                candidates.add(BoardBox(box.left, box.top, box.left + h, box.bottom))
            }
            if (box.right - h >= 0) {
                candidates.add(BoardBox(box.right - h, box.top, box.right, box.bottom))
            }
        }

        var best = box
        var bestScore = -1
        for (c in candidates) {
            if (c.left < 0 || c.top < 0 || c.right > imgWidth || c.bottom > imgHeight) continue
            val ratio = c.width.toFloat() / c.height.coerceAtLeast(1)
            if (ratio !in 0.95f..1.05f) continue
            val valid = validateCheckerboardBox(pixels, imgWidth, imgHeight, c, theme)
            val gridEdgeScore = measureInternalGridContrast(pixels, imgWidth, imgHeight, c)
            val total = valid * 100 + gridEdgeScore
            if (total > bestScore) {
                bestScore = total
                best = c
            }
        }
        return best
    }

    /**
     * Mengukur ketajaman transisi warna pada 7 garis pembatas kolom/baris internal (1/8..7/8)
     * di baris tengah (baris 2..5 yang umumnya kosong) untuk memastikan grid 8x8 tidak bergeser.
     */
    private fun measureInternalGridContrast(
        pixels: IntArray,
        imgWidth: Int,
        imgHeight: Int,
        box: BoardBox
    ): Int {
        var score = 0
        val cellW = box.width / 8f
        val cellH = box.height / 8f
        for (r in 2..5) {
            val y = (box.top + (r + 0.5f) * cellH).roundToInt().coerceIn(0, imgHeight - 1)
            val rowOff = y * imgWidth
            for (k in 1..7) {
                val bx = (box.left + k * cellW).roundToInt()
                val xl = (bx - 3).coerceIn(0, imgWidth - 1)
                val xr = (bx + 3).coerceIn(0, imgWidth - 1)
                val p1 = pixels[rowOff + xl]
                val p2 = pixels[rowOff + xr]
                val diff = abs(((p1 ushr 16) and 0xFF) - ((p2 ushr 16) and 0xFF)) +
                    abs(((p1 ushr 8) and 0xFF) - ((p2 ushr 8) and 0xFF)) +
                    abs((p1 and 0xFF) - (p2 and 0xFF))
                if (diff >= 60) score++
            }
        }
        return score
    }

    /**
     * Validasi pola papan catur 8x8 berselang-seling.
     * Mengenali petak highlight (krem/peach, kuning, biru, hijau, oranye, merah) sebagai
     * petak papan yang sah sehingga papan dengan langkah/skak/Game Review tetap terbaca 64/64.
     */
    fun validateCheckerboard(
        pixels: IntArray,
        imgWidth: Int,
        imgHeight: Int,
        boardRect: Rect,
        theme: BoardThemeConfig
    ): Int {
        return validateCheckerboardBox(
            pixels = pixels,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            boardBox = BoardBox(boardRect.left, boardRect.top, boardRect.right, boardRect.bottom),
            theme = theme
        )
    }

    fun validateCheckerboardBox(
        pixels: IntArray,
        imgWidth: Int,
        imgHeight: Int,
        boardBox: BoardBox,
        theme: BoardThemeConfig
    ): Int {
        if (boardBox.left < 0 || boardBox.top < 0 ||
            boardBox.right > imgWidth || boardBox.bottom > imgHeight ||
            boardBox.width < 80 || boardBox.height < 80
        ) {
            return 0
        }

        val cellW = boardBox.width / 8f
        val cellH = boardBox.height / 8f
        val tol = theme.colorTolerance + 6
        var validCount = 0
        var baseLightHits = 0
        var baseDarkHits = 0
        var outlierHighlightCells = 0
        val cellSamples = IntArray(8)

        for (r in 0..7) {
            for (c in 0..7) {
                val expectLight = (r + c) % 2 == 0
                val x0 = boardBox.left + c * cellW
                val y0 = boardBox.top + r * cellH

                // 8 titik perimeter petak (menghindari bidak di tengah, label a-h/1-8, dan ikon pojok kanan atas)
                val samplePoints = arrayOf(
                    (x0 + cellW * 0.50f).roundToInt() to (y0 + cellH * 0.10f).roundToInt(),
                    (x0 + cellW * 0.50f).roundToInt() to (y0 + cellH * 0.90f).roundToInt(),
                    (x0 + cellW * 0.10f).roundToInt() to (y0 + cellH * 0.50f).roundToInt(),
                    (x0 + cellW * 0.90f).roundToInt() to (y0 + cellH * 0.50f).roundToInt(),
                    (x0 + cellW * 0.16f).roundToInt() to (y0 + cellH * 0.84f).roundToInt(),
                    (x0 + cellW * 0.84f).roundToInt() to (y0 + cellH * 0.40f).roundToInt(),
                    (x0 + cellW * 0.40f).roundToInt() to (y0 + cellH * 0.12f).roundToInt(),
                    (x0 + cellW * 0.14f).roundToInt() to (y0 + cellH * 0.38f).roundToInt()
                )

                var parityMatches = 0
                var highlightMatches = 0
                var sampledCount = 0

                for ((sx, sy) in samplePoints) {
                    if (sx in 0 until imgWidth && sy in 0 until imgHeight) {
                        val p = pixels[sy * imgWidth + sx]
                        cellSamples[sampledCount++] = p
                        val matchParity = if (expectLight) {
                            colorMatches(p, theme.lightSquareColor, tol) ||
                                isLightMoveHighlightColor(p, theme, tol)
                        } else {
                            colorMatches(p, theme.darkSquareColor, tol) ||
                                isDarkMoveHighlightColor(p, theme, tol)
                        }
                        if (matchParity) {
                            parityMatches++
                        } else if (isChessComHighlightColor(p, theme, tol)) {
                            highlightMatches++
                        }
                    }
                }

                if (parityMatches >= 3) {
                    validCount++
                    if (expectLight) baseLightHits++ else baseDarkHits++
                } else if (highlightMatches >= 3 || (parityMatches + highlightMatches) >= 4) {
                    // Petak valid yang sedang tersorot (highlight langkah / Game Review / skak / premove)
                    validCount++
                } else if (sampledCount >= 6) {
                    // Toleransi warna highlight bebas tema (mis. skak merah / premove biru) bila tepi petak seragam
                    val ref = cellSamples[sampledCount / 2]
                    var uniformHits = 0
                    for (i in 0 until sampledCount) {
                        if (colorMatches(cellSamples[i], ref, 16)) uniformHits++
                    }
                    if (uniformHits >= 6) outlierHighlightCells++
                }
            }
        }

        // Pastikan papan memang memiliki pola selang-seling terang-gelap yang dominan
        if (baseLightHits < 20 || baseDarkHits < 20) return 0
        val bonusOutliers = if (baseLightHits >= 24 && baseDarkHits >= 24) min(outlierHighlightCells, 6) else 0
        return validCount + bonusOutliers
    }

    /**
     * Filter Anti-Animasi: ambil signature grid ringan dari ROI papan dan bandingkan 2 frame.
     */
    fun captureBoardRoiSample(
        pixels: IntArray,
        imgWidth: Int,
        boardRect: Rect,
        gridSamples: Int = 80
    ): IntArray {
        val out = IntArray(gridSamples * gridSamples)
        return captureBoardRoiSampleInto(pixels, imgWidth, boardRect, gridSamples, out)
    }

    fun captureBoardRoiSampleInto(
        pixels: IntArray,
        imgWidth: Int,
        boardRect: Rect,
        gridSamples: Int,
        dest: IntArray?
    ): IntArray {
        val needed = gridSamples * gridSamples
        val out = if (dest != null && dest.size == needed) dest else IntArray(needed)
        val bw = max(1, boardRect.width())
        val bh = max(1, boardRect.height())
        val maxY = max(0, (pixels.size / imgWidth) - 1)
        for (gy in 0 until gridSamples) {
            val y = (boardRect.top + (gy + 0.5f) * bh / gridSamples).toInt().coerceIn(0, maxY)
            val rowOff = y * imgWidth
            for (gx in 0 until gridSamples) {
                val x = (boardRect.left + (gx + 0.5f) * bw / gridSamples).toInt().coerceIn(0, imgWidth - 1)
                out[gy * gridSamples + gx] = pixels[rowOff + x]
            }
        }
        return out
    }

    fun areFramesStable(sampleA: IntArray, sampleB: IntArray): Boolean {
        if (sampleA.size != sampleB.size || sampleA.isEmpty()) return false
        var changed = 0
        for (i in sampleA.indices) {
            if (!colorMatches(sampleA[i], sampleB[i], STABILITY_PIXEL_TOL)) {
                changed++
            }
        }
        val diffRatio = changed.toFloat() / sampleA.size
        return diffRatio <= STABILITY_MAX_DIFF_RATIO
    }

    /**
     * Tahap 3: Klasifikasi 64 kotak (tahan titik hint legal move, label koordinat,
     * highlight krem/peach/kuning, serta ikon bulat Game Review di pojok kanan atas).
     */
    fun classifyBoard(
        pixels: IntArray,
        imgWidth: Int,
        imgHeight: Int,
        boardRect: Rect,
        theme: BoardThemeConfig,
        templateStore: TemplateProvider
    ): BoardScanSnapshot {
        return classifyBoardBox(
            pixels = pixels,
            imgWidth = imgWidth,
            imgHeight = imgHeight,
            boardBox = BoardBox(boardRect.left, boardRect.top, boardRect.right, boardRect.bottom),
            theme = theme,
            templateStore = templateStore
        )
    }

    fun classifyBoardBox(
        pixels: IntArray,
        imgWidth: Int,
        imgHeight: Int,
        boardBox: BoardBox,
        theme: BoardThemeConfig,
        templateStore: TemplateProvider
    ): BoardScanSnapshot {
        val grid = Array(8) { arrayOfNulls<PieceType>(8) }
        val highlighted = mutableListOf<Pair<Int, Int>>()
        val diagNotes = mutableListOf<String>()
        val validCheckerboard = validateCheckerboardBox(pixels, imgWidth, imgHeight, boardBox, theme)
        val templatesReady = templateStore.isReady()

        val cellW = boardBox.width / 8f
        val cellH = boardBox.height / 8f
        val bgTol = theme.colorTolerance + 6

        for (row in 0..7) {
            for (col in 0..7) {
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

                val isLightParity = (row + col) % 2 == 0
                val normalColor = if (isLightParity) theme.lightSquareColor else theme.darkSquareColor
                // Per-Square Background Removal: sampel warna latar aktual langsung dari 4 sisi tepi sel
                val localBg = TemplateExtractor.estimateLocalSquareBackground(cellPixels, w, h, row, col)
                val localBgLuma = TemplateExtractor.computeLuma(localBg)
                val localBgChroma = TemplateExtractor.computeChroma(localBg)
                val emptyTol = when {
                    localBgLuma > 180f -> min(18, theme.colorTolerance)
                    localBgLuma < 135f && localBgChroma <= 24 -> min(16, theme.colorTolerance)
                    else -> theme.colorTolerance + 4
                }

                // Hindari false highlight pada tema Brown (#F0D9B5): hanya highlight jika localBg berbeda nyata dari normalColor
                val localDiffersFromNormal = !colorMatches(localBg, normalColor, bgTol)
                var coreSamples = 0
                var coreBgMatches = 0
                var lastMoveHighlightMatches = 0

                for (y in 0 until h) {
                    val ny = y.toFloat() / h
                    if (ny < 0.09f || ny > 0.91f) continue
                    for (x in 0 until w) {
                        val nx = x.toFloat() / w
                        if (nx < 0.09f || nx > 0.91f) continue

                        // Abaikan pojok koordinat a-h & 1-8
                        if (col == 0 && nx < 0.28f && ny < 0.30f) continue
                        if (row == 7 && nx > 0.72f && ny > 0.70f) continue
                        // Abaikan pojok kanan atas (~24%) tempat ikon bulat Game Review (buku/bintang/blunder)
                        if (nx > 0.76f && ny < 0.28f) continue

                        val p = cellPixels[y * w + x]
                        val matchLocalBg = colorMatches(p, localBg, emptyTol)
                        if (localDiffersFromNormal && matchLocalBg) {
                            lastMoveHighlightMatches++
                        }

                        // Abaikan titik hint langkah legal tepat di tengah petak saat cek kekosongan
                        val dx = nx - 0.5f
                        val dy = ny - 0.5f
                        if (dx * dx + dy * dy <= HINT_DOT_MASK_RADIUS * HINT_DOT_MASK_RADIUS) continue

                        coreSamples++
                        if (matchLocalBg) {
                            coreBgMatches++
                        }
                    }
                }

                if (localDiffersFromNormal && coreSamples > 0 &&
                    (isLastMoveHighlightColor(localBg, theme, isLightParity, bgTol) ||
                        maxChannelDiff(localBg, normalColor) >= theme.colorTolerance + 12) &&
                    lastMoveHighlightMatches.toFloat() / coreSamples >= 0.18f
                ) {
                    highlighted.add(row to col)
                }

                val bgRatio = if (coreSamples > 0) coreBgMatches.toFloat() / coreSamples else 1f
                if (bgRatio >= EMPTY_BACKGROUND_THRESHOLD) {
                    grid[row][col] = null
                    continue
                }

                if (!templatesReady) {
                    grid[row][col] = null
                    continue
                }

                val detail = classifyOccupiedCellDetailed(
                    cellPixels = cellPixels,
                    w = w,
                    h = h,
                    row = row,
                    col = col,
                    isLightParity = isLightParity,
                    theme = theme,
                    templateStore = templateStore
                )
                grid[row][col] = detail?.piece
                if (detail != null && (detail.piece == PieceType.WP || detail.piece == PieceType.WR || detail.secondPiece == PieceType.WP || detail.secondPiece == PieceType.WR || (detail.bestScore - detail.secondScore) < 0.12f)) {
                    val sqName = "${'a' + col}${8 - row}"
                    val entry = "$sqName:${detail.piece?.code}(${String.format("%.2f", detail.bestScore)})>${detail.secondPiece?.code ?: "-"}(${String.format("%.2f", detail.secondScore)})"
                    if (diagNotes.size < 4) diagNotes.add(entry)
                    runCatching {
                        Log.d(
                            "ChessVisionDiag",
                            "$entry rawIoU=${String.format("%.2f", detail.bestRawIoU)} normIoU=${String.format("%.2f", detail.bestNormIoU)} area=${String.format("%.2f", detail.cellArea)} topW=${String.format("%.2f", detail.cellTopW)}"
                        )
                    }
                }
            }
        }

        return BoardScanSnapshot(
            grid = grid,
            highlightedCells = highlighted,
            validCheckerboardCells = validCheckerboard,
            missingTemplates = !templatesReady,
            matchDiagSummary = diagNotes.joinToString(" • ")
        )
    }

    internal data class CellMatchDetail(
        val piece: PieceType?,
        val bestScore: Float,
        val secondPiece: PieceType?,
        val secondScore: Float,
        val bestRawIoU: Float,
        val bestNormIoU: Float,
        val cellArea: Float,
        val cellTopW: Float
    )

    internal fun classifyOccupiedCellDetailed(
        cellPixels: IntArray,
        w: Int,
        h: Int,
        row: Int,
        col: Int,
        isLightParity: Boolean,
        theme: BoardThemeConfig,
        templateStore: TemplateProvider
    ): CellMatchDetail? {
        // Sampel warna latar aktual langsung dari 4 sisi tepi dalam sel (bebas tema & highlight)
        val bgColor = TemplateExtractor.estimateLocalSquareBackground(cellPixels, w, h, row, col)
        val bgLuma = TemplateExtractor.computeLuma(bgColor)
        val bgChroma = TemplateExtractor.computeChroma(bgColor)
        val isNeutralDarkBg = bgLuma < 135f && bgChroma <= 24
        val floodTol = TemplateExtractor.computeSafeFloodTolerance(bgColor, theme.colorTolerance)
        val residualTol = if (bgLuma > 180f || isNeutralDarkBg) {
            min(14, theme.colorTolerance)
        } else {
            min(16, theme.colorTolerance)
        }
        val isBg = TemplateExtractor.floodFillBackground(cellPixels, w, h, bgColor, floodTol)

        val tSize = PieceTemplateStore.TEMPLATE_SIZE
        val total = tSize * tSize
        val cellMask = FloatArray(total)
        val cellLuma01 = FloatArray(total)
        val cellRgb = IntArray(total)
        var fgCount = 0

        for (ty in 0 until tSize) {
            val sy = ((ty + 0.5f) * h / tSize).toInt().coerceIn(0, h - 1)
            val ny = sy.toFloat() / h
            for (tx in 0 until tSize) {
                val sx = ((tx + 0.5f) * w / tSize).toInt().coerceIn(0, w - 1)
                val nx = sx.toFloat() / w
                val srcIdx = sy * w + sx
                val dstIdx = ty * tSize + tx

                val inRankCoord = col == 0 && nx < 0.28f && ny < 0.30f
                val inFileCoord = row == 7 && nx > 0.72f && ny > 0.70f
                // Tightened top-right mask agar ujung kanan mahkota Benteng (wr) tidak terpotong
                val inReviewBadge = nx > 0.76f && ny < 0.28f
                val inBorder = nx < 0.05f || nx > 0.95f || ny < 0.05f || ny > 0.95f

                // CATATAN: center-dot mask sengaja TIDAK dipakai di sini agar piksel inti bidak tetap utuh
                if (!isBg[srcIdx] && !inRankCoord && !inFileCoord && !inReviewBadge && !inBorder) {
                    val p = cellPixels[srcIdx]
                    val r = (p ushr 16) and 0xFF
                    val g = (p ushr 8) and 0xFF
                    val b = p and 0xFF
                    val chroma = max(r, max(g, b)) - min(r, min(g, b))
                    val luma = 0.299f * r + 0.587f * g + 0.114f * b
                    val isPureWhiteInterior = r > 224 && g > 224 && b > 220 && chroma <= 20
                    // Lindungi sisi dalam bidak hitam netral pada papan abu-abu/gelap
                    val isNeutralDarkInterior = bgLuma > 92f && luma <= 88f && chroma <= 24
                    // Hanya buang sisa warna latar AKTUAL petak ini (jangan cross-check lightSquare di petak gelap!)
                    val isResidualBg = !isPureWhiteInterior && !isNeutralDarkInterior &&
                        colorMatches(p, bgColor, residualTol)
                    if (!isResidualBg) {
                        val y01 = luma / 255f
                        cellMask[dstIdx] = 1f
                        cellLuma01[dstIdx] = y01
                        cellRgb[dstIdx] = p
                        fgCount++
                    }
                }
            }
        }

        if (fgCount < 25) return null

        // Buang komponen terpisah kecil di pojok (ikon Game Review / sisa huruf koordinat)
        // tanpa memotong bagian mahkota Benteng yang terhubung ke badan utama bidak.
        fgCount = removeCornerDisconnectedBlobs(cellMask, cellLuma01, cellRgb, tSize)
        if (fgCount < 25) return null

        val isWhitePiece = classifySideFromErodedCore(cellMask, cellLuma01, cellRgb, tSize, templateStore)
        val cellShape = PieceTemplateStore.computeNormalizedShapeFeatures(cellMask, cellLuma01, tSize)

        val candidates = templateStore.getTemplatesForSide(isWhitePiece)
        var bestPiece: PieceType? = null
        var bestScore = Float.NEGATIVE_INFINITY
        var bestRawIoU = 0f
        var bestNormIoU = 0f
        var secondPiece: PieceType? = null
        var secondScore = Float.NEGATIVE_INFINITY

        for (tmpl in candidates) {
            val scoreResult = computeShapeMatchScore(cellShape, tmpl.shape)
            val score = scoreResult.totalScore
            if (score > bestScore) {
                secondPiece = bestPiece
                secondScore = bestScore
                bestPiece = tmpl.pieceType
                bestScore = score
                bestRawIoU = scoreResult.rawIoU
                bestNormIoU = scoreResult.normIoU
            } else if (score > secondScore) {
                secondPiece = tmpl.pieceType
                secondScore = score
            }
        }

        return CellMatchDetail(
            piece = if (bestScore >= 0.05f) bestPiece else null,
            bestScore = bestScore,
            secondPiece = secondPiece,
            secondScore = secondScore,
            bestRawIoU = bestRawIoU,
            bestNormIoU = bestNormIoU,
            cellArea = cellShape.fgAreaRatio,
            cellTopW = cellShape.topWidthRatio
        )
    }

    /**
     * Menghapus komponen foreground terputus yang kecil di area pojok (ikon Game Review
     * atau sisa label koordinat) sehingga bounding box bidak tetap presisi tanpa memotong
     * bagian mahkota Benteng yang terhubung ke badan utama.
     */
    private fun removeCornerDisconnectedBlobs(
        mask: FloatArray,
        luma01: FloatArray,
        rgb: IntArray,
        size: Int
    ): Int {
        val total = size * size
        val compId = IntArray(total) { -1 }
        val compSizes = ArrayList<Int>()
        val compSumX = ArrayList<Float>()
        val compSumY = ArrayList<Float>()
        val queue = IntArray(total)

        var nextId = 0
        for (i in 0 until total) {
            if (mask[i] <= 0.35f || compId[i] != -1) continue
            var head = 0
            var tail = 0
            queue[tail++] = i
            compId[i] = nextId
            var count = 0
            var sumX = 0f
            var sumY = 0f

            while (head < tail) {
                val cur = queue[head++]
                val cx = cur % size
                val cy = cur / size
                count++
                sumX += cx.toFloat() / size
                sumY += cy.toFloat() / size

                if (cx > 0 && mask[cur - 1] > 0.35f && compId[cur - 1] == -1) {
                    compId[cur - 1] = nextId; queue[tail++] = cur - 1
                }
                if (cx + 1 < size && mask[cur + 1] > 0.35f && compId[cur + 1] == -1) {
                    compId[cur + 1] = nextId; queue[tail++] = cur + 1
                }
                if (cy > 0 && mask[cur - size] > 0.35f && compId[cur - size] == -1) {
                    compId[cur - size] = nextId; queue[tail++] = cur - size
                }
                if (cy + 1 < size && mask[cur + size] > 0.35f && compId[cur + size] == -1) {
                    compId[cur + size] = nextId; queue[tail++] = cur + size
                }
            }

            compSizes.add(count)
            compSumX.add(sumX)
            compSumY.add(sumY)
            nextId++
        }

        if (nextId <= 1) return if (nextId == 1) compSizes[0] else 0

        var maxSize = 0
        for (s in compSizes) if (s > maxSize) maxSize = s

        val drop = BooleanArray(nextId)
        for (id in 0 until nextId) {
            val s = compSizes[id]
            if (s == maxSize) continue
            val cx = compSumX[id] / s
            val cy = compSumY[id] / s
            val inTopRightBadge = cx > 0.65f && cy < 0.36f
            val inTopLeftCoord = cx < 0.32f && cy < 0.34f
            val inBottomRightCoord = cx > 0.68f && cy > 0.66f
            val isTinyNoise = s < max(8, (maxSize * 0.08f).toInt())
            if (inTopRightBadge || inTopLeftCoord || inBottomRightCoord || isTinyNoise) {
                drop[id] = true
            }
        }

        var remaining = 0
        for (i in 0 until total) {
            val id = compId[i]
            if (id >= 0 && drop[id]) {
                mask[i] = 0f
                luma01[i] = 0f
                rgb[i] = 0
            } else if (mask[i] > 0.35f) {
                remaining++
            }
        }
        return remaining
    }

    internal data class MatchScoreBreakdown(
        val totalScore: Float,
        val rawIoU: Float,
        val normIoU: Float,
        val normNcc: Float
    )

    /**
     * Skor pencocokan simetris antara bidak kandidat dan template sewarna:
     * menggabungkan raw IoU (skala absolut), bbox-normalized 32x32 IoU (tahan geser),
     * normalized NCC interior, penalti FP + FN, selisih area/lebar/tinggi, serta
     * profil 4 pita kepadatan & lebar puncak (memisahkan pion bulat sempit vs benteng datar lebar).
     */
    internal fun computeShapeMatchScore(
        cell: NormalizedShapeFeatures,
        tmpl: NormalizedShapeFeatures
    ): MatchScoreBreakdown {
        var rawInter = 0f
        var rawUnion = 0f
        var fp = 0f
        var fn = 0f

        for (i in cell.mask48.indices) {
            val c = cell.mask48[i]
            val t = tmpl.mask48[i]
            rawInter += min(c, t)
            rawUnion += max(c, t)
            if (c > t) fp += (c - t) else fn += (t - c)
        }
        val rawIoU = if (rawUnion > 1e-4f) rawInter / rawUnion else 0f
        val symMismatch = if (rawUnion > 1e-4f) (fp + fn) / (rawUnion + rawInter).coerceAtLeast(1e-4f) else 1f

        var normInter = 0f
        var normUnion = 0f
        var normNcc = 0f
        for (i in cell.normMask32.indices) {
            val c = cell.normMask32[i]
            val t = tmpl.normMask32[i]
            normInter += min(c, t)
            normUnion += max(c, t)
            normNcc += cell.normGray32[i] * tmpl.normGray32[i]
        }
        val normIoU = if (normUnion > 1e-4f) normInter / normUnion else 0f

        val sizePenalty = abs(cell.fgAreaRatio - tmpl.fgAreaRatio) * 1.40f +
            abs(cell.bboxHeightRatio - tmpl.bboxHeightRatio) * 0.90f +
            abs(cell.bboxWidthRatio - tmpl.bboxWidthRatio) * 0.70f

        var bandDiff = 0f
        for (b in 0..3) {
            bandDiff += abs(cell.bandDensities[b] - tmpl.bandDensities[b])
        }
        val topWidthDiff = abs(cell.topWidthRatio - tmpl.topWidthRatio)
        val profilePenalty = bandDiff * 0.25f + topWidthDiff * 0.55f

        val total = (0.35f * rawIoU) +
            (0.35f * normIoU) +
            (0.18f * normNcc.coerceIn(-1f, 1f)) -
            (0.25f * symMismatch) -
            sizePenalty -
            profilePenalty

        return MatchScoreBreakdown(
            totalScore = total,
            rawIoU = rawIoU,
            normIoU = normIoU,
            normNcc = normNcc
        )
    }

    internal fun classifySideFromErodedCore(
        cellMask: FloatArray,
        cellLuma01: FloatArray,
        cellRgb: IntArray,
        tSize: Int,
        templateStore: TemplateProvider
    ): Boolean {
        val coreMask = PieceTemplateStore.getErodedCoreMask(cellMask, tSize)
        val coreStats = PieceTemplateStore.computeErodedCoreStats(cellMask, cellLuma01, tSize)

        var whiteHits = 0
        var blackHits = 0
        var totalCore = 0
        val rVals = ArrayList<Int>(256)
        val gVals = ArrayList<Int>(256)
        val bVals = ArrayList<Int>(256)

        for (i in coreMask.indices) {
            if (!coreMask[i]) continue
            totalCore++
            val p = cellRgb[i]
            val r = (p ushr 16) and 0xFF
            val g = (p ushr 8) and 0xFF
            val b = p and 0xFF
            rVals.add(r)
            gVals.add(g)
            bVals.add(b)

            val luma = cellLuma01[i] * 255f
            val chroma = max(r, max(g, b)) - min(r, min(g, b))
            if (luma >= 180f && chroma <= 32) whiteHits++
            if (luma <= 115f && chroma <= 36) blackHits++
        }

        if (totalCore > 0) {
            val whiteRatio = whiteHits.toFloat() / totalCore
            val blackRatio = blackHits.toFloat() / totalCore
            if (whiteRatio - blackRatio >= 0.15f) return true
            if (blackRatio - whiteRatio >= 0.15f) return false
        }

        // Bandingkan jarak RGB median inti terhadap warna isi bidak Putih Neo (~246,246,242) vs Hitam Neo (~72,70,68)
        val medR = if (rVals.isNotEmpty()) rVals.sorted()[rVals.size / 2].toFloat() else coreStats.medianLuma
        val medG = if (gVals.isNotEmpty()) gVals.sorted()[gVals.size / 2].toFloat() else coreStats.medianLuma
        val medB = if (bVals.isNotEmpty()) bVals.sorted()[bVals.size / 2].toFloat() else coreStats.medianLuma

        val drW = medR - 246f
        val dgW = medG - 246f
        val dbW = medB - 242f
        val distRgbWhiteSq = drW * drW + dgW * dgW + dbW * dbW

        val drB = medR - 72f
        val dgB = medG - 70f
        val dbB = medB - 68f
        val distRgbBlackSq = drB * drB + dgB * dgB + dbB * dbB

        val whiteRef = templateStore.getSideCoreLumaReference(true).coerceIn(185f, 250f)
        val blackRef = templateStore.getSideCoreLumaReference(false).coerceIn(35f, 110f)
        val coreLuma = (coreStats.medianLuma + coreStats.trimmedMeanLuma) * 0.5f

        return distRgbWhiteSq < distRgbBlackSq && coreLuma >= (whiteRef + blackRef) * 0.5f
    }

    fun isAnyBoardSquareColor(pixel: Int, theme: BoardThemeConfig, tolerance: Int): Boolean {
        return colorMatches(pixel, theme.lightSquareColor, tolerance) ||
            colorMatches(pixel, theme.darkSquareColor, tolerance) ||
            isLightMoveHighlightColor(pixel, theme, tolerance) ||
            isDarkMoveHighlightColor(pixel, theme, tolerance)
    }

    fun isAnyBoardOrHighlightColor(pixel: Int, theme: BoardThemeConfig, tolerance: Int): Boolean {
        return isAnyBoardSquareColor(pixel, theme, tolerance) ||
            isChessComHighlightColor(pixel, theme, tolerance)
    }

    fun isLightMoveHighlightColor(pixel: Int, theme: BoardThemeConfig, tolerance: Int): Boolean {
        if (colorMatches(pixel, theme.highlightLightColor, tolerance)) return true
        for (c in LAST_MOVE_LIGHT_HIGHLIGHTS) {
            if (colorMatches(pixel, c, tolerance)) return true
        }
        return isWarmCreamOrPeachHighlight(pixel)
    }

    fun isDarkMoveHighlightColor(pixel: Int, theme: BoardThemeConfig, tolerance: Int): Boolean {
        if (colorMatches(pixel, theme.highlightDarkColor, tolerance)) return true
        for (c in LAST_MOVE_DARK_HIGHLIGHTS) {
            if (colorMatches(pixel, c, tolerance)) return true
        }
        return false
    }

    fun isLastMoveHighlightColor(
        pixel: Int,
        theme: BoardThemeConfig,
        isLightParity: Boolean,
        tolerance: Int
    ): Boolean {
        return if (isLightParity) {
            isLightMoveHighlightColor(pixel, theme, tolerance) || isDarkMoveHighlightColor(pixel, theme, tolerance)
        } else {
            isDarkMoveHighlightColor(pixel, theme, tolerance) || isLightMoveHighlightColor(pixel, theme, tolerance)
        }
    }

    fun isChessComHighlightColor(pixel: Int, theme: BoardThemeConfig, tolerance: Int): Boolean {
        if (isLightMoveHighlightColor(pixel, theme, tolerance) ||
            isDarkMoveHighlightColor(pixel, theme, tolerance)
        ) {
            return true
        }
        for (c in GAME_REVIEW_ACCENT_COLORS) {
            if (colorMatches(pixel, c, tolerance + 4)) return true
        }
        return false
    }

    /**
     * Mengenali highlight krem/peach hangat khas Chess.com (mis. setelah langkah Game Review)
     * tanpa tertukar dengan putih bersih (#FFFFFF) atau abu-abu netral pada eval bar.
     */
    private fun isWarmCreamOrPeachHighlight(pixel: Int): Boolean {
        val r = (pixel ushr 16) and 0xFF
        val g = (pixel ushr 8) and 0xFF
        val b = pixel and 0xFF
        return r in 195..252 &&
            g in 165..245 &&
            b in 90..195 &&
            (r - b) >= 32 &&
            r >= g - 10 &&
            g >= b + 14
    }

    fun colorMatches(c1: Int, c2: Int, tolerance: Int): Boolean {
        val dr = abs(((c1 ushr 16) and 0xFF) - ((c2 ushr 16) and 0xFF))
        if (dr > tolerance) return false
        val dg = abs(((c1 ushr 8) and 0xFF) - ((c2 ushr 8) and 0xFF))
        if (dg > tolerance) return false
        val db = abs((c1 and 0xFF) - (c2 and 0xFF))
        return db <= tolerance
    }

    /**
     * Hasil diff berbasis 64 petak inti (di luar mask panah + glow + badge dan pojok koordinat).
     */
    data class PerSquareDiffResult(
        val changedSquareCount: Int,
        val maxSquareDiffRatio: Float,
        val shouldTriggerRecapture: Boolean
    )

    /**
     * Diff berbasis petak (Per-Square Significant Diff):
     * - Tidak terpicu oleh noise kecil, gelembung chat, atau glow tipis panah.
     * - Memicu recapture hanya bila >= 1 petak berubah kuat (>= 25%) atau >= 2 petak berubah (>= 15%).
     */
    fun computePerSquareMaskedDiff(
        sampleA: IntArray,
        sampleB: IntArray,
        gridSamples: Int,
        arrows: List<SearchArrow>,
        isFlipped: Boolean,
        arrowBadgeMode: ArrowBadgeMode = ArrowBadgeMode.NUMBER,
        pixelTolerance: Int = STABILITY_PIXEL_TOL,
        squareChangeThreshold: Float = 0.15f,
        singleStrongThreshold: Float = 0.25f
    ): PerSquareDiffResult {
        if (sampleA.size != sampleB.size || sampleA.isEmpty() || gridSamples <= 0) {
            return PerSquareDiffResult(64, 1f, true)
        }

        val badgeRects = buildMaskedBadgeZones(arrows, isFlipped, arrowBadgeMode)
        val cellSamples = IntArray(64)
        val cellChanged = IntArray(64)

        for (gy in 0 until gridSamples) {
            val ny = (gy + 0.5f) / gridSamples
            val row = (ny * 8f).toInt().coerceIn(0, 7)
            val cy = ny * 8f - row
            val rowOff = gy * gridSamples
            for (gx in 0 until gridSamples) {
                val nx = (gx + 0.5f) / gridSamples
                val col = (nx * 8f).toInt().coerceIn(0, 7)
                val cx = nx * 8f - col

                // Abaikan margin tipis tepi & pojok label koordinat (a-h / 1-8)
                if (cx < 0.08f || cx > 0.92f || cy < 0.08f || cy > 0.92f) continue
                if (col == 0 && cx < 0.28f && cy < 0.30f) continue
                if (row == 7 && cx > 0.72f && cy > 0.70f) continue

                if (arrows.isNotEmpty() && isPointMaskedByArrows(nx, ny, arrows, isFlipped, badgeRects)) {
                    continue
                }

                val cellIdx = row * 8 + col
                cellSamples[cellIdx]++
                if (!colorMatches(sampleA[rowOff + gx], sampleB[rowOff + gx], pixelTolerance)) {
                    cellChanged[cellIdx]++
                }
            }
        }

        var changedCount = 0
        var maxRatio = 0f
        for (i in 0 until 64) {
            val total = cellSamples[i]
            if (total < 4) continue
            val ratio = cellChanged[i].toFloat() / total
            if (ratio > maxRatio) maxRatio = ratio
            if (ratio >= squareChangeThreshold) changedCount++
        }

        val trigger = changedCount >= 2 || maxRatio >= singleStrongThreshold
        return PerSquareDiffResult(
            changedSquareCount = changedCount,
            maxSquareDiffRatio = maxRatio,
            shouldTriggerRecapture = trigger
        )
    }

    /**
     * Two-Stage Masked Frame Diff (versi skalar cepat untuk anti-animasi).
     */
    fun computeMaskedBoardDiff(
        sampleA: IntArray,
        sampleB: IntArray,
        gridSamples: Int,
        arrows: List<SearchArrow>,
        isFlipped: Boolean,
        arrowBadgeMode: ArrowBadgeMode = ArrowBadgeMode.NUMBER,
        pixelTolerance: Int = STABILITY_PIXEL_TOL
    ): Float {
        if (sampleA.size != sampleB.size || sampleA.isEmpty() || gridSamples <= 0) return 1f
        val badgeRects = buildMaskedBadgeZones(arrows, isFlipped, arrowBadgeMode)
        var compared = 0
        var changed = 0

        for (gy in 0 until gridSamples) {
            val ny = (gy + 0.5f) / gridSamples
            val rowOff = gy * gridSamples
            for (gx in 0 until gridSamples) {
                val nx = (gx + 0.5f) / gridSamples
                if (arrows.isNotEmpty() && isPointMaskedByArrows(nx, ny, arrows, isFlipped, badgeRects)) continue
                compared++
                if (!colorMatches(sampleA[rowOff + gx], sampleB[rowOff + gx], pixelTolerance)) {
                    changed++
                }
            }
        }
        return if (compared > 0) changed.toFloat() / compared else 0f
    }

    data class BadgeMaskZone(val left: Float, val top: Float, val right: Float, val bottom: Float)

    private fun buildMaskedBadgeZones(
        arrows: List<SearchArrow>,
        isFlipped: Boolean,
        arrowBadgeMode: ArrowBadgeMode
    ): List<BadgeMaskZone> {
        if (arrows.isEmpty()) return emptyList()
        val ordered = arrows.sortedBy { it.multiPv }
        val cellUnit = 1f / 8f
        val anchors = ordered.map { arrow ->
            val tc = if (!isFlipped) arrow.toFile else 7 - arrow.toFile
            val tr = if (!isFlipped) 7 - arrow.toRank else arrow.toRank
            ArrowBadgePlacement.BadgePoint((tc + 0.5f) * cellUnit, (tr + 0.5f) * cellUnit)
        }
        val minDist = cellUnit * if (arrowBadgeMode == ArrowBadgeMode.NUMBER) 0.44f else 0.58f
        val resolved = ArrowBadgePlacement.resolveNonOverlappingBadges(anchors, minDist)
        val pad = 0.004f // dipersempit agar ring tepi dalam tiap petak tetap terpantau
        val halfH = cellUnit * 0.185f + pad
        val halfW = when (arrowBadgeMode) {
            ArrowBadgeMode.NUMBER -> cellUnit * 0.20f + pad
            ArrowBadgeMode.EVAL, ArrowBadgeMode.WIN_PERCENT -> cellUnit * 0.36f + pad
        }
        return resolved.map { pt ->
            BadgeMaskZone(pt.x - halfW, pt.y - halfH, pt.x + halfW, pt.y + halfH)
        }
    }

    fun isPointMaskedByArrows(
        nx: Float,
        ny: Float,
        arrows: List<SearchArrow>,
        isFlipped: Boolean,
        badgeZones: List<BadgeMaskZone>? = null
    ): Boolean {
        // Mask dipersempit mengikuti lebar asli batang/kepala/dot panah agar perubahan tepat di bawah panah (mis. d2->d4) tetap terdeteksi lewat ring tepi petak
        val shaftRadiusSq = 0.022f * 0.022f
        val tipHeadRadiusSq = 0.036f * 0.036f
        val originDotRadiusSq = 0.024f * 0.024f

        val zones = badgeZones ?: buildMaskedBadgeZones(arrows, isFlipped, ArrowBadgeMode.EVAL)
        for (z in zones) {
            if (nx in z.left..z.right && ny in z.top..z.bottom) return true
        }

        for (arrow in arrows) {
            val fc = if (!isFlipped) arrow.fromFile else 7 - arrow.fromFile
            val fr = if (!isFlipped) 7 - arrow.fromRank else arrow.fromRank
            val tc = if (!isFlipped) arrow.toFile else 7 - arrow.toFile
            val tr = if (!isFlipped) 7 - arrow.toRank else arrow.toRank

            val x1 = (fc + 0.5f) / 8f
            val y1 = (fr + 0.5f) / 8f
            val x2 = (tc + 0.5f) / 8f
            val y2 = (tr + 0.5f) / 8f

            val dox = nx - x1
            val doy = ny - y1
            if (dox * dox + doy * doy <= originDotRadiusSq) return true

            val dtx = nx - x2
            val dty = ny - y2
            if (dtx * dtx + dty * dty <= tipHeadRadiusSq) return true

            val dx = x2 - x1
            val dy = y2 - y1
            val lenSq = dx * dx + dy * dy
            if (lenSq > 1e-6f) {
                val t = (((nx - x1) * dx + (ny - y1) * dy) / lenSq).coerceIn(0f, 1f)
                val projX = x1 + t * dx
                val projY = y1 + t * dy
                val px = nx - projX
                val py = ny - projY
                if (px * px + py * py <= shaftRadiusSq) return true
            }
        }
        return false
    }
}
