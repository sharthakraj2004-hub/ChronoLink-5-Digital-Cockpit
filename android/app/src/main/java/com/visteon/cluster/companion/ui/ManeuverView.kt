package com.visteon.cluster.companion.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.visteon.cluster.companion.R
import com.visteon.cluster.companion.protocol.NavManeuver
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class ManeuverView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var maneuver: NavManeuver = NavManeuver.NONE
    private var roundaboutExit: Int = 0
    private val drawPath = Path()
    private val drawRect = RectF()
    private val arrowHeadPath = Path()

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = ContextCompat.getColor(context, R.color.accent_cyan)
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.accent_cyan)
    }

    private val mutedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = ContextCompat.getColor(context, R.color.text_secondary)
    }

    private val exitTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_primary)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    fun setManeuver(maneuver: NavManeuver, roundaboutExit: Int = 0) {
        if (this.maneuver == maneuver && this.roundaboutExit == roundaboutExit) return
        this.maneuver = maneuver
        this.roundaboutExit = roundaboutExit
        contentDescription = if (maneuver == NavManeuver.ROUNDABOUT && roundaboutExit > 0) {
            "Maneuver: ${maneuver.label}, exit $roundaboutExit"
        } else {
            "Maneuver: ${maneuver.label}"
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val availW = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val availH = (height - paddingTop - paddingBottom).coerceAtLeast(0)
        val size = minOf(availW, availH).toFloat()
        if (size <= 0f) return

        val strokeW = size * 0.095f
        strokePaint.strokeWidth = strokeW
        mutedPaint.strokeWidth = strokeW * 0.72f
        mutedPaint.alpha = 255
        val headLen = size * 0.19f

        val cx = paddingLeft + availW * 0.5f
        val cy = paddingTop + availH * 0.5f
        val s = size * 0.36f

        when (maneuver) {
            NavManeuver.NONE -> {
                mutedPaint.alpha = 140
                canvas.drawCircle(cx, cy, s * 0.45f, mutedPaint)
            }

            NavManeuver.STRAIGHT -> {
                drawArrowSegment(canvas, cx, cy + s, cx, cy - s * 0.85f, headLen)
            }

            NavManeuver.SLIGHT_LEFT, NavManeuver.SLIGHT_RIGHT -> {
                drawMirrored(canvas, cx, cy, maneuver == NavManeuver.SLIGHT_RIGHT) {
                    drawPath.reset()
                    drawPath.moveTo(cx + s * 0.15f, cy + s)
                    drawPath.lineTo(cx + s * 0.15f, cy + s * 0.05f)
                    drawPath.lineTo(cx - s * 0.55f, cy - s * 0.75f)
                    canvas.drawPath(drawPath, strokePaint)
                    drawArrowHead(canvas, cx + s * 0.15f, cy + s * 0.05f, cx - s * 0.55f, cy - s * 0.75f, headLen)
                }
            }

            NavManeuver.LEFT, NavManeuver.RIGHT -> {
                drawMirrored(canvas, cx, cy, maneuver == NavManeuver.RIGHT) {
                    drawPath.reset()
                    drawPath.moveTo(cx + s * 0.25f, cy + s)
                    drawPath.lineTo(cx + s * 0.25f, cy - s * 0.15f)
                    drawPath.lineTo(cx - s * 0.7f, cy - s * 0.15f)
                    canvas.drawPath(drawPath, strokePaint)
                    drawArrowHead(canvas, cx + s * 0.25f, cy - s * 0.15f, cx - s * 0.7f, cy - s * 0.15f, headLen)
                }
            }

            NavManeuver.SHARP_LEFT, NavManeuver.SHARP_RIGHT -> {
                drawMirrored(canvas, cx, cy, maneuver == NavManeuver.SHARP_RIGHT) {
                    drawPath.reset()
                    drawPath.moveTo(cx + s * 0.3f, cy + s)
                    drawPath.lineTo(cx + s * 0.3f, cy - s * 0.45f)
                    drawPath.lineTo(cx - s * 0.6f, cy + s * 0.45f)
                    canvas.drawPath(drawPath, strokePaint)
                    drawArrowHead(canvas, cx + s * 0.3f, cy - s * 0.45f, cx - s * 0.6f, cy + s * 0.45f, headLen)
                }
            }

            NavManeuver.UTURN_LEFT, NavManeuver.UTURN_RIGHT -> {
                drawMirrored(canvas, cx, cy, maneuver == NavManeuver.UTURN_RIGHT) {
                    drawRect.set(cx - s * 0.45f, cy - s * 0.75f, cx + s * 0.45f, cy + s * 0.15f)
                    drawPath.reset()
                    drawPath.moveTo(cx + s * 0.45f, cy + s)
                    drawPath.lineTo(cx + s * 0.45f, cy - s * 0.3f)
                    drawPath.arcTo(drawRect, 0f, -180f, false)
                    drawPath.lineTo(cx - s * 0.45f, cy + s * 0.55f)
                    canvas.drawPath(drawPath, strokePaint)
                    drawArrowHead(canvas, cx - s * 0.45f, cy - s * 0.2f, cx - s * 0.45f, cy + s * 0.55f, headLen)
                }
            }

            NavManeuver.ROUNDABOUT -> {
                val ringR = s * 0.52f
                canvas.drawLine(cx, cy + s, cx, cy + ringR, strokePaint)
                canvas.drawCircle(cx, cy, ringR, strokePaint)
                drawArrowSegment(canvas, cx + ringR * 0.72f, cy - ringR * 0.62f, cx + s * 0.85f, cy - s * 0.85f, headLen * 0.85f)
                if (roundaboutExit > 0) {
                    exitTextPaint.textSize = size * 0.28f
                    val textY = cy - (exitTextPaint.descent() + exitTextPaint.ascent()) * 0.5f
                    canvas.drawText(roundaboutExit.toString(), cx, textY, exitTextPaint)
                }
            }

            NavManeuver.MERGE -> {
                canvas.drawLine(cx - s * 0.55f, cy + s, cx, cy, mutedPaint)
                drawPath.reset()
                drawPath.moveTo(cx + s * 0.55f, cy + s)
                drawPath.lineTo(cx, cy)
                drawPath.lineTo(cx, cy - s * 0.85f)
                canvas.drawPath(drawPath, strokePaint)
                drawArrowHead(canvas, cx, cy, cx, cy - s * 0.85f, headLen)
            }

            NavManeuver.KEEP_LEFT, NavManeuver.KEEP_RIGHT -> {
                drawMirrored(canvas, cx, cy, maneuver == NavManeuver.KEEP_RIGHT) {
                    canvas.drawLine(cx, cy + s, cx, cy, mutedPaint)
                    canvas.drawLine(cx, cy, cx + s * 0.55f, cy - s * 0.75f, mutedPaint)
                    drawPath.reset()
                    drawPath.moveTo(cx, cy + s)
                    drawPath.lineTo(cx, cy)
                    drawPath.lineTo(cx - s * 0.5f, cy - s * 0.8f)
                    canvas.drawPath(drawPath, strokePaint)
                    drawArrowHead(canvas, cx, cy, cx - s * 0.5f, cy - s * 0.8f, headLen)
                }
            }

            NavManeuver.EXIT_LEFT, NavManeuver.EXIT_RIGHT -> {
                drawMirrored(canvas, cx, cy, maneuver == NavManeuver.EXIT_RIGHT) {
                    canvas.drawLine(cx + s * 0.25f, cy + s, cx + s * 0.25f, cy - s * 0.9f, mutedPaint)
                    drawPath.reset()
                    drawPath.moveTo(cx + s * 0.25f, cy + s * 0.2f)
                    drawPath.lineTo(cx - s * 0.65f, cy - s * 0.65f)
                    canvas.drawPath(drawPath, strokePaint)
                    drawArrowHead(canvas, cx + s * 0.25f, cy + s * 0.2f, cx - s * 0.65f, cy - s * 0.65f, headLen)
                }
            }

            NavManeuver.ARRIVE -> {
                canvas.drawCircle(cx, cy - s * 0.15f, s * 0.52f, strokePaint)
                canvas.drawCircle(cx, cy - s * 0.15f, s * 0.19f, fillPaint)
                canvas.drawLine(cx - s * 0.45f, cy + s * 0.75f, cx + s * 0.45f, cy + s * 0.75f, strokePaint)
            }
        }
    }

    private inline fun drawMirrored(canvas: Canvas, cx: Float, cy: Float, mirror: Boolean, block: () -> Unit) {
        canvas.save()
        if (mirror) {
            canvas.scale(-1f, 1f, cx, cy)
        }
        block()
        canvas.restore()
    }

    private fun drawArrowSegment(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, headLen: Float) {
        canvas.drawLine(x1, y1, x2, y2, strokePaint)
        drawArrowHead(canvas, x1, y1, x2, y2, headLen)
    }

    private fun drawArrowHead(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, headLen: Float) {
        val angle = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble())
        val wingAngle = Math.toRadians(36.0)
        arrowHeadPath.reset()
        arrowHeadPath.moveTo(x2, y2)
        arrowHeadPath.lineTo(
            (x2 - headLen * cos(angle - wingAngle)).toFloat(),
            (y2 - headLen * sin(angle - wingAngle)).toFloat()
        )
        arrowHeadPath.moveTo(x2, y2)
        arrowHeadPath.lineTo(
            (x2 - headLen * cos(angle + wingAngle)).toFloat(),
            (y2 - headLen * sin(angle + wingAngle)).toFloat()
        )
        canvas.drawPath(arrowHeadPath, strokePaint)
    }
}
