package com.gameagent.assistant.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import com.gameagent.assistant.service.accessibility.NormalizedBox
import com.gameagent.assistant.service.accessibility.NormalizedPoint
import com.gameagent.assistant.service.accessibility.ViewportMapper
import com.gameagent.assistant.service.accessibility.ViewportRect
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Full-screen native transparent Canvas overlay mounted as TYPE_ACCESSIBILITY_OVERLAY.
 * Defaults to FLAG_NOT_TOUCHABLE pass-through and renders:
 * 1. Click crosshair ripple animation
 * 2. Swipe trajectory & direction arrow
 * 3. Recognition bounding-box highlights
 * 4. Single-line minimal top intent / error banner
 * 5. Semi-transparent manual pinning scrim that captures one [0..1000] point and immediately hides
 */
class CanvasOverlayView(
    context: Context,
    private val onPointPicked: (NormalizedPoint) -> Unit
) : View(context) {

    private data class TapRippleEffect(
        val point: NormalizedPoint,
        val startUptimeMs: Long,
        val durationMs: Long = TAP_RIPPLE_DURATION_MS
    )

    private data class SwipeArrowEffect(
        val start: NormalizedPoint,
        val end: NormalizedPoint,
        val startUptimeMs: Long,
        val durationMs: Long = SWIPE_ARROW_DURATION_MS
    )

    private data class AnnotationHighlight(
        val box: NormalizedBox,
        val label: String
    )

    private var _isDrawingEnabled: Boolean = true
    var isDrawingEnabled: Boolean
        get() = _isDrawingEnabled
        set(value) {
            if (_isDrawingEnabled != value) {
                _isDrawingEnabled = value
                invalidate()
            }
        }

    private var boxes: List<NormalizedBox> = emptyList()
    private var persistentAnnotation: AnnotationHighlight? = null
    private var annotationMode: Boolean = false
    private var intentBannerText: String = ""
    private var intentBannerIsError: Boolean = false
    private var activeTapRipple: TapRippleEffect? = null
    private var activeSwipeArrow: SwipeArrowEffect? = null

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E676")
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }

    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC0F172A")
        style = Paint.Style.FILL
    }

    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 32f
    }

    private val hintTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFE082")
        textSize = 40f
        textAlign = Paint.Align.CENTER
    }

    private val bannerBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC0F172A")
        style = Paint.Style.FILL
    }

    private val bannerErrorBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#DD991B1B")
        style = Paint.Style.FILL
    }

    private val bannerBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6634D399")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    private val bannerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 32f
        textAlign = Paint.Align.CENTER
    }

    private val rippleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }

    private val crosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#34D399")
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    private val swipeLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F59E0B")
        style = Paint.Style.STROKE
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
    }

    private val swipeArrowFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F59E0B")
        style = Paint.Style.FILL
    }

    private val annotationFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2838BDF8")
        style = Paint.Style.FILL
    }

    private val annotationStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 7f
    }

    private val annotationArrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.FILL_AND_STROKE
        strokeWidth = 6f
        strokeCap = Paint.Cap.ROUND
    }

    private val annotationBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E60F172A")
        style = Paint.Style.FILL
    }

    private val annotationBadgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    private val annotationBadgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 32f
    }

    private val arrowPath = Path()

    private val transientCleanupRunnable = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            var nextRemainingMs = Long.MAX_VALUE
            var changed = false

            val tap = activeTapRipple
            if (tap != null) {
                val remaining = tap.durationMs - (now - tap.startUptimeMs)
                if (remaining <= 0L) {
                    activeTapRipple = null
                    changed = true
                } else {
                    nextRemainingMs = minOf(nextRemainingMs, remaining)
                }
            }

            val swipe = activeSwipeArrow
            if (swipe != null) {
                val remaining = swipe.durationMs - (now - swipe.startUptimeMs)
                if (remaining <= 0L) {
                    activeSwipeArrow = null
                    changed = true
                } else {
                    nextRemainingMs = minOf(nextRemainingMs, remaining)
                }
            }

            if (changed) {
                invalidate()
            }
            if (nextRemainingMs in 1L until Long.MAX_VALUE) {
                postDelayed(this, nextRemainingMs)
            }
        }
    }

    fun setTheme(isDark: Boolean) {
        if (isDark) {
            labelBgPaint.color = Color.parseColor("#CC0F172A")
            labelTextPaint.color = Color.WHITE
            bannerBgPaint.color = Color.parseColor("#CC0F172A")
            bannerErrorBgPaint.color = Color.parseColor("#DD991B1B")
            bannerTextPaint.color = Color.WHITE
            annotationBadgeBgPaint.color = Color.parseColor("#E60F172A")
            annotationBadgeTextPaint.color = Color.WHITE
        } else {
            labelBgPaint.color = Color.parseColor("#EBF8FAFC")
            labelTextPaint.color = Color.parseColor("#0F172A")
            bannerBgPaint.color = Color.parseColor("#EBF8FAFC")
            bannerErrorBgPaint.color = Color.parseColor("#EEFEE2E2")
            bannerTextPaint.color = Color.parseColor("#0F172A")
            annotationBadgeBgPaint.color = Color.parseColor("#F0FFFFFF")
            annotationBadgeTextPaint.color = Color.parseColor("#0F172A")
        }
        invalidate()
    }

    fun setBoxes(newBoxes: List<NormalizedBox>) {
        boxes = newBoxes
        invalidate()
    }

    fun showAnnotationHighlight(box: NormalizedBox, label: String = box.label) {
        val resolvedLabel = label.trim().ifEmpty { box.label.trim() }.ifEmpty { "目标位置" }
        persistentAnnotation = AnnotationHighlight(
            box = box.copy(label = resolvedLabel),
            label = resolvedLabel
        )
        invalidate()
    }

    fun clearAnnotationHighlight() {
        if (persistentAnnotation != null) {
            persistentAnnotation = null
            invalidate()
        }
    }

    fun hasAnnotationHighlight(): Boolean = persistentAnnotation != null

    fun setAnnotationMode(enabled: Boolean) {
        annotationMode = enabled
        invalidate()
    }

    fun setIntentBanner(text: String, isError: Boolean = false) {
        intentBannerText = text.replace('\n', ' ').trim()
        intentBannerIsError = isError
        invalidate()
    }

    fun showTapRipple(point: NormalizedPoint) {
        activeTapRipple = TapRippleEffect(point = point, startUptimeMs = SystemClock.uptimeMillis())
        scheduleTransientCleanup()
        invalidate()
    }

    fun showSwipeArrow(start: NormalizedPoint, end: NormalizedPoint) {
        activeSwipeArrow = SwipeArrowEffect(
            start = start,
            end = end,
            startUptimeMs = SystemClock.uptimeMillis()
        )
        scheduleTransientCleanup()
        invalidate()
    }

    fun clearTransientEffects() {
        removeCallbacks(transientCleanupRunnable)
        activeTapRipple = null
        activeSwipeArrow = null
        invalidate()
    }

    private fun scheduleTransientCleanup() {
        removeCallbacks(transientCleanupRunnable)
        postDelayed(transientCleanupRunnable, EFFECT_DURATION_MS)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(transientCleanupRunnable)
        activeTapRipple = null
        activeSwipeArrow = null
        persistentAnnotation = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!_isDrawingEnabled || width <= 0 || height <= 0) return

        val viewport = ViewportRect(left = 0, top = 0, width = width, height = height)
        var needsNextFrame = false

        if (annotationMode) {
            canvas.drawColor(Color.parseColor("#44000000"))
            canvas.drawText(
                "标点模式：请点击目标位置（点选后立即穿透补点）",
                width / 2f,
                height * 0.14f,
                hintTextPaint
            )
        }

        drawBoxes(canvas, viewport)
        persistentAnnotation?.let { highlight ->
            drawPersistentAnnotation(canvas, highlight, viewport)
        }

        val now = SystemClock.uptimeMillis()
        val tap = activeTapRipple
        if (tap != null) {
            val elapsed = now - tap.startUptimeMs
            if (elapsed in 0..tap.durationMs) {
                val progress = (elapsed.toFloat() / tap.durationMs.toFloat()).coerceIn(0f, 1f)
                drawTapRipple(canvas, tap.point, viewport, progress)
                needsNextFrame = true
            } else {
                activeTapRipple = null
            }
        }

        val swipe = activeSwipeArrow
        if (swipe != null) {
            val elapsed = now - swipe.startUptimeMs
            if (elapsed in 0..swipe.durationMs) {
                val progress = (elapsed.toFloat() / swipe.durationMs.toFloat()).coerceIn(0f, 1f)
                drawSwipeArrow(canvas, swipe.start, swipe.end, viewport, progress)
                needsNextFrame = true
            } else {
                activeSwipeArrow = null
            }
        }

        if (intentBannerText.isNotBlank()) {
            drawTopIntentBanner(canvas, intentBannerText, intentBannerIsError)
        }

        if (needsNextFrame) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawPersistentAnnotation(
        canvas: Canvas,
        highlight: AnnotationHighlight,
        viewport: ViewportRect
    ) {
        val rectCoords = ViewportMapper.boxToScreenRect(highlight.box, viewport)
        val rect = RectF(rectCoords[0], rectCoords[1], rectCoords[2], rectCoords[3])
        canvas.drawRoundRect(rect, 14f, 14f, annotationFillPaint)
        canvas.drawRoundRect(rect, 14f, 14f, annotationStrokePaint)

        val padH = 18f
        val pillHeight = 50f
        val maxTextWidth = (width * 0.36f).coerceIn(140f, 360f)
        val displayLabel = ellipsizeToWidth(highlight.label, annotationBadgeTextPaint, maxTextWidth)
        val textWidth = annotationBadgeTextPaint.measureText(displayLabel)
        val pillWidth = textWidth + padH * 2f

        val arrowGap = 44f
        val topSafeReserve = if (intentBannerText.isNotBlank()) 112f else 24f
        val canPlaceAbove = rect.top >= pillHeight + arrowGap + topSafeReserve
        val canPlaceBelow = rect.bottom + pillHeight + arrowGap + 18f <= height

        val tipX: Float
        val tipY: Float
        val tailX: Float
        val tailY: Float
        val pillCenterY: Float

        when {
            canPlaceAbove -> {
                tipX = rect.centerX().coerceIn(28f, width - 28f)
                tipY = (rect.top - 6f).coerceAtLeast(16f)
                tailX = tipX
                tailY = tipY - arrowGap
                pillCenterY = tailY - pillHeight / 2f
            }
            canPlaceBelow -> {
                tipX = rect.centerX().coerceIn(28f, width - 28f)
                tipY = (rect.bottom + 6f).coerceAtMost(height - 16f)
                tailX = tipX
                tailY = tipY + arrowGap
                pillCenterY = tailY + pillHeight / 2f
            }
            rect.centerX() > width / 2f -> {
                tipX = (rect.left - 6f).coerceAtLeast(24f)
                tipY = rect.centerY().coerceIn(28f, height - 28f)
                tailX = (tipX - arrowGap).coerceAtLeast(pillWidth / 2f + 16f)
                tailY = tipY
                pillCenterY = tipY
            }
            else -> {
                tipX = (rect.right + 6f).coerceAtMost(width - 24f)
                tipY = rect.centerY().coerceIn(28f, height - 28f)
                tailX = (tipX + arrowGap).coerceAtMost(width - pillWidth / 2f - 16f)
                tailY = tipY
                pillCenterY = tipY
            }
        }

        // Draw pointing arrow shaft + arrowhead
        canvas.drawLine(tailX, tailY, tipX, tipY, annotationArrowPaint)
        val angle = atan2((tipY - tailY).toDouble(), (tipX - tailX).toDouble())
        val headLength = 24f
        val headSpread = Math.toRadians(28.0)
        val hx1 = tipX - headLength * cos(angle - headSpread).toFloat()
        val hy1 = tipY - headLength * sin(angle - headSpread).toFloat()
        val hx2 = tipX - headLength * cos(angle + headSpread).toFloat()
        val hy2 = tipY - headLength * sin(angle + headSpread).toFloat()
        arrowPath.reset()
        arrowPath.moveTo(tipX, tipY)
        arrowPath.lineTo(hx1, hy1)
        arrowPath.lineTo(hx2, hy2)
        arrowPath.close()
        canvas.drawPath(arrowPath, annotationArrowPaint)

        // Draw badge pill clamped safely inside screen bounds
        val pillLeft = (tailX - pillWidth / 2f).coerceIn(14f, (width - pillWidth - 14f).coerceAtLeast(14f))
        val pillTop = (pillCenterY - pillHeight / 2f).coerceIn(14f, (height - pillHeight - 14f).coerceAtLeast(14f))
        val pillRect = RectF(pillLeft, pillTop, pillLeft + pillWidth, pillTop + pillHeight)
        canvas.drawRoundRect(pillRect, 25f, 25f, annotationBadgeBgPaint)
        canvas.drawRoundRect(pillRect, 25f, 25f, annotationBadgeBorderPaint)

        val fm = annotationBadgeTextPaint.fontMetrics
        val baseline = pillRect.centerY() - (fm.ascent + fm.descent) / 2f
        canvas.drawText(displayLabel, pillRect.left + padH, baseline, annotationBadgeTextPaint)
    }

    private fun drawBoxes(canvas: Canvas, viewport: ViewportRect) {
        for (box in boxes) {
            val rectCoords = ViewportMapper.boxToScreenRect(box, viewport)
            val rect = RectF(rectCoords[0], rectCoords[1], rectCoords[2], rectCoords[3])
            canvas.drawRoundRect(rect, 12f, 12f, boxPaint)

            if (box.label.isNotBlank()) {
                val textWidth = labelTextPaint.measureText(box.label)
                val pad = 12f
                val bgRect = RectF(
                    rect.left,
                    (rect.top - 46f).coerceAtLeast(0f),
                    rect.left + textWidth + pad * 2,
                    rect.top.coerceAtLeast(46f)
                )
                canvas.drawRoundRect(bgRect, 8f, 8f, labelBgPaint)
                canvas.drawText(box.label, bgRect.left + pad, bgRect.bottom - 12f, labelTextPaint)
            }
        }
    }

    private fun drawTapRipple(
        canvas: Canvas,
        point: NormalizedPoint,
        viewport: ViewportRect,
        progress: Float
    ) {
        val (cx, cy) = ViewportMapper.toScreenPx(point, viewport)
        val alpha = ((1f - progress) * 255f).toInt().coerceIn(0, 255)

        val outerRadius = 18f + progress * 68f
        rippleStrokePaint.alpha = alpha
        canvas.drawCircle(cx, cy, outerRadius, rippleStrokePaint)

        val innerRadius = 10f + progress * 34f
        crosshairPaint.alpha = alpha
        canvas.drawCircle(cx, cy, innerRadius, crosshairPaint)

        val arm = 22f
        canvas.drawLine(cx - arm, cy, cx + arm, cy, crosshairPaint)
        canvas.drawLine(cx, cy - arm, cx, cy + arm, crosshairPaint)
    }

    private fun drawSwipeArrow(
        canvas: Canvas,
        start: NormalizedPoint,
        end: NormalizedPoint,
        viewport: ViewportRect,
        progress: Float
    ) {
        val (sx, sy) = ViewportMapper.toScreenPx(start, viewport)
        val (ex, ey) = ViewportMapper.toScreenPx(end, viewport)
        val alpha = ((1f - progress * 0.7f) * 255f).toInt().coerceIn(0, 255)

        swipeLinePaint.alpha = alpha
        swipeArrowFillPaint.alpha = alpha

        canvas.drawCircle(sx, sy, 12f, swipeArrowFillPaint)
        canvas.drawLine(sx, sy, ex, ey, swipeLinePaint)

        val angle = atan2((ey - sy).toDouble(), (ex - sx).toDouble())
        val headLength = 34f
        val headSpread = Math.toRadians(28.0)
        val x1 = ex - headLength * cos(angle - headSpread).toFloat()
        val y1 = ey - headLength * sin(angle - headSpread).toFloat()
        val x2 = ex - headLength * cos(angle + headSpread).toFloat()
        val y2 = ey - headLength * sin(angle + headSpread).toFloat()

        arrowPath.reset()
        arrowPath.moveTo(ex, ey)
        arrowPath.lineTo(x1, y1)
        arrowPath.lineTo(x2, y2)
        arrowPath.close()
        canvas.drawPath(arrowPath, swipeArrowFillPaint)
    }

    private fun drawTopIntentBanner(canvas: Canvas, text: String, isError: Boolean) {
        val maxBannerWidth = width * 0.86f
        val horizPad = 24f
        val clipped = ellipsizeToWidth(text, bannerTextPaint, maxBannerWidth - horizPad * 2)
        val textWidth = bannerTextPaint.measureText(clipped)
        val pillWidth = (textWidth + horizPad * 2).coerceAtMost(maxBannerWidth)
        val pillHeight = 56f
        val topY = (height * 0.045f).coerceAtLeast(36f)
        val leftX = (width - pillWidth) / 2f
        val rect = RectF(leftX, topY, leftX + pillWidth, topY + pillHeight)

        canvas.drawRoundRect(rect, 28f, 28f, if (isError) bannerErrorBgPaint else bannerBgPaint)
        bannerBorderPaint.color = if (isError) {
            Color.parseColor("#FFF87171")
        } else {
            Color.parseColor("#8034D399")
        }
        canvas.drawRoundRect(rect, 28f, 28f, bannerBorderPaint)

        val fm = bannerTextPaint.fontMetrics
        val baseline = rect.centerY() - (fm.ascent + fm.descent) / 2f
        canvas.drawText(clipped, rect.centerX(), baseline, bannerTextPaint)
    }

    private fun ellipsizeToWidth(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        val ellipsis = "…"
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + ellipsis) > maxWidth) {
            end--
        }
        return text.substring(0, end.coerceAtLeast(1)) + ellipsis
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!annotationMode || !_isDrawingEnabled || width <= 0 || height <= 0) return false
        if (event.action == MotionEvent.ACTION_UP) {
            val viewport = ViewportRect(left = 0, top = 0, width = width, height = height)
            val normPoint = ViewportMapper.toNormalized(event.x, event.y, viewport)
            annotationMode = false
            invalidate()
            onPointPicked(normPoint)
            return true
        }
        return true
    }

    companion object {
        const val EFFECT_DURATION_MS = 500L
        const val TAP_RIPPLE_DURATION_MS = EFFECT_DURATION_MS
        const val SWIPE_ARROW_DURATION_MS = EFFECT_DURATION_MS
    }
}
