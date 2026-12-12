package com.example.ui.testmode

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Custom Canvas progress bar showing real-time analog trigger pull (0..255).
 */
class TriggerGaugeView @JvmOverloads constructor(
  context: Context,
  attrs: AttributeSet? = null,
  defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

  private var triggerValue: Int = 0

  private companion object {
    const val COLOR_TRACK = 0xFF0D1014.toInt()
    const val COLOR_FILL = 0xFF24A148.toInt()
    const val COLOR_BORDER_IDLE = 0xFF2E3440.toInt()
    const val COLOR_BORDER_ACTIVE = 0xFF35B85B.toInt()
    const val COLOR_TICK = 0xFF252B36.toInt()
  }

  private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.FILL
    color = COLOR_TRACK
  }
  private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.FILL
    color = COLOR_FILL
  }
  private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeWidth = 1.6f
    color = COLOR_BORDER_IDLE
  }
  private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeWidth = 1.2f
    color = COLOR_TICK
  }
  private val rect = RectF()

  fun setTriggerValue(value: Int) {
    val clamped = value.coerceIn(0, 255)
    if (clamped != triggerValue) {
      triggerValue = clamped
      invalidate()
    }
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val w = width.toFloat()
    val h = height.toFloat()
    if (w <= 2f || h <= 2f) return
    val radius = h * 0.45f

    rect.set(1f, 1f, w - 1f, h - 1f)
    canvas.drawRoundRect(rect, radius, radius, trackPaint)

    val ratio = triggerValue / 255f
    if (ratio > 0f) {
      val fillW = ((w - 4f) * ratio).coerceAtLeast(h * 0.6f).coerceAtMost(w - 4f)
      rect.set(2f, 2f, 2f + fillW, h - 2f)
      canvas.drawRoundRect(rect, radius * 0.85f, radius * 0.85f, fillPaint)
    }

    for (i in 1..3) {
      val tx = w * (i * 0.25f)
      canvas.drawLine(tx, 3f, tx, h - 3f, tickPaint)
    }

    rect.set(1f, 1f, w - 1f, h - 1f)
    borderPaint.color = if (triggerValue > 0) COLOR_BORDER_ACTIVE else COLOR_BORDER_IDLE
    canvas.drawRoundRect(rect, radius, radius, borderPaint)
  }
}
