package com.example.ui.controller

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.res.ResourcesCompat
import com.example.R
import com.example.input.ControllerState
import com.example.input.ControllerStateStore
import com.example.input.XboxButton
import com.example.settings.ControllerSettings
import kotlin.math.abs

/**
 * Custom Canvas-rendered Xbox Series X|S virtual touchscreen controller.
 *
 * Features:
 * - Matte obsidian hardware surface with subtle surface gradients, specular bevels, and shadows.
 * - Full 10-finger multitouch tracking via [MultitouchEngine] with zero allocation on touch/draw.
 * - Immediate logical [ControllerState] updates; smooth visual return animations never delay input.
 * - Idle-zero rendering: redraws only on touch input or active spring-return settling.
 */
class XboxControllerView @JvmOverloads constructor(
  context: Context,
  attrs: AttributeSet? = null,
  defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

  val geometry = ControllerGeometry()
  val multitouchEngine = MultitouchEngine(geometry)

  private val hapticEngine = HapticEngine(context)
  private var stateStore: ControllerStateStore? = null

  private var safeLeft = 0
  private var safeTop = 0
  private var safeRight = 0
  private var safeBottom = 0
  private var compactMode = false

  // Smooth visual stick animation state (does NOT delay logical ControllerState)
  private var animLeftStickX = 0f
  private var animLeftStickY = 0f
  private var animRightStickX = 0f
  private var animRightStickY = 0f
  private var animLeftTrigger = 0f
  private var animRightTrigger = 0f
  private var isAnimating = false

  // Fonts loaded once
  private val displayTypeface: Typeface =
    runCatching { ResourcesCompat.getFont(context, R.font.space_grotesk) }.getOrNull()
      ?: Typeface.SANS_SERIF
  private val monoTypeface: Typeface =
    runCatching { ResourcesCompat.getFont(context, R.font.jetbrains_mono) }.getOrNull()
      ?: Typeface.MONOSPACE

  // Pre-allocated Paints (zero allocation during onDraw)
  private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
  private val chassisPaint = Paint(Paint.ANTI_ALIAS_FLAG)
  private val chassisStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    color = COLOR_CHASSIS_STROKE
  }
  private val chassisShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.FILL
    color = COLOR_CHASSIS_SHADOW
  }
  private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
  private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
  private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    textAlign = Paint.Align.CENTER
    typeface = Typeface.create(displayTypeface, Typeface.BOLD)
  }
  private val monoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    textAlign = Paint.Align.CENTER
    typeface = monoTypeface
  }

  // Reusable scratch rects & paths
  private val chassisPath = Path()
  private val scratchRect = RectF()
  private val scratchPath = Path()
  private val drawRect = RectF()

  // Cached shaders updated only in onSizeChanged
  private var bgShader: LinearGradient? = null
  private var chassisShader: LinearGradient? = null
  private var leftGateShader: RadialGradient? = null
  private var rightGateShader: RadialGradient? = null
  private var dpadDishShader: RadialGradient? = null

  private val animationRunnable: Runnable = object : Runnable {
    override fun run() {
      var stillMoving = false
      val ease = 0.34f

      val targetLsX = multitouchEngine.visualLeftStickX
      val targetLsY = multitouchEngine.visualLeftStickY
      val targetRsX = multitouchEngine.visualRightStickX
      val targetRsY = multitouchEngine.visualRightStickY
      val targetLt = multitouchEngine.leftTrigger / 255f
      val targetRt = multitouchEngine.rightTrigger / 255f

      animLeftStickX += (targetLsX - animLeftStickX) * ease
      animLeftStickY += (targetLsY - animLeftStickY) * ease
      animRightStickX += (targetRsX - animRightStickX) * ease
      animRightStickY += (targetRsY - animRightStickY) * ease
      animLeftTrigger += (targetLt - animLeftTrigger) * 0.45f
      animRightTrigger += (targetRt - animRightTrigger) * 0.45f

      if (abs(targetLsX - animLeftStickX) > 0.004f || abs(targetLsY - animLeftStickY) > 0.004f) {
        stillMoving = true
      } else {
        animLeftStickX = targetLsX
        animLeftStickY = targetLsY
      }

      if (abs(targetRsX - animRightStickX) > 0.004f || abs(targetRsY - animRightStickY) > 0.004f) {
        stillMoving = true
      } else {
        animRightStickX = targetRsX
        animRightStickY = targetRsY
      }

      if (abs(targetLt - animLeftTrigger) > 0.004f || abs(targetRt - animRightTrigger) > 0.004f) {
        stillMoving = true
      } else {
        animLeftTrigger = targetLt
        animRightTrigger = targetRt
      }

      invalidate()
      if (stillMoving) {
        postOnAnimation(this)
      } else {
        isAnimating = false
      }
    }
  }

  init {
    isClickable = true
    isFocusable = true
    contentDescription = context.getString(R.string.cd_controller_surface)
  }

  fun attachStateStore(store: ControllerStateStore) {
    stateStore = store
    publishCurrentState()
  }

  fun applySettings(settings: ControllerSettings) {
    multitouchEngine.settings = settings
    hapticEngine.enabled = settings.hapticsEnabled
  }

  fun setCompactDiagnosticMode(compact: Boolean) {
    if (compactMode != compact) {
      compactMode = compact
      relayoutGeometry()
      invalidate()
    }
  }

  fun updateSafeInsets(left: Int, top: Int, right: Int, bottom: Int) {
    if (safeLeft != left || safeTop != top || safeRight != right || safeBottom != bottom) {
      safeLeft = left
      safeTop = top
      safeRight = right
      safeBottom = bottom
      relayoutGeometry()
      invalidate()
    }
  }

  fun resetAllInputs() {
    multitouchEngine.resetAll()
    publishCurrentState()
    kickAnimationLoop()
    invalidate()
  }

  fun currentStateSnapshot(): ControllerState = multitouchEngine.snapshot()

  override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
    super.onSizeChanged(w, h, oldw, oldh)
    relayoutGeometry()
  }

  private fun relayoutGeometry() {
    if (width <= 0 || height <= 0) return
    geometry.layout(width, height, safeLeft, safeTop, safeRight, safeBottom, compactMode)
    buildChassisSilhouette(geometry.playBounds)

    bgShader = LinearGradient(
      0f, 0f, 0f, height.toFloat(),
      intArrayOf(COLOR_BG_TOP, COLOR_BG_MID, COLOR_BG_BOTTOM),
      floatArrayOf(0f, 0.55f, 1f),
      Shader.TileMode.CLAMP
    )
    bgPaint.shader = bgShader

    chassisShader = LinearGradient(
      0f, geometry.playBounds.top + geometry.playBounds.height() * 0.16f,
      0f, geometry.playBounds.bottom,
      intArrayOf(COLOR_CHASSIS_TOP, COLOR_CHASSIS_MID, COLOR_CHASSIS_BOTTOM),
      floatArrayOf(0f, 0.45f, 1f),
      Shader.TileMode.CLAMP
    )
    chassisPaint.shader = chassisShader
    chassisStrokePaint.strokeWidth = (geometry.unit * 0.0042f).coerceAtLeast(1.5f)

    leftGateShader = RadialGradient(
      geometry.leftStick.cx,
      geometry.leftStick.cy,
      geometry.leftStick.radius.coerceAtLeast(1f),
      intArrayOf(COLOR_WELL_DEEP, COLOR_WELL_MID, COLOR_WELL_RIM),
      floatArrayOf(0f, 0.78f, 1f),
      Shader.TileMode.CLAMP
    )
    rightGateShader = RadialGradient(
      geometry.rightStick.cx,
      geometry.rightStick.cy,
      geometry.rightStick.radius.coerceAtLeast(1f),
      intArrayOf(COLOR_WELL_DEEP, COLOR_WELL_MID, COLOR_WELL_RIM),
      floatArrayOf(0f, 0.78f, 1f),
      Shader.TileMode.CLAMP
    )
    dpadDishShader = RadialGradient(
      geometry.dpad.cx,
      geometry.dpad.cy,
      geometry.dpad.radius.coerceAtLeast(1f),
      intArrayOf(COLOR_DPAD_CENTER, COLOR_DPAD_MID, COLOR_DPAD_RIM),
      floatArrayOf(0f, 0.72f, 1f),
      Shader.TileMode.CLAMP
    )
  }

  @SuppressLint("ClickableViewAccessibility")
  override fun onTouchEvent(event: MotionEvent): Boolean {
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
        val index = event.actionIndex
        val pointerId = event.getPointerId(index)
        val x = event.getX(index)
        val y = event.getY(index)
        val target = multitouchEngine.onPointerDown(pointerId, x, y)
        if (target != ControlTarget.NONE) {
          parent?.requestDisallowInterceptTouchEvent(true)
          // Publish logical controller state FIRST so USB/Bluetooth writer threads wake immediately.
          publishCurrentState()
          syncImmediateVisuals()
          invalidate()
          triggerHapticsForTarget(target)
        }
      }

      MotionEvent.ACTION_MOVE -> {
        val count = event.pointerCount
        for (i in 0 until count) {
          val pointerId = event.getPointerId(i)
          multitouchEngine.onPointerMove(pointerId, event.getX(i), event.getY(i))
        }
        val prevButtons = multitouchEngine.buttonsMask
        if (multitouchEngine.commitMoveBatch()) {
          publishCurrentState()
          syncImmediateVisuals()
          invalidate()
          // Light tactile feedback when thumb rolls onto a new face button or D-pad direction.
          if (multitouchEngine.buttonsMask != prevButtons && multitouchEngine.buttonsMask != 0) {
            hapticEngine.triggerLightTick(this)
          }
        }
      }

      MotionEvent.ACTION_POINTER_UP -> {
        val index = event.actionIndex
        val pointerId = event.getPointerId(index)
        multitouchEngine.onPointerUp(pointerId)
        publishCurrentState()
        kickAnimationLoop()
        invalidate()
      }

      MotionEvent.ACTION_UP -> {
        val index = event.actionIndex
        val pointerId = event.getPointerId(index)
        multitouchEngine.onPointerUp(pointerId)
        // Safety sweep: ACTION_UP ends the entire gesture; ensure zero lingering slots.
        if (multitouchEngine.activePointerCount() > 0) {
          multitouchEngine.resetAll()
        }
        publishCurrentState()
        kickAnimationLoop()
        invalidate()
      }

      MotionEvent.ACTION_CANCEL -> {
        multitouchEngine.resetAll()
        publishCurrentState()
        kickAnimationLoop()
        invalidate()
      }
    }
    return true
  }

  override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
    super.onWindowFocusChanged(hasWindowFocus)
    if (!hasWindowFocus && multitouchEngine.activePointerCount() > 0) {
      resetAllInputs()
    }
  }

  override fun onDetachedFromWindow() {
    removeCallbacks(animationRunnable)
    isAnimating = false
    if (multitouchEngine.activePointerCount() > 0) {
      multitouchEngine.resetAll()
      publishCurrentState()
    }
    super.onDetachedFromWindow()
  }

  private fun triggerHapticsForTarget(target: Int) {
    when (target) {
      ControlTarget.BTN_GUIDE, ControlTarget.L3, ControlTarget.R3 ->
        hapticEngine.triggerButtonPress(this, heavy = true)
      ControlTarget.LEFT_STICK, ControlTarget.RIGHT_STICK, ControlTarget.LT, ControlTarget.RT ->
        hapticEngine.triggerLightTick(this)
      else ->
        hapticEngine.triggerButtonPress(this, heavy = false)
    }
  }

  private fun syncImmediateVisuals() {
    if (multitouchEngine.isLeftStickActive) {
      animLeftStickX = multitouchEngine.visualLeftStickX
      animLeftStickY = multitouchEngine.visualLeftStickY
    }
    if (multitouchEngine.isRightStickActive) {
      animRightStickX = multitouchEngine.visualRightStickX
      animRightStickY = multitouchEngine.visualRightStickY
    }
    if (multitouchEngine.isLeftTriggerActive) {
      animLeftTrigger = multitouchEngine.leftTrigger / 255f
    }
    if (multitouchEngine.isRightTriggerActive) {
      animRightTrigger = multitouchEngine.rightTrigger / 255f
    }
  }

  private fun kickAnimationLoop() {
    if (!isAnimating) {
      isAnimating = true
      postOnAnimation(animationRunnable)
    }
  }

  private fun publishCurrentState() {
    stateStore?.publishState(
      buttons = multitouchEngine.buttonsMask,
      leftStickX = multitouchEngine.leftStickX,
      leftStickY = multitouchEngine.leftStickY,
      rightStickX = multitouchEngine.rightStickX,
      rightStickY = multitouchEngine.rightStickY,
      leftTrigger = multitouchEngine.leftTrigger,
      rightTrigger = multitouchEngine.rightTrigger,
      guidePressed = multitouchEngine.guidePressed
    )
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    if (width <= 0 || height <= 0) return

    // 1. Premium dark obsidian backdrop
    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

    // 2. Sculpted matte-black Xbox chassis silhouette
    canvas.save()
    canvas.translate(0f, geometry.unit * 0.014f)
    canvas.drawPath(chassisPath, chassisShadowPaint)
    canvas.restore()
    canvas.drawPath(chassisPath, chassisPaint)
    canvas.drawPath(chassisPath, chassisStrokePaint)

    // Subtle debossed brand marking in lower center when not in compact diagnostic mode
    if (!compactMode) {
      drawCenterHardwareMarkings(canvas)
    }

    // 3. Analog Triggers (LT & RT)
    drawAnalogTrigger(
      canvas = canvas,
      rect = geometry.ltRect,
      label = "LT",
      rawValue = multitouchEngine.leftTrigger,
      visualPull = animLeftTrigger,
      isLeft = true
    )
    drawAnalogTrigger(
      canvas = canvas,
      rect = geometry.rtRect,
      label = "RT",
      rawValue = multitouchEngine.rightTrigger,
      visualPull = animRightTrigger,
      isLeft = false
    )

    // 4. Shoulder Bumpers (LB & RB)
    drawBumper(
      canvas = canvas,
      rect = geometry.lbRect,
      label = "LB",
      pressed = multitouchEngine.isButtonPressed(XboxButton.LB)
    )
    drawBumper(
      canvas = canvas,
      rect = geometry.rbRect,
      label = "RB",
      pressed = multitouchEngine.isButtonPressed(XboxButton.RB)
    )

    // 5. Analog Sticks (Left & Right)
    drawAnalogStick(
      canvas = canvas,
      zone = geometry.leftStick,
      gateShader = leftGateShader,
      normX = animLeftStickX,
      normY = animLeftStickY,
      active = multitouchEngine.isLeftStickActive,
      clickPressed = multitouchEngine.isButtonPressed(XboxButton.L3)
    )
    drawAnalogStick(
      canvas = canvas,
      zone = geometry.rightStick,
      gateShader = rightGateShader,
      normX = animRightStickX,
      normY = animRightStickY,
      active = multitouchEngine.isRightStickActive,
      clickPressed = multitouchEngine.isButtonPressed(XboxButton.R3)
    )

    // 6. Stick Click Buttons (L3 & R3)
    drawStickClickButton(
      canvas = canvas,
      zone = geometry.l3,
      label = "L3",
      pressed = multitouchEngine.isButtonPressed(XboxButton.L3)
    )
    drawStickClickButton(
      canvas = canvas,
      zone = geometry.r3,
      label = "R3",
      pressed = multitouchEngine.isButtonPressed(XboxButton.R3)
    )

    // 7. Faceted Xbox Series X|S Hybrid Dish D-Pad
    drawFacetedDpad(canvas)

    // 8. Center Controls (Xbox Guide, View, Menu)
    drawGuideButton(canvas, multitouchEngine.guidePressed)
    drawViewButton(canvas, multitouchEngine.isButtonPressed(XboxButton.VIEW))
    drawMenuButton(canvas, multitouchEngine.isButtonPressed(XboxButton.MENU))

    // 9. Face Buttons (A, B, X, Y) in standard Xbox diamond
    drawFaceButton(canvas, geometry.btnY, "Y", COLOR_ACCENT_Y, multitouchEngine.isButtonPressed(XboxButton.Y))
    drawFaceButton(canvas, geometry.btnX, "X", COLOR_ACCENT_X, multitouchEngine.isButtonPressed(XboxButton.X))
    drawFaceButton(canvas, geometry.btnB, "B", COLOR_ACCENT_B, multitouchEngine.isButtonPressed(XboxButton.B))
    drawFaceButton(canvas, geometry.btnA, "A", COLOR_ACCENT_A, multitouchEngine.isButtonPressed(XboxButton.A))
  }

  private fun drawCenterHardwareMarkings(canvas: Canvas) {
    val cx = geometry.playBounds.centerX()
    val y = geometry.playBounds.top + geometry.playBounds.height() * 0.72f
    textPaint.color = COLOR_BRAND_TITLE
    textPaint.textSize = geometry.unit * 0.032f
    textPaint.letterSpacing = 0.22f
    canvas.drawText("BOND PAD", cx, y, textPaint)
    textPaint.letterSpacing = 0f

    monoPaint.color = COLOR_BRAND_SUB
    monoPaint.textSize = geometry.unit * 0.020f
    canvas.drawText("SERIES X|S LAYOUT", cx, y + geometry.unit * 0.036f, monoPaint)
  }

  private fun buildChassisSilhouette(bounds: RectZone) {
    val left = bounds.left
    val top = bounds.top
    val right = bounds.right
    val bottom = bounds.bottom
    val w = bounds.width()
    val h = bounds.height()
    val cx = left + w * 0.5f
    val topShoulderY = top + h * 0.19f
    val topCenterY = top + h * 0.24f
    val gripOuterBottomX = left + w * 0.018f
    val gripBottomY = bottom - h * 0.03f
    val innerArchTopY = bottom - h * 0.22f

    chassisPath.reset()
    chassisPath.moveTo(cx - w * 0.14f, topCenterY)
    chassisPath.lineTo(cx + w * 0.14f, topCenterY)
    chassisPath.cubicTo(
      cx + w * 0.25f, topCenterY,
      right - w * 0.16f, topShoulderY,
      right - w * 0.055f, top + h * 0.27f
    )
    chassisPath.cubicTo(
      right - w * 0.015f, top + h * 0.42f,
      right - w * 0.010f, bottom - h * 0.24f,
      right - w * 0.045f, gripBottomY
    )
    chassisPath.cubicTo(
      right - w * 0.12f, bottom + h * 0.01f,
      right - w * 0.21f, bottom - h * 0.04f,
      right - w * 0.26f, innerArchTopY
    )
    chassisPath.cubicTo(
      cx + w * 0.14f, innerArchTopY - h * 0.04f,
      cx - w * 0.14f, innerArchTopY - h * 0.04f,
      left + w * 0.26f, innerArchTopY
    )
    chassisPath.cubicTo(
      left + w * 0.21f, bottom - h * 0.04f,
      left + w * 0.12f, bottom + h * 0.01f,
      left + w * 0.045f, gripBottomY
    )
    chassisPath.cubicTo(
      gripOuterBottomX, bottom - h * 0.24f,
      left + w * 0.015f, top + h * 0.42f,
      left + w * 0.055f, top + h * 0.27f
    )
    chassisPath.cubicTo(
      left + w * 0.16f, topShoulderY,
      cx - w * 0.25f, topCenterY,
      cx - w * 0.14f, topCenterY
    )
    chassisPath.close()
  }

  private fun drawAnalogTrigger(
    canvas: Canvas,
    rect: RectZone,
    label: String,
    rawValue: Int,
    visualPull: Float,
    isLeft: Boolean
  ) {
    val corner = rect.height() * 0.42f
    val active = rawValue > 0

    // Outer recessed drop shadow
    scratchRect.set(rect.left, rect.top + 3f, rect.right, rect.bottom + 4f)
    fillPaint.shader = null
    fillPaint.color = COLOR_SHADOW_88
    canvas.drawRoundRect(scratchRect, corner, corner, fillPaint)

    // Matte dark trigger housing
    drawRect.set(rect.left, rect.top, rect.right, rect.bottom)
    fillPaint.color = if (active) COLOR_TRIG_ACTIVE_BG else COLOR_TRIG_IDLE_BG
    canvas.drawRoundRect(drawRect, corner, corner, fillPaint)

    // Analog pressure progress fill along inward direction
    val inset = rect.height() * 0.14f
    val innerLeft = rect.left + inset
    val innerTop = rect.top + inset
    val innerRight = rect.right - inset
    val innerBottom = rect.bottom - inset
    val innerWidth = (innerRight - innerLeft).coerceAtLeast(1f)
    val innerCorner = (innerBottom - innerTop) * 0.38f

    // Subtle track trough
    scratchRect.set(innerLeft, innerTop, innerRight, innerBottom)
    fillPaint.color = COLOR_TRIG_TROUGH
    canvas.drawRoundRect(scratchRect, innerCorner, innerCorner, fillPaint)

    // Subtle graduation ticks (25%, 50%, 75%)
    strokePaint.color = COLOR_TRIG_TICK
    strokePaint.strokeWidth = 1.5f
    for (step in 1..3) {
      val tx = innerLeft + innerWidth * (step * 0.25f)
      canvas.drawLine(tx, innerTop + 4f, tx, innerBottom - 4f, strokePaint)
    }

    // Active continuous analog fill bar
    if (visualPull > 0.005f) {
      val fillW = innerWidth * visualPull.coerceIn(0f, 1f)
      if (isLeft) {
        scratchRect.set(innerLeft, innerTop, innerLeft + fillW, innerBottom)
      } else {
        scratchRect.set(innerRight - fillW, innerTop, innerRight, innerBottom)
      }
      fillPaint.color = COLOR_TRIG_FILL
      canvas.drawRoundRect(scratchRect, innerCorner, innerCorner, fillPaint)

      // Crisp metallic thumb-grip edge line at current analog position
      val handleX = if (isLeft) innerLeft + fillW else innerRight - fillW
      strokePaint.color = COLOR_TRIG_EDGE
      strokePaint.strokeWidth = (geometry.unit * 0.006f).coerceAtLeast(2.5f)
      canvas.drawLine(handleX, innerTop + 2f, handleX, innerBottom - 2f, strokePaint)
    }

    // Beveled housing border
    strokePaint.color = if (active) COLOR_XBOX_GREEN_BORDER else COLOR_BORDER_IDLE
    strokePaint.strokeWidth = (geometry.unit * 0.004f).coerceAtLeast(1.5f)
    canvas.drawRoundRect(drawRect, corner, corner, strokePaint)

    // Label + live analog value readout (0..255)
    val textY = rect.centerY() + (geometry.unit * 0.013f)
    textPaint.textSize = geometry.unit * 0.036f
    textPaint.color = if (active) COLOR_TEXT_BRIGHT else COLOR_TEXT_MUTED
    monoPaint.textSize = geometry.unit * 0.028f
    monoPaint.color = if (active) COLOR_TEXT_GREEN else COLOR_TEXT_DIM

    if (isLeft) {
      canvas.drawText(label, rect.left + rect.width() * 0.20f, textY, textPaint)
      canvas.drawText(rawValue.toString(), rect.right - rect.width() * 0.20f, textY, monoPaint)
    } else {
      canvas.drawText(rawValue.toString(), rect.left + rect.width() * 0.20f, textY, monoPaint)
      canvas.drawText(label, rect.right - rect.width() * 0.20f, textY, textPaint)
    }
  }

  private fun drawBumper(canvas: Canvas, rect: RectZone, label: String, pressed: Boolean) {
    val corner = rect.height() * 0.46f
    val pressOffset = if (pressed) geometry.unit * 0.006f else 0f

    if (!pressed) {
      scratchRect.set(rect.left, rect.top + 3.5f, rect.right, rect.bottom + 4.5f)
      fillPaint.shader = null
      fillPaint.color = COLOR_SHADOW_88
      canvas.drawRoundRect(scratchRect, corner, corner, fillPaint)
    }

    scratchRect.set(rect.left, rect.top + pressOffset, rect.right, rect.bottom + pressOffset)
    fillPaint.color = if (pressed) COLOR_BTN_PRESSED_BG else COLOR_BUMPER_IDLE_BG
    canvas.drawRoundRect(scratchRect, corner, corner, fillPaint)

    // Top subtle highlight lip
    if (!pressed) {
      strokePaint.color = COLOR_BUMPER_LIP
      strokePaint.strokeWidth = 1.5f
      canvas.drawLine(
        scratchRect.left + corner * 0.6f,
        scratchRect.top + 1.5f,
        scratchRect.right - corner * 0.6f,
        scratchRect.top + 1.5f,
        strokePaint
      )
    }

    strokePaint.color = if (pressed) COLOR_XBOX_GREEN_BORDER else COLOR_BORDER_BUMPER
    strokePaint.strokeWidth = (geometry.unit * 0.004f).coerceAtLeast(1.5f)
    canvas.drawRoundRect(scratchRect, corner, corner, strokePaint)

    textPaint.textSize = geometry.unit * 0.036f
    textPaint.color = if (pressed) Color.WHITE else COLOR_TEXT_BUMPER
    canvas.drawText(label, scratchRect.centerX(), scratchRect.centerY() + textPaint.textSize * 0.35f, textPaint)
  }

  private fun drawAnalogStick(
    canvas: Canvas,
    zone: CircleZone,
    gateShader: RadialGradient?,
    normX: Float,
    normY: Float,
    active: Boolean,
    clickPressed: Boolean
  ) {
    val cx = zone.cx
    val cy = zone.cy
    val r = zone.radius

    // 1. Recessed circular gate well
    fillPaint.shader = gateShader
    canvas.drawCircle(cx, cy, r, fillPaint)
    fillPaint.shader = null

    // Outer chamfer ring
    strokePaint.color = if (active || clickPressed) COLOR_XBOX_GREEN_BORDER else COLOR_STICK_RING_IDLE
    strokePaint.strokeWidth = (geometry.unit * 0.0045f).coerceAtLeast(1.8f)
    canvas.drawCircle(cx, cy, r, strokePaint)

    // Subtle cardinal micro-ticks inside gate rim
    strokePaint.color = COLOR_STICK_TICK
    strokePaint.strokeWidth = 1.5f
    val tickIn = r * 0.86f
    val tickOut = r * 0.96f
    canvas.drawLine(cx, cy - tickOut, cx, cy - tickIn, strokePaint)
    canvas.drawLine(cx, cy + tickIn, cx, cy + tickOut, strokePaint)
    canvas.drawLine(cx - tickOut, cy, cx - tickIn, cy, strokePaint)
    canvas.drawLine(cx + tickIn, cy, cx + tickOut, cy, strokePaint)

    // 2. Thumbstick shaft + concave cap position
    val maxTravel = r * 0.50f
    val capX = cx + normX * maxTravel
    val capY = cy - normY * maxTravel // +Y up -> screen -Y
    val capR = r * (if (clickPressed) 0.56f else 0.59f)

    // Directional drop shadow cast into well
    fillPaint.color = COLOR_SHADOW_9A
    canvas.drawCircle(capX + r * 0.04f, capY + r * 0.07f, capR * 1.03f, fillPaint)

    // Stick neck connecting center to cap
    strokePaint.color = COLOR_STICK_NECK
    strokePaint.strokeWidth = capR * 0.48f
    strokePaint.strokeCap = Paint.Cap.ROUND
    canvas.drawLine(cx, cy, capX, capY, strokePaint)

    // Outer textured rubber grip collar
    fillPaint.color = if (active) COLOR_STICK_COLLAR_ACTIVE else COLOR_STICK_COLLAR_IDLE
    canvas.drawCircle(capX, capY, capR, fillPaint)

    strokePaint.color = if (active) COLOR_STICK_RIM_ACTIVE else COLOR_STICK_RIM_IDLE
    strokePaint.strokeWidth = (geometry.unit * 0.005f).coerceAtLeast(1.8f)
    canvas.drawCircle(capX, capY, capR, strokePaint)

    // Recessed concave thumb dish
    val dishR = capR * 0.72f
    fillPaint.color = COLOR_STICK_DISH
    canvas.drawCircle(capX, capY, dishR, fillPaint)

    // Specular concave inner bevel highlight
    strokePaint.color = COLOR_STICK_DISH_BEVEL
    strokePaint.strokeWidth = 1.5f
    canvas.drawCircle(capX, capY, dishR, strokePaint)

    // Subtle concentric grip ring
    strokePaint.color = COLOR_STICK_GRIP_RING
    strokePaint.strokeWidth = 1.2f
    canvas.drawCircle(capX, capY, capR * 0.86f, strokePaint)
  }

  private fun drawStickClickButton(canvas: Canvas, zone: CircleZone, label: String, pressed: Boolean) {
    val cx = zone.cx
    val cy = zone.cy + (if (pressed) 2f else 0f)
    val r = zone.radius * (if (pressed) 0.94f else 1f)

    if (!pressed) {
      fillPaint.shader = null
      fillPaint.color = COLOR_SHADOW_80
      canvas.drawCircle(cx, cy + 3.5f, r, fillPaint)
    }

    fillPaint.shader = null
    fillPaint.color = if (pressed) COLOR_CLICK_PRESSED_BG else COLOR_DISC_IDLE_BG
    canvas.drawCircle(cx, cy, r, fillPaint)

    strokePaint.color = if (pressed) COLOR_XBOX_GREEN_BRIGHT else COLOR_BORDER_CLICK
    strokePaint.strokeWidth = (geometry.unit * 0.004f).coerceAtLeast(1.5f)
    canvas.drawCircle(cx, cy, r, strokePaint)

    textPaint.textSize = r * 0.66f
    textPaint.color = if (pressed) COLOR_CLICK_TEXT_ACTIVE else COLOR_CLICK_TEXT_IDLE
    canvas.drawText(label, cx, cy + textPaint.textSize * 0.35f, textPaint)
  }

  private fun drawFacetedDpad(canvas: Canvas) {
    val cx = geometry.dpad.cx
    val cy = geometry.dpad.cy
    val r = geometry.dpad.radius

    val up = multitouchEngine.isButtonPressed(XboxButton.DPAD_UP)
    val down = multitouchEngine.isButtonPressed(XboxButton.DPAD_DOWN)
    val left = multitouchEngine.isButtonPressed(XboxButton.DPAD_LEFT)
    val right = multitouchEngine.isButtonPressed(XboxButton.DPAD_RIGHT)
    val anyPressed = up || down || left || right

    // Outer recessed circular well
    fillPaint.shader = null
    fillPaint.color = COLOR_DPAD_WELL
    canvas.drawCircle(cx, cy, r * 1.05f, fillPaint)

    // Faceted hybrid dish body (Xbox Series X|S style)
    fillPaint.shader = dpadDishShader
    canvas.drawCircle(cx, cy, r, fillPaint)
    fillPaint.shader = null

    // Subtle faceted diagonal sector bevel lines
    strokePaint.color = COLOR_DPAD_BEVEL
    strokePaint.strokeWidth = 1.5f
    val diag = r * 0.68f
    canvas.drawLine(cx - diag, cy - diag, cx + diag, cy + diag, strokePaint)
    canvas.drawLine(cx - diag, cy + diag, cx + diag, cy - diag, strokePaint)

    // Highlight active diagonal wedges if diagonals are pressed
    fillPaint.color = COLOR_DPAD_DIAG_GLOW
    if (up && left) canvas.drawCircle(cx - r * 0.48f, cy - r * 0.48f, r * 0.24f, fillPaint)
    if (up && right) canvas.drawCircle(cx + r * 0.48f, cy - r * 0.48f, r * 0.24f, fillPaint)
    if (down && left) canvas.drawCircle(cx - r * 0.48f, cy + r * 0.48f, r * 0.24f, fillPaint)
    if (down && right) canvas.drawCircle(cx + r * 0.48f, cy + r * 0.48f, r * 0.24f, fillPaint)

    // Raised cardinal cross arms
    val armHalfW = r * 0.22f
    val armLen = r * 0.88f
    val armCorner = r * 0.09f

    // Base cross shadow
    fillPaint.color = COLOR_SHADOW_75
    scratchRect.set(cx - armHalfW, cy - armLen + 3f, cx + armHalfW, cy + armLen + 3f)
    canvas.drawRoundRect(scratchRect, armCorner, armCorner, fillPaint)
    scratchRect.set(cx - armLen, cy - armHalfW + 3f, cx + armLen, cy + armHalfW + 3f)
    canvas.drawRoundRect(scratchRect, armCorner, armCorner, fillPaint)

    // Base matte cross
    fillPaint.color = COLOR_DPAD_CROSS
    scratchRect.set(cx - armHalfW, cy - armLen, cx + armHalfW, cy + armLen)
    canvas.drawRoundRect(scratchRect, armCorner, armCorner, fillPaint)
    scratchRect.set(cx - armLen, cy - armHalfW, cx + armLen, cy + armHalfW)
    canvas.drawRoundRect(scratchRect, armCorner, armCorner, fillPaint)

    // Active cardinal arm highlights
    if (up) {
      fillPaint.color = COLOR_DPAD_ARM_ACTIVE
      scratchRect.set(cx - armHalfW, cy - armLen, cx + armHalfW, cy - armHalfW * 0.4f)
      canvas.drawRoundRect(scratchRect, armCorner, armCorner, fillPaint)
    }
    if (down) {
      fillPaint.color = COLOR_DPAD_ARM_ACTIVE
      scratchRect.set(cx - armHalfW, cy + armHalfW * 0.4f, cx + armHalfW, cy + armLen)
      canvas.drawRoundRect(scratchRect, armCorner, armCorner, fillPaint)
    }
    if (left) {
      fillPaint.color = COLOR_DPAD_ARM_ACTIVE
      scratchRect.set(cx - armLen, cy - armHalfW, cx - armHalfW * 0.4f, cy + armHalfW)
      canvas.drawRoundRect(scratchRect, armCorner, armCorner, fillPaint)
    }
    if (right) {
      fillPaint.color = COLOR_DPAD_ARM_ACTIVE
      scratchRect.set(cx + armHalfW * 0.4f, cy - armHalfW, cx + armLen, cy + armHalfW)
      canvas.drawRoundRect(scratchRect, armCorner, armCorner, fillPaint)
    }

    // Center pivot dimple
    fillPaint.color = COLOR_DPAD_PIVOT
    canvas.drawCircle(cx, cy, r * 0.16f, fillPaint)

    // Crisp outer dish rim
    strokePaint.color = if (anyPressed) COLOR_XBOX_GREEN_BORDER else COLOR_BORDER_CLICK
    strokePaint.strokeWidth = (geometry.unit * 0.0042f).coerceAtLeast(1.6f)
    canvas.drawCircle(cx, cy, r, strokePaint)

    // Subtle directional chevron ticks
    drawDpadChevron(canvas, cx, cy - r * 0.64f, 0f, r * 0.10f, up)
    drawDpadChevron(canvas, cx, cy + r * 0.64f, 180f, r * 0.10f, down)
    drawDpadChevron(canvas, cx - r * 0.64f, cy, -90f, r * 0.10f, left)
    drawDpadChevron(canvas, cx + r * 0.64f, cy, 90f, r * 0.10f, right)
  }

  private fun drawDpadChevron(
    canvas: Canvas,
    x: Float,
    y: Float,
    rotationDeg: Float,
    size: Float,
    active: Boolean
  ) {
    canvas.save()
    canvas.translate(x, y)
    canvas.rotate(rotationDeg)
    scratchPath.reset()
    scratchPath.moveTo(-size, size * 0.45f)
    scratchPath.lineTo(0f, -size * 0.55f)
    scratchPath.lineTo(size, size * 0.45f)
    strokePaint.color = if (active) COLOR_CHEVRON_ACTIVE else COLOR_CHEVRON_IDLE
    strokePaint.strokeWidth = (geometry.unit * 0.004f).coerceAtLeast(1.8f)
    strokePaint.strokeCap = Paint.Cap.ROUND
    strokePaint.strokeJoin = Paint.Join.ROUND
    canvas.drawPath(scratchPath, strokePaint)
    canvas.restore()
  }

  private fun drawFaceButton(
    canvas: Canvas,
    zone: CircleZone,
    label: String,
    accentColor: Int,
    pressed: Boolean
  ) {
    val cx = zone.cx
    val cy = zone.cy + (if (pressed) geometry.unit * 0.006f else 0f)
    val r = zone.radius * (if (pressed) 0.94f else 1f)

    // Drop shadow beneath dome
    if (!pressed) {
      fillPaint.shader = null
      fillPaint.color = COLOR_SHADOW_A0
      canvas.drawCircle(cx, cy + geometry.unit * 0.011f, r * 1.03f, fillPaint)
    }

    // Recessed bezel ring
    fillPaint.shader = null
    fillPaint.color = COLOR_FACE_BEZEL
    canvas.drawCircle(cx, cy, r * 1.07f, fillPaint)

    // Glossy obsidian dome body (Xbox Series X|S style: dark dome + colored letter)
    fillPaint.color = if (pressed) COLOR_FACE_DOME_PRESSED else COLOR_FACE_DOME_IDLE
    canvas.drawCircle(cx, cy, r, fillPaint)

    // Subtle top specular reflection arc
    if (!pressed) {
      fillPaint.color = COLOR_FACE_SPECULAR
      scratchRect.set(cx - r * 0.68f, cy - r * 0.84f, cx + r * 0.68f, cy - r * 0.14f)
      canvas.drawOval(scratchRect, fillPaint)
    }

    // Rim highlight (accented on press)
    strokePaint.color = if (pressed) accentColor else COLOR_FACE_RIM_IDLE
    strokePaint.strokeWidth = (geometry.unit * (if (pressed) 0.006f else 0.0038f)).coerceAtLeast(1.8f)
    canvas.drawCircle(cx, cy, r, strokePaint)

    // Crisp colored Xbox glyph
    textPaint.textSize = r * 1.06f
    textPaint.color = accentColor
    canvas.drawText(label, cx, cy + textPaint.textSize * 0.36f, textPaint)
  }

  private fun drawGuideButton(canvas: Canvas, pressed: Boolean) {
    val cx = geometry.btnGuide.cx
    val cy = geometry.btnGuide.cy + (if (pressed) 2f else 0f)
    val r = geometry.btnGuide.radius * (if (pressed) 0.95f else 1f)

    // Subtle recessed surround
    fillPaint.shader = null
    fillPaint.color = COLOR_GUIDE_SURROUND
    canvas.drawCircle(cx, cy, r * 1.12f, fillPaint)

    // Subtle Xbox green halo ONLY when pressed (no cheap neon glow everywhere)
    if (pressed) {
      fillPaint.color = COLOR_GUIDE_HALO
      canvas.drawCircle(cx, cy, r * 1.24f, fillPaint)
    }

    // Satin obsidian dome
    fillPaint.color = if (pressed) COLOR_GUIDE_DOME_PRESSED else COLOR_GUIDE_DOME_IDLE
    canvas.drawCircle(cx, cy, r, fillPaint)

    strokePaint.color = if (pressed) COLOR_XBOX_GREEN_BRIGHT else COLOR_GUIDE_RIM_IDLE
    strokePaint.strokeWidth = (geometry.unit * 0.0048f).coerceAtLeast(1.8f)
    canvas.drawCircle(cx, cy, r, strokePaint)

    // Iconic X-curve Guide emblem
    strokePaint.color = if (pressed) COLOR_GUIDE_GLYPH_ACTIVE else COLOR_GUIDE_GLYPH_IDLE
    strokePaint.strokeWidth = r * 0.17f
    strokePaint.strokeCap = Paint.Cap.ROUND

    val arm = r * 0.44f
    scratchPath.reset()
    scratchPath.moveTo(cx - arm, cy - arm * 0.85f)
    scratchPath.quadTo(cx, cy - arm * 0.1f, cx + arm, cy + arm * 0.92f)
    canvas.drawPath(scratchPath, strokePaint)

    scratchPath.reset()
    scratchPath.moveTo(cx + arm, cy - arm * 0.85f)
    scratchPath.quadTo(cx, cy - arm * 0.1f, cx - arm, cy + arm * 0.92f)
    canvas.drawPath(scratchPath, strokePaint)
  }

  private fun drawViewButton(canvas: Canvas, pressed: Boolean) {
    val cx = geometry.btnView.cx
    val cy = geometry.btnView.cy + (if (pressed) 2f else 0f)
    val r = geometry.btnView.radius * (if (pressed) 0.94f else 1f)

    drawCenterDisc(canvas, cx, cy, r, pressed)

    // Standard Xbox "View" overlapping windows glyph
    val s = r * 0.38f
    strokePaint.color = if (pressed) Color.WHITE else COLOR_CENTER_GLYPH_IDLE
    strokePaint.strokeWidth = (r * 0.10f).coerceAtLeast(1.8f)
    strokePaint.strokeJoin = Paint.Join.ROUND

    // Back square
    scratchRect.set(cx - s * 1.05f, cy - s * 0.95f, cx + s * 0.25f, cy + s * 0.35f)
    canvas.drawRect(scratchRect, strokePaint)
    // Front square
    fillPaint.color = if (pressed) COLOR_BTN_PRESSED_BG else COLOR_DISC_IDLE_BG
    scratchRect.set(cx - s * 0.25f, cy - s * 0.25f, cx + s * 1.05f, cy + s * 1.05f)
    canvas.drawRect(scratchRect, fillPaint)
    canvas.drawRect(scratchRect, strokePaint)
  }

  private fun drawMenuButton(canvas: Canvas, pressed: Boolean) {
    val cx = geometry.btnMenu.cx
    val cy = geometry.btnMenu.cy + (if (pressed) 2f else 0f)
    val r = geometry.btnMenu.radius * (if (pressed) 0.94f else 1f)

    drawCenterDisc(canvas, cx, cy, r, pressed)

    // Standard Xbox "Menu" three horizontal bars glyph
    val halfW = r * 0.42f
    val stepY = r * 0.27f
    strokePaint.color = if (pressed) Color.WHITE else COLOR_CENTER_GLYPH_IDLE
    strokePaint.strokeWidth = (r * 0.12f).coerceAtLeast(2f)
    strokePaint.strokeCap = Paint.Cap.ROUND

    canvas.drawLine(cx - halfW, cy - stepY, cx + halfW, cy - stepY, strokePaint)
    canvas.drawLine(cx - halfW, cy, cx + halfW, cy, strokePaint)
    canvas.drawLine(cx - halfW, cy + stepY, cx + halfW, cy + stepY, strokePaint)
  }

  private fun drawCenterDisc(canvas: Canvas, cx: Float, cy: Float, r: Float, pressed: Boolean) {
    if (!pressed) {
      fillPaint.shader = null
      fillPaint.color = COLOR_SHADOW_88
      canvas.drawCircle(cx, cy + 3f, r, fillPaint)
    }
    fillPaint.shader = null
    fillPaint.color = if (pressed) COLOR_BTN_PRESSED_BG else COLOR_DISC_IDLE_BG
    canvas.drawCircle(cx, cy, r, fillPaint)

    strokePaint.color = if (pressed) COLOR_XBOX_GREEN_BORDER else COLOR_BORDER_DISC
    strokePaint.strokeWidth = (geometry.unit * 0.0038f).coerceAtLeast(1.5f)
    canvas.drawCircle(cx, cy, r, strokePaint)
  }

  companion object {
    // Pre-computed ARGB integer color constants (zero per-frame Color.parseColor allocations in onDraw)
    private const val COLOR_BG_TOP = 0xFF0B0C0F.toInt()
    private const val COLOR_BG_MID = 0xFF08090B.toInt()
    private const val COLOR_BG_BOTTOM = 0xFF050608.toInt()

    private const val COLOR_CHASSIS_TOP = 0xFF1A1D23.toInt()
    private const val COLOR_CHASSIS_MID = 0xFF14171C.toInt()
    private const val COLOR_CHASSIS_BOTTOM = 0xFF0F1115.toInt()
    private const val COLOR_CHASSIS_STROKE = 0xFF282C33.toInt()
    private const val COLOR_CHASSIS_SHADOW = 0x66000000

    private const val COLOR_WELL_DEEP = 0xFF080A0D.toInt()
    private const val COLOR_WELL_MID = 0xFF111419.toInt()
    private const val COLOR_WELL_RIM = 0xFF1B1F27.toInt()

    private const val COLOR_DPAD_CENTER = 0xFF13161B.toInt()
    private const val COLOR_DPAD_MID = 0xFF191D24.toInt()
    private const val COLOR_DPAD_RIM = 0xFF252B35.toInt()
    private const val COLOR_DPAD_WELL = 0xFF0B0D10.toInt()
    private const val COLOR_DPAD_BEVEL = 0xFF252A33.toInt()
    private const val COLOR_DPAD_DIAG_GLOW = 0x3322A84A
    private const val COLOR_DPAD_CROSS = 0xFF21252D.toInt()
    private const val COLOR_DPAD_ARM_ACTIVE = 0xFF2B6E41.toInt()
    private const val COLOR_DPAD_PIVOT = 0xFF16191F.toInt()
    private const val COLOR_CHEVRON_ACTIVE = 0xFF9CF5B3.toInt()
    private const val COLOR_CHEVRON_IDLE = 0xFF6A7382.toInt()

    private const val COLOR_XBOX_GREEN_BORDER = 0xFF26A64E.toInt()
    private const val COLOR_XBOX_GREEN_BRIGHT = 0xFF38C864.toInt()

    private const val COLOR_BRAND_TITLE = 0xFF30353E.toInt()
    private const val COLOR_BRAND_SUB = 0xFF474E5B.toInt()

    private const val COLOR_SHADOW_75 = 0x75000000
    private const val COLOR_SHADOW_80 = 0x80000000.toInt()
    private const val COLOR_SHADOW_88 = 0x88000000.toInt()
    private const val COLOR_SHADOW_9A = 0x9A000000.toInt()
    private const val COLOR_SHADOW_A0 = 0xA0000000.toInt()

    private const val COLOR_TRIG_ACTIVE_BG = 0xFF1D2126.toInt()
    private const val COLOR_TRIG_IDLE_BG = 0xFF171A1F.toInt()
    private const val COLOR_TRIG_TROUGH = 0xFF0E1013.toInt()
    private const val COLOR_TRIG_TICK = 0xFF242932.toInt()
    private const val COLOR_TRIG_FILL = 0xFF1E8E3E.toInt()
    private const val COLOR_TRIG_EDGE = 0xFF57D47A.toInt()

    private const val COLOR_BORDER_IDLE = 0xFF323741.toInt()
    private const val COLOR_BORDER_BUMPER = 0xFF343944.toInt()
    private const val COLOR_BORDER_CLICK = 0xFF343A46.toInt()
    private const val COLOR_BORDER_DISC = 0xFF353C48.toInt()

    private const val COLOR_TEXT_BRIGHT = 0xFFF3F6FA.toInt()
    private const val COLOR_TEXT_MUTED = 0xFFC2C9D6.toInt()
    private const val COLOR_TEXT_GREEN = 0xFF7FE39B.toInt()
    private const val COLOR_TEXT_DIM = 0xFF6E7787.toInt()
    private const val COLOR_TEXT_BUMPER = 0xFFCFD5E0.toInt()

    private const val COLOR_BTN_PRESSED_BG = 0xFF2A3038.toInt()
    private const val COLOR_BUMPER_IDLE_BG = 0xFF1D2026.toInt()
    private const val COLOR_BUMPER_LIP = 0xFF3B414D.toInt()
    private const val COLOR_DISC_IDLE_BG = 0xFF1A1E24.toInt()

    private const val COLOR_STICK_RING_IDLE = 0xFF303640.toInt()
    private const val COLOR_STICK_TICK = 0xFF272C35.toInt()
    private const val COLOR_STICK_NECK = 0xFF181B20.toInt()
    private const val COLOR_STICK_COLLAR_ACTIVE = 0xFF252A32.toInt()
    private const val COLOR_STICK_COLLAR_IDLE = 0xFF1E2228.toInt()
    private const val COLOR_STICK_RIM_ACTIVE = 0xFF4E5868.toInt()
    private const val COLOR_STICK_RIM_IDLE = 0xFF383E4A.toInt()
    private const val COLOR_STICK_DISH = 0xFF13161A.toInt()
    private const val COLOR_STICK_DISH_BEVEL = 0xFF2E343E.toInt()
    private const val COLOR_STICK_GRIP_RING = 0xFF1D2127.toInt()

    private const val COLOR_CLICK_PRESSED_BG = 0xFF233328.toInt()
    private const val COLOR_CLICK_TEXT_ACTIVE = 0xFF8FF0AA.toInt()
    private const val COLOR_CLICK_TEXT_IDLE = 0xFF9DA6B6.toInt()

    private const val COLOR_FACE_BEZEL = 0xFF0C0E11.toInt()
    private const val COLOR_FACE_DOME_PRESSED = 0xFF242932.toInt()
    private const val COLOR_FACE_DOME_IDLE = 0xFF181B21.toInt()
    private const val COLOR_FACE_SPECULAR = 0x16FFFFFF
    private const val COLOR_FACE_RIM_IDLE = 0xFF343A45.toInt()

    private const val COLOR_GUIDE_SURROUND = 0xFF0A0C0E.toInt()
    private const val COLOR_GUIDE_HALO = 0x3818A849
    private const val COLOR_GUIDE_DOME_PRESSED = 0xFF1E2822.toInt()
    private const val COLOR_GUIDE_DOME_IDLE = 0xFF181B20.toInt()
    private const val COLOR_GUIDE_RIM_IDLE = 0xFF3E4552.toInt()
    private const val COLOR_GUIDE_GLYPH_ACTIVE = 0xFF6CF093.toInt()
    private const val COLOR_GUIDE_GLYPH_IDLE = 0xFFDCE3EE.toInt()

    private const val COLOR_CENTER_GLYPH_IDLE = 0xFFB6BFCE.toInt()

    // Authentic subtle Xbox Series X|S face glyph colors
    private const val COLOR_ACCENT_A = 0xFF2EC95D.toInt()
    private const val COLOR_ACCENT_B = 0xFFE34C43.toInt()
    private const val COLOR_ACCENT_X = 0xFF3E8EF0.toInt()
    private const val COLOR_ACCENT_Y = 0xFFE8BA35.toInt()
  }
}
