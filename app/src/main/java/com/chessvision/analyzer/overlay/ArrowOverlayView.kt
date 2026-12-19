package com.chessvision.analyzer.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import com.chessvision.analyzer.data.ArrowBadgeMode
import com.chessvision.analyzer.data.ArrowBadgePlacement
import com.chessvision.analyzer.data.EvalBarMode
import com.chessvision.analyzer.data.EvalMath
import com.chessvision.analyzer.data.PieceType
import com.chessvision.analyzer.data.SearchArrow
import com.chessvision.analyzer.detector.FenBuilder
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Layer 1 Overlay:
 * - Panah vektor modern MultiPV 1..5 (outline gelap + glow halus + titik asal + badge anti-overlap)
 * - Bar evaluasi vertikal tipis di tepi luar kiri papan (opsional EvalBarMode.ON_BOARD)
 * - Highlight tipis merah Opponent Threat Detector pada bidak sendiri yang diserang lawan
 * - Grid Debug 8x8 opsional
 */
class ArrowOverlayView(context: Context) : View(context) {

    private var boardRect: Rect? = null
    private var isFlipped: Boolean = false
    private var arrows: List<SearchArrow> = emptyList()
    private var latestBoard: Array<Array<PieceType?>>? = null
    private var activeTurn: Char = 'w'
    private var arrowsVisible: Boolean = true
    private var showDebugGrid: Boolean = false
    private var arrowBadgeMode: ArrowBadgeMode = ArrowBadgeMode.NUMBER
    private var evalBarMode: EvalBarMode = EvalBarMode.ON_BOARD
    private var evalCp: Int? = null
    private var evalMate: Int? = null
    private var showThreats: Boolean = true
    private var threatenedSquares: List<Pair<Int, Int>> = emptyList()
    private var sourceWidth: Int = 0
    private var sourceHeight: Int = 0

    private val screenLoc = IntArray(2)
    private val arrowPath = Path()

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.argb(230, 7, 20, 18)
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val threatPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(225, 239, 68, 68)
    }

    private val threatFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(46, 239, 68, 68)
    }

    private val evalDarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.rgb(23, 35, 36)
    }

    private val evalWhitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.rgb(232, 245, 241)
    }

    private val evalBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = Color.argb(200, 38, 57, 58)
    }

    private val debugBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = Color.argb(235, 46, 213, 167)
    }

    private val debugGridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
        color = Color.argb(150, 46, 213, 167)
    }

    private val debugLabelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(215, 14, 22, 23)
    }

    private val debugLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(46, 213, 167)
        typeface = Typeface.MONOSPACE.let { Typeface.create(it, Typeface.BOLD) }
        textSize = 24f
    }

    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(242, 40, 42, 47)
    }

    private val badgePrimaryBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(245, 8, 66, 160)
    }

    private val badgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    private var badgePrimaryTextColor: Int = Color.WHITE
    private var badgeSecondaryTextColor: Int = Color.WHITE

    @Volatile
    private var hiddenForCapture: Boolean = false

    fun setHiddenForCapture(hidden: Boolean) {
        hiddenForCapture = hidden
        invalidate()
    }

    fun applyThemeColors(
        badgePrimaryBgColor: Int,
        badgePrimaryTextColor: Int,
        badgeSecondaryBgColor: Int,
        badgeSecondaryTextColor: Int,
        evalBarDarkColor: Int,
        evalBarWhiteColor: Int,
        evalBarBorderColor: Int
    ) {
        badgePrimaryBgPaint.color = badgePrimaryBgColor
        this.badgePrimaryTextColor = badgePrimaryTextColor
        badgeBgPaint.color = badgeSecondaryBgColor
        this.badgeSecondaryTextColor = badgeSecondaryTextColor
        evalDarkPaint.color = evalBarDarkColor
        evalWhitePaint.color = evalBarWhiteColor
        evalBorderPaint.color = evalBarBorderColor
        invalidate()
    }

    fun updateState(
        boardRect: Rect?,
        isFlipped: Boolean,
        arrows: List<SearchArrow>,
        arrowsVisible: Boolean,
        showDebugGrid: Boolean = false,
        arrowBadgeMode: ArrowBadgeMode = ArrowBadgeMode.NUMBER,
        evalBarMode: EvalBarMode = EvalBarMode.ON_BOARD,
        evalCp: Int? = null,
        evalMate: Int? = null,
        showThreats: Boolean = true,
        threatenedSquares: List<Pair<Int, Int>> = emptyList(),
        sourceWidth: Int = 0,
        sourceHeight: Int = 0,
        latestBoard: Array<Array<PieceType?>>? = null,
        activeTurn: Char = 'w'
    ) {
        this.boardRect = boardRect?.let { Rect(it) }
        this.isFlipped = isFlipped
        this.arrows = arrows
        this.arrowsVisible = arrowsVisible
        this.showDebugGrid = showDebugGrid
        this.arrowBadgeMode = arrowBadgeMode
        this.evalBarMode = evalBarMode
        this.evalCp = evalCp
        this.evalMate = evalMate
        this.showThreats = showThreats
        this.threatenedSquares = threatenedSquares
        this.sourceWidth = sourceWidth
        this.sourceHeight = sourceHeight
        this.latestBoard = latestBoard
        this.activeTurn = activeTurn
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (hiddenForCapture) return
        val rawRect = boardRect ?: return
        if (rawRect.width() <= 0 || rawRect.height() <= 0) return

        getLocationOnScreen(screenLoc)
        val offsetX = screenLoc[0].toFloat()
        val offsetY = screenLoc[1].toFloat()

        val scaleX = if (sourceWidth > 0 && width > 0) width.toFloat() / sourceWidth else 1f
        val scaleY = if (sourceHeight > 0 && height > 0) height.toFloat() / sourceHeight else 1f

        val scaledLeft = rawRect.left * scaleX - offsetX
        val scaledTop = rawRect.top * scaleY - offsetY
        val scaledW = rawRect.width() * scaleX
        val scaledH = rawRect.height() * scaleY
        val cellW = scaledW / 8f
        val cellH = scaledH / 8f
        val cellUnit = min(cellW, cellH)

        // Bar evaluasi tipis di tepi luar kiri papan
        if (evalBarMode == EvalBarMode.ON_BOARD) {
            drawOnBoardEvalBar(canvas, scaledLeft, scaledTop, scaledH)
        }

        // Highlight ancaman lawan (Opponent Threat Detector)
        if (showThreats && threatenedSquares.isNotEmpty()) {
            drawThreatHighlights(canvas, scaledLeft, scaledTop, cellW, cellH, cellUnit)
        }

        if (showDebugGrid) {
            drawDebugGrid(canvas, scaledLeft, scaledTop, scaledW, scaledH)
        }

        if (!arrowsVisible || arrows.isEmpty()) return

        // Strict Piece-Ownership Guard: tolak panah dari petak kosong / beda warna dengan activeTurn
        val renderableArrows = filterRenderableArrows(arrows, latestBoard, activeTurn)
        if (renderableArrows.isEmpty()) return

        val ordered = renderableArrows.sortedBy { it.multiPv }
        val anchors = ordered.map { arrow ->
            val tc = if (!isFlipped) arrow.toFile else 7 - arrow.toFile
            val tr = if (!isFlipped) 7 - arrow.toRank else arrow.toRank
            val ex = scaledLeft + (tc + 0.5f) * cellW
            val ey = scaledTop + (tr + 0.5f) * cellH
            ArrowBadgePlacement.BadgePoint(ex, ey)
        }
        val minBadgeDist = cellUnit * if (arrowBadgeMode == ArrowBadgeMode.NUMBER) 0.44f else 0.58f
        val resolvedBadges = ArrowBadgePlacement.resolveNonOverlappingBadges(anchors, minBadgeDist)
        val badgeByPv = ordered.mapIndexed { idx, arrow -> arrow.multiPv to resolvedBadges[idx] }.toMap()

        // Gambar MultiPV sekunder terlebih dahulu agar PV1 selalu tampil paling atas
        for (arrow in ordered.asReversed()) {
            val badgePt = badgeByPv[arrow.multiPv]
            drawSingleArrow(canvas, scaledLeft, scaledTop, cellW, cellH, cellUnit, arrow, badgePt)
        }
    }

    private fun drawOnBoardEvalBar(
        canvas: Canvas,
        boardLeft: Float,
        boardTop: Float,
        boardHeight: Float
    ) {
        val barWidth = 14f
        val left = if (boardLeft >= barWidth + 4f) boardLeft - barWidth - 2f else boardLeft + 2f
        val right = left + barWidth
        val bottom = boardTop + boardHeight

        val whiteFrac = EvalMath.whiteBarFraction(evalCp, evalMate)
        val barRect = RectF(left, boardTop, right, bottom)
        canvas.drawRoundRect(barRect, 5f, 5f, evalDarkPaint)

        val whiteH = boardHeight * whiteFrac
        val whiteRect = if (!isFlipped) {
            RectF(left, bottom - whiteH, right, bottom)
        } else {
            RectF(left, boardTop, right, boardTop + whiteH)
        }
        canvas.drawRoundRect(whiteRect, 4f, 4f, evalWhitePaint)
        canvas.drawRoundRect(barRect, 5f, 5f, evalBorderPaint)
    }

    private fun drawThreatHighlights(
        canvas: Canvas,
        boardLeft: Float,
        boardTop: Float,
        cellW: Float,
        cellH: Float,
        cellUnit: Float
    ) {
        threatPaint.strokeWidth = (cellUnit * 0.045f).coerceAtLeast(3f)
        val inset = cellUnit * 0.06f
        val corner = cellUnit * 0.14f

        for ((r, c) in threatenedSquares) {
            val screenRow = if (!isFlipped) r else 7 - r
            val screenCol = if (!isFlipped) c else 7 - c
            val x0 = boardLeft + screenCol * cellW + inset
            val y0 = boardTop + screenRow * cellH + inset
            val rect = RectF(x0, y0, x0 + cellW - inset * 2f, y0 + cellH - inset * 2f)
            canvas.drawRoundRect(rect, corner, corner, threatFillPaint)
            canvas.drawRoundRect(rect, corner, corner, threatPaint)
        }
    }

    private fun drawDebugGrid(
        canvas: Canvas,
        left: Float,
        top: Float,
        w: Float,
        h: Float
    ) {
        val right = left + w
        val bottom = top + h
        for (i in 1..7) {
            val gx = left + w * i / 8f
            val gy = top + h * i / 8f
            canvas.drawLine(gx, top, gx, bottom, debugGridPaint)
            canvas.drawLine(left, gy, right, gy, debugGridPaint)
        }
        canvas.drawRect(left, top, right, bottom, debugBorderPaint)

        val topLeftCorner = if (!isFlipped) "a8" else "h1"
        val bottomRightCorner = if (!isFlipped) "h1" else "a8"
        canvas.drawRect(left + 4f, top + 4f, left + 46f, top + 32f, debugLabelBgPaint)
        canvas.drawText(topLeftCorner, left + 9f, top + 25f, debugLabelPaint)

        canvas.drawRect(right - 46f, bottom - 32f, right - 4f, bottom - 4f, debugLabelBgPaint)
        canvas.drawText(bottomRightCorner, right - 41f, bottom - 10f, debugLabelPaint)
    }

    private fun drawSingleArrow(
        canvas: Canvas,
        boardLeft: Float,
        boardTop: Float,
        cellW: Float,
        cellH: Float,
        cellUnit: Float,
        arrow: SearchArrow,
        badgePoint: ArrowBadgePlacement.BadgePoint?
    ) {
        val fromCol = if (!isFlipped) arrow.fromFile else 7 - arrow.fromFile
        val fromRow = if (!isFlipped) 7 - arrow.fromRank else arrow.fromRank
        val toCol = if (!isFlipped) arrow.toFile else 7 - arrow.toFile
        val toRow = if (!isFlipped) 7 - arrow.toRank else arrow.toRank

        val startX = boardLeft + (fromCol + 0.5f) * cellW
        val startY = boardTop + (fromRow + 0.5f) * cellH
        val endX = boardLeft + (toCol + 0.5f) * cellW
        val endY = boardTop + (toRow + 0.5f) * cellH

        val dx = endX - startX
        val dy = endY - startY
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (dist < 4f) return

        val angle = atan2(dy.toDouble(), dx.toDouble()).toFloat()
        val isPrimary = arrow.multiPv == 1

        val (rgbMain, rgbGlow) = when (arrow.multiPv) {
            1 -> Color.argb(232, 46, 213, 167) to Color.argb(85, 46, 213, 167)   // Emerald #2ED5A7
            2 -> Color.argb(215, 56, 189, 248) to Color.argb(70, 56, 189, 248)   // Sky Blue #38BDF8
            3 -> Color.argb(215, 250, 204, 21) to Color.argb(65, 250, 204, 21)   // Yellow #FACC15
            4 -> Color.argb(205, 251, 146, 60) to Color.argb(60, 251, 146, 60)   // Orange
            else -> Color.argb(205, 192, 132, 252) to Color.argb(60, 192, 132, 252) // Purple
        }

        val shaftWidth = cellUnit * when (arrow.multiPv) {
            1 -> 0.145f
            2 -> 0.11f
            else -> 0.088f
        }
        val headLength = cellUnit * if (isPrimary) 0.33f else 0.26f
        val headWidth = cellUnit * if (isPrimary) 0.39f else 0.30f

        val dotRadius = cellUnit * if (isPrimary) 0.105f else 0.085f
        val sx = startX + cos(angle) * (dotRadius * 0.6f)
        val sy = startY + sin(angle) * (dotRadius * 0.6f)
        val shaftEndX = endX - cos(angle) * (headLength * 0.72f)
        val shaftEndY = endY - sin(angle) * (headLength * 0.72f)

        // Glow halus
        glowPaint.color = rgbGlow
        glowPaint.strokeWidth = shaftWidth + if (isPrimary) 14f else 10f
        canvas.drawLine(sx, sy, shaftEndX, shaftEndY, glowPaint)

        // Outline gelap tipis
        outlinePaint.strokeWidth = shaftWidth + if (isPrimary) 5f else 3.8f
        canvas.drawLine(sx, sy, shaftEndX, shaftEndY, outlinePaint)

        // Batang panah utama
        strokePaint.color = rgbMain
        strokePaint.strokeWidth = shaftWidth
        canvas.drawLine(sx, sy, shaftEndX, shaftEndY, strokePaint)

        // Kepala panah segitiga
        val baseCenterX = endX - cos(angle) * headLength
        val baseCenterY = endY - sin(angle) * headLength
        val perpX = -sin(angle) * (headWidth * 0.5f)
        val perpY = cos(angle) * (headWidth * 0.5f)

        arrowPath.reset()
        arrowPath.moveTo(endX, endY)
        arrowPath.lineTo(baseCenterX + perpX, baseCenterY + perpY)
        arrowPath.lineTo(baseCenterX - perpX, baseCenterY - perpY)
        arrowPath.close()

        outlinePaint.strokeWidth = if (isPrimary) 4.5f else 3.5f
        canvas.drawPath(arrowPath, outlinePaint)
        fillPaint.color = rgbMain
        canvas.drawPath(arrowPath, fillPaint)

        // Titik bulat di petak asal
        fillPaint.color = Color.argb(230, 7, 20, 18)
        canvas.drawCircle(startX, startY, dotRadius + 2.5f, fillPaint)
        fillPaint.color = rgbMain
        canvas.drawCircle(startX, startY, dotRadius, fillPaint)

        // Badge Nomor / Eval / Win% anti-overlap
        val badgeText = when (arrowBadgeMode) {
            ArrowBadgeMode.NUMBER -> arrow.promotion?.let { "${arrow.multiPv}$it" } ?: arrow.multiPv.toString()
            ArrowBadgeMode.EVAL -> arrow.formatCompactEval()
            ArrowBadgeMode.WIN_PERCENT -> EvalMath.formatWinPercent(arrow.scoreCp, arrow.scoreMate)
        }
        val bx = badgePoint?.x ?: endX
        val by = badgePoint?.y ?: endY
        val isWide = badgeText.length >= 2
        val halfH = cellUnit * 0.175f
        val halfW = if (isWide) cellUnit * (0.16f + 0.06f * badgeText.length.coerceAtMost(5)) else halfH

        val badgeRect = RectF(bx - halfW, by - halfH, bx + halfW, by + halfH)
        badgeBorderPaint.color = rgbMain
        canvas.drawRoundRect(badgeRect, halfH, halfH, if (isPrimary) badgePrimaryBgPaint else badgeBgPaint)
        canvas.drawRoundRect(badgeRect, halfH, halfH, badgeBorderPaint)

        badgeTextPaint.color = if (isPrimary) badgePrimaryTextColor else badgeSecondaryTextColor
        badgeTextPaint.textSize = halfH * 1.18f
        val textY = by - (badgeTextPaint.descent() + badgeTextPaint.ascent()) / 2f
        canvas.drawText(badgeText, bx, textY, badgeTextPaint)
    }

    companion object {
        /**
         * Pemeriksaan kepemilikan bidak terakhir tepat sebelum menggambar panah di layar.
         * Setiap panah wajib berasal dari bidak milik sisi activeTurn di array papan terbaru.
         */
        fun filterRenderableArrows(
            arrows: List<SearchArrow>,
            latestBoard: Array<Array<PieceType?>>?,
            activeTurn: Char
        ): List<SearchArrow> {
            if (arrows.isEmpty()) return emptyList()
            if (latestBoard == null) return arrows
            return arrows.filter { arrow ->
                FenBuilder.isMoveConsistentWithBoard(latestBoard, activeTurn, arrow)
            }
        }
    }
}
