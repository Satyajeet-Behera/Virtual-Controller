package com.example.ui.testmode

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import com.example.input.AnalogProcessor
import kotlin.math.min

/**
 * Custom Canvas radar indicator displaying live analog stick deflection (-32768..32767)
 * along with the configured radial dead zone ring.
 */
class StickTelemetryView @JvmOverloads constructor(
  context: Context,
  attrs: AttributeSet? = null,
  defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

  private var normX = 0f
  private var normY = 0f
  private var deadZone = 0.10f
  private var isActive = false

  private companion object {
    const val COLOR_WELL = 0xFF0C0E12.toInt()
    const val COLOR_BORDER_IDLE = 0xFF303642.toInt()
    const val COLOR_BORDER_ACTIVE = 0xFF28A745.toInt()
    const val COLOR_GRID = 0xFF222730.toInt()
    const val COLOR_DEAD_ZONE = 0xFF3B4554.toInt()
    const val COLOR_VECTOR = 0xFF28A745.toInt()
    const val COLOR_DOT_ACTIVE = 0xFF6FF098.toInt()
    const val COLOR_DOT_IDLE = 0xFF6C7585.toInt()
  }

  private val wellPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.FILL
    color = COLOR_WELL
  }
  private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeWidth = 2f
    color = COLOR_BORDER_IDLE
  }
  private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeWidth = 1.2f
    color = COLOR_GRID
  }
  private val deadZonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeWidth = 1.4f
    color = COLOR_DEAD_ZONE
  }
  private val vectorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeWidth = 2.4f
    strokeCap = Paint.Cap.ROUND
    color = COLOR_VECTOR
  }
  private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.FILL
    color = COLOR_DOT_IDLE
  }

  fun updateAxis(axisX: Short, axisY: Short, deadZoneRatio: Float) {
    val nx = AnalogProcessor.signed16ToNormalized(axisX)
    val ny = AnalogProcessor.signed16ToNormalized(axisY)
    val active = axisX != 0.toShort() || axisY != 0.toShort()
    if (nx != normX || ny != normY || deadZoneRatio != deadZone || active != isActive) {
      normX = nx
      normY = ny
      deadZone = deadZoneRatio.coerceIn(0f, 0.45f)
      isActive = active
      invalidate()
    }
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val cx = width * 0.5f
    val cy = height * 0.5f
    val r = (min(width, height) * 0.5f - 4f).coerceAtLeast(1f)

    canvas.drawCircle(cx, cy, r, wellPaint)

    // Crosshairs
    canvas.drawLine(cx - r, cy, cx + r, cy, gridPaint)
    canvas.drawLine(cx, cy - r, cx, cy + r, gridPaint)

    // Dead zone boundary ring
    if (deadZone > 0.01f) {
      canvas.drawCircle(cx, cy, r * deadZone, deadZonePaint)
    }

    // Outer perimeter ring
    borderPaint.color = if (isActive) COLOR_BORDER_ACTIVE else COLOR_BORDER_IDLE
    canvas.drawCircle(cx, cy, r, borderPaint)

    // Moving live indicator
    val dotX = cx + normX * (r * 0.86f)
    val dotY = cy - normY * (r * 0.86f)
    if (isActive) {
      canvas.drawLine(cx, cy, dotX, dotY, vectorPaint)
    }
    dotPaint.color = if (isActive) COLOR_DOT_ACTIVE else COLOR_DOT_IDLE
    canvas.drawCircle(dotX, dotY, (r * 0.14f).coerceAtLeast(4f), dotPaint)
  }
}
