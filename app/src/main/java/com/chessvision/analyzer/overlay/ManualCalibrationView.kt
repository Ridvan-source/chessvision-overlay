package com.chessvision.analyzer.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Overlay kalibrasi manual 8x8 interaktif (drag & resize) sebagai fallback
 * bila pengguna memakai tema papan selain Green default.
 */
class ManualCalibrationView(
    context: Context,
    initialRect: Rect?,
    private val onApply: (Rect) -> Unit,
    private val onCancel: () -> Unit
) : FrameLayout(context) {

    private val gridView: GridOverlayCanvas

    init {
        setBackgroundColor(Color.argb(95, 0, 0, 0))
        gridView = GridOverlayCanvas(context, initialRect)
        addView(gridView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(24, 16, 24, 16)
            setBackgroundColor(Color.argb(220, 20, 25, 32))
        }

        val cancelBtn = Button(context).apply {
            text = "Batal"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(220, 75, 85, 99))
            setOnClickListener { onCancel() }
        }

        val applyBtn = Button(context).apply {
            text = "Terapkan 8x8"
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.rgb(0, 230, 118))
            setOnClickListener {
                onApply(gridView.getScreenRect())
            }
        }

        val lpBtn = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginEnd = 16
        }
        bar.addView(cancelBtn, lpBtn)
        bar.addView(applyBtn)

        val barParams = LayoutParams(
            LayoutParams.WRAP_CONTENT,
            LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            bottomMargin = 72
        }
        addView(bar, barParams)
    }

    private class GridOverlayCanvas(
        context: Context,
        private val initialScreenRect: Rect?
    ) : View(context) {

        private val box = RectF()
        private var initialized = false
        private val screenLoc = IntArray(2)

        private enum class DragMode { NONE, MOVE, TOP_LEFT, BOTTOM_RIGHT }
        private var mode = DragMode.NONE
        private var lastX = 0f
        private var lastY = 0f

        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            color = Color.rgb(0, 230, 118)
        }

        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.argb(190, 0, 230, 118)
        }

        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.rgb(0, 230, 118)
        }

        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 36f
            textAlign = Paint.Align.CENTER
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (!initialized && w > 0 && h > 0) {
                getLocationOnScreen(screenLoc)
                if (initialScreenRect != null && initialScreenRect.width() > 100) {
                    box.set(
                        (initialScreenRect.left - screenLoc[0]).toFloat(),
                        (initialScreenRect.top - screenLoc[1]).toFloat(),
                        (initialScreenRect.right - screenLoc[0]).toFloat(),
                        (initialScreenRect.bottom - screenLoc[1]).toFloat()
                    )
                } else {
                    val side = min(w, h) * 0.85f
                    val left = (w - side) / 2f
                    val top = (h - side) / 2f
                    box.set(left, top, left + side, top + side)
                }
                initialized = true
            }
        }

        fun getScreenRect(): Rect {
            getLocationOnScreen(screenLoc)
            return Rect(
                (box.left + screenLoc[0]).roundToInt(),
                (box.top + screenLoc[1]).roundToInt(),
                (box.right + screenLoc[0]).roundToInt(),
                (box.bottom + screenLoc[1]).roundToInt()
            )
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = box.width()
            val h = box.height()
            for (i in 1..7) {
                val x = box.left + w * i / 8f
                val y = box.top + h * i / 8f
                canvas.drawLine(x, box.top, x, box.bottom, gridPaint)
                canvas.drawLine(box.left, y, box.right, y, gridPaint)
            }
            canvas.drawRect(box, borderPaint)

            // Handle pojok kiri-atas & kanan-bawah untuk resize 1:1
            canvas.drawCircle(box.left, box.top, 22f, handlePaint)
            canvas.drawCircle(box.right, box.bottom, 22f, handlePaint)

            canvas.drawText(
                "Geser area atau tarik sudut untuk kalibrasi 8x8",
                box.centerX(),
                max(56f, box.top - 24f),
                textPaint
            )
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                    lastY = event.y
                    val hitRadius = 64f
                    mode = when {
                        abs(event.x - box.left) < hitRadius && abs(event.y - box.top) < hitRadius ->
                            DragMode.TOP_LEFT
                        abs(event.x - box.right) < hitRadius && abs(event.y - box.bottom) < hitRadius ->
                            DragMode.BOTTOM_RIGHT
                        box.contains(event.x, event.y) -> DragMode.MOVE
                        else -> DragMode.NONE
                    }
                    return mode != DragMode.NONE
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    lastX = event.x
                    lastY = event.y

                    when (mode) {
                        DragMode.MOVE -> {
                            box.offset(dx, dy)
                            val clampDx = when {
                                box.left < 0 -> -box.left
                                box.right > width -> width - box.right
                                else -> 0f
                            }
                            val clampDy = when {
                                box.top < 0 -> -box.top
                                box.bottom > height -> height - box.bottom
                                else -> 0f
                            }
                            box.offset(clampDx, clampDy)
                        }
                        DragMode.TOP_LEFT -> {
                            val delta = (dx + dy) * 0.5f
                            val newLeft = (box.left + delta).coerceIn(0f, box.right - 200f)
                            val side = box.right - newLeft
                            val newTop = (box.bottom - side).coerceAtLeast(0f)
                            val actualSide = min(box.right - newLeft, box.bottom - newTop)
                            box.left = box.right - actualSide
                            box.top = box.bottom - actualSide
                        }
                        DragMode.BOTTOM_RIGHT -> {
                            val delta = (dx + dy) * 0.5f
                            val newRight = (box.right + delta).coerceIn(box.left + 200f, width.toFloat())
                            val side = newRight - box.left
                            val newBottom = (box.top + side).coerceAtMost(height.toFloat())
                            val actualSide = min(newRight - box.left, newBottom - box.top)
                            box.right = box.left + actualSide
                            box.bottom = box.top + actualSide
                        }
                        DragMode.NONE -> return false
                    }
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mode = DragMode.NONE
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
