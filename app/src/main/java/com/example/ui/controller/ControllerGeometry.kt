package com.example.ui.controller

import kotlin.math.hypot
import kotlin.math.min

/**
 * Control target identifiers used by [MultitouchEngine] without object allocation.
 */
object ControlTarget {
  const val NONE = 0
  const val LT = 1
  const val RT = 2
  const val LB = 3
  const val RB = 4
  const val LEFT_STICK = 5
  const val RIGHT_STICK = 6
  const val DPAD = 7
  const val L3 = 8
  const val R3 = 9
  const val BTN_A = 10
  const val BTN_B = 11
  const val BTN_X = 12
  const val BTN_Y = 13
  const val BTN_VIEW = 14
  const val BTN_MENU = 15
  const val BTN_GUIDE = 16
}

/**
 * Pure-Kotlin rectangular bounds (avoids Android framework coupling so geometry and
 * multitouch hit-testing can be verified deterministically in pure JVM tests).
 */
class RectZone(
  var left: Float = 0f,
  var top: Float = 0f,
  var right: Float = 0f,
  var bottom: Float = 0f
) {
  fun set(left: Float, top: Float, right: Float, bottom: Float) {
    this.left = left
    this.top = top
    this.right = right
    this.bottom = bottom
  }

  fun width(): Float = right - left
  fun height(): Float = bottom - top
  fun centerX(): Float = (left + right) * 0.5f
  fun centerY(): Float = (top + bottom) * 0.5f

  fun contains(x: Float, y: Float, pad: Float = 0f): Boolean {
    return x >= (left - pad) && x <= (right + pad) &&
      y >= (top - pad) && y <= (bottom + pad)
  }
}

class CircleZone(
  var cx: Float = 0f,
  var cy: Float = 0f,
  var radius: Float = 0f,
  var hitPadding: Float = 0f
) {
  fun set(cx: Float, cy: Float, radius: Float, hitPadding: Float = 0f) {
    this.cx = cx
    this.cy = cy
    this.radius = radius
    this.hitPadding = hitPadding
  }

  fun contains(x: Float, y: Float): Boolean {
    val limit = radius + hitPadding
    val dx = x - cx
    val dy = y - cy
    return (dx * dx + dy * dy) <= (limit * limit)
  }

  fun distanceSq(x: Float, y: Float): Float {
    val dx = x - cx
    val dy = y - cy
    return dx * dx + dy * dy
  }
}

/**
 * Responsive Xbox Series X|S controller geometry calculator.
 *
 * Dynamically adapts to 16:9, 18:9, 19:9, and 20:9 landscape screens while respecting
 * display cutouts, navigation bars, and minimum interactive sizes without control overlap.
 */
class ControllerGeometry {

  val playBounds = RectZone()

  val ltRect = RectZone()
  val rtRect = RectZone()
  val lbRect = RectZone()
  val rbRect = RectZone()

  val leftStick = CircleZone()
  val rightStick = CircleZone()
  val dpad = CircleZone()

  val l3 = CircleZone()
  val r3 = CircleZone()

  val abxyCenter = CircleZone()
  val btnA = CircleZone()
  val btnB = CircleZone()
  val btnX = CircleZone()
  val btnY = CircleZone()

  val btnGuide = CircleZone()
  val btnView = CircleZone()
  val btnMenu = CircleZone()

  var unit: Float = 1f
    private set

  var isCompactMode: Boolean = false
    private set

  fun layout(
    viewWidth: Int,
    viewHeight: Int,
    safeLeft: Int,
    safeTop: Int,
    safeRight: Int,
    safeBottom: Int,
    compactMode: Boolean
  ) {
    isCompactMode = compactMode
    val availW = (viewWidth - safeLeft - safeRight).coerceAtLeast(1).toFloat()
    val availH = (viewHeight - safeTop - safeBottom).coerceAtLeast(1).toFloat()

    // Cap horizontal playfield aspect ratio so controls stay within natural thumb reach
    // on ultra-wide 20:9 / 21:9 phones and tablets.
    val maxPlayW = availH * 2.08f
    val playW = min(availW, maxPlayW)
    val playH = availH

    val left = safeLeft + (availW - playW) * 0.5f
    val top = safeTop.toFloat()
    val right = left + playW
    val bottom = top + playH
    playBounds.set(left, top, right, bottom)

    unit = min(playH, playW * 0.52f)
    val cx = left + playW * 0.5f

    val topOffset = if (compactMode) 0.03f else 0.045f

    // ---- SHOULDER TRIGGERS (LT / RT) ----
    val trigW = playW * 0.235f
    val trigH = playH * 0.118f
    val trigTop = top + playH * topOffset
    val shoulderEdgeInset = playW * 0.038f

    ltRect.set(
      left + shoulderEdgeInset,
      trigTop,
      left + shoulderEdgeInset + trigW,
      trigTop + trigH
    )
    rtRect.set(
      right - shoulderEdgeInset - trigW,
      trigTop,
      right - shoulderEdgeInset,
      trigTop + trigH
    )

    // ---- SHOULDER BUMPERS (LB / RB) ----
    val bumpW = playW * 0.195f
    val bumpH = playH * 0.095f
    val bumpGap = playH * 0.022f
    val bumpTop = ltRect.bottom + bumpGap

    lbRect.set(
      left + shoulderEdgeInset + playW * 0.014f,
      bumpTop,
      left + shoulderEdgeInset + playW * 0.014f + bumpW,
      bumpTop + bumpH
    )
    rbRect.set(
      right - shoulderEdgeInset - playW * 0.014f - bumpW,
      bumpTop,
      right - shoulderEdgeInset - playW * 0.014f,
      bumpTop + bumpH
    )

    // ---- LEFT SIDE: Asymmetric Xbox layout (Left Stick upper, D-pad lower-inner, L3 inner) ----
    val stickRadius = unit * 0.168f
    val rightStickRadius = unit * 0.158f
    val dpadRadius = unit * 0.150f
    val clickRadius = unit * 0.056f
    val touchPad = unit * 0.018f

    leftStick.set(
      cx = left + playW * 0.145f,
      cy = top + playH * 0.505f,
      radius = stickRadius,
      hitPadding = touchPad
    )

    dpad.set(
      cx = left + playW * 0.295f,
      cy = top + playH * 0.755f,
      radius = dpadRadius,
      hitPadding = touchPad
    )

    l3.set(
      cx = left + playW * 0.315f,
      cy = top + playH * 0.435f,
      radius = clickRadius,
      hitPadding = touchPad
    )

    // ---- RIGHT SIDE: ABXY diamond upper, Right Stick lower-inner, R3 inner ----
    val abxyX = right - playW * 0.148f
    val abxyY = top + playH * 0.505f
    val diamondOffset = unit * 0.126f
    val faceRadius = unit * 0.068f

    abxyCenter.set(abxyX, abxyY, diamondOffset + faceRadius)
    btnY.set(abxyX, abxyY - diamondOffset, faceRadius, touchPad * 0.65f)
    btnA.set(abxyX, abxyY + diamondOffset, faceRadius, touchPad * 0.65f)
    btnX.set(abxyX - diamondOffset, abxyY, faceRadius, touchPad * 0.65f)
    btnB.set(abxyX + diamondOffset, abxyY, faceRadius, touchPad * 0.65f)

    rightStick.set(
      cx = right - playW * 0.295f,
      cy = top + playH * 0.755f,
      radius = rightStickRadius,
      hitPadding = touchPad
    )

    r3.set(
      cx = right - playW * 0.315f,
      cy = top + playH * 0.435f,
      radius = clickRadius,
      hitPadding = touchPad
    )

    // ---- CENTER CONTROLS: Xbox Guide, View, Menu ----
    val guideY = top + playH * (if (compactMode) 0.34f else 0.37f)
    val guideRadius = unit * 0.072f
    btnGuide.set(cx, guideY, guideRadius, touchPad)

    val centerBtnOffset = playW * 0.062f
    val centerBtnY = top + playH * (if (compactMode) 0.56f else 0.57f)
    val centerBtnRadius = unit * 0.048f
    btnView.set(cx - centerBtnOffset, centerBtnY, centerBtnRadius, touchPad)
    btnMenu.set(cx + centerBtnOffset, centerBtnY, centerBtnRadius, touchPad)
  }

  /**
   * Resolves which control a newly pressed pointer hits.
   * Shoulder triggers and bumpers use a gap-safe vertical pad so touching LB/RB never mis-hits LT/RT.
   * Face buttons resolve by closest center inside hit radius so rapid thumb transitions
   * never mis-hit an adjacent button.
   */
  fun hitTest(x: Float, y: Float): Int {
    val horizPad = unit * 0.018f
    val shoulderGap = (lbRect.top - ltRect.bottom).coerceAtLeast(0f)
    val vertPad = min(unit * 0.016f, shoulderGap * 0.45f)

    if (containsRectWithPad(ltRect, x, y, horizPad, vertPad)) return ControlTarget.LT
    if (containsRectWithPad(rtRect, x, y, horizPad, vertPad)) return ControlTarget.RT
    if (containsRectWithPad(lbRect, x, y, horizPad, vertPad)) return ControlTarget.LB
    if (containsRectWithPad(rbRect, x, y, horizPad, vertPad)) return ControlTarget.RB

    if (leftStick.contains(x, y)) return ControlTarget.LEFT_STICK
    if (rightStick.contains(x, y)) return ControlTarget.RIGHT_STICK
    if (dpad.contains(x, y)) return ControlTarget.DPAD

    if (l3.contains(x, y)) return ControlTarget.L3
    if (r3.contains(x, y)) return ControlTarget.R3

    if (btnGuide.contains(x, y)) return ControlTarget.BTN_GUIDE
    if (btnView.contains(x, y)) return ControlTarget.BTN_VIEW
    if (btnMenu.contains(x, y)) return ControlTarget.BTN_MENU

    return hitTestFaceButtons(x, y, useCoreRadiusOnly = false)
  }

  /**
   * Checks if a sliding thumb has moved squarely onto a face button dome (core radius only,
   * avoiding accidental neighbor misfires on micro-jitter while supporting fast A/B/X/Y thumb rolls).
   */
  fun hitTestFaceButtonCore(x: Float, y: Float): Int {
    return hitTestFaceButtons(x, y, useCoreRadiusOnly = true)
  }

  private fun hitTestFaceButtons(x: Float, y: Float, useCoreRadiusOnly: Boolean): Int {
    var bestFace = ControlTarget.NONE
    var bestDistSq = Float.MAX_VALUE

    fun checkFace(zone: CircleZone, target: Int) {
      val r = if (useCoreRadiusOnly) zone.radius * 0.96f else (zone.radius + zone.hitPadding)
      val d = zone.distanceSq(x, y)
      if (d <= r * r && d < bestDistSq) {
        bestDistSq = d
        bestFace = target
      }
    }

    checkFace(btnA, ControlTarget.BTN_A)
    checkFace(btnB, ControlTarget.BTN_B)
    checkFace(btnX, ControlTarget.BTN_X)
    checkFace(btnY, ControlTarget.BTN_Y)
    return bestFace
  }

  private fun containsRectWithPad(rect: RectZone, x: Float, y: Float, padX: Float, padY: Float): Boolean {
    return x >= (rect.left - padX) && x <= (rect.right + padX) &&
      y >= (rect.top - padY) && y <= (rect.bottom + padY)
  }

  /**
   * Computes normalized analog trigger pull [0f..1f] along the sculpted trigger track.
   * LT pulls inward left->right; RT pulls inward right->left (mirror symmetric).
   */
  fun computeTriggerNormalized(target: Int, x: Float): Float {
    val rect = if (target == ControlTarget.LT) ltRect else rtRect
    val width = rect.width().coerceAtLeast(1f)
    val edgeMargin = width * 0.08f
    val effectiveSpan = (width - edgeMargin * 2f).coerceAtLeast(1f)
    val raw = if (target == ControlTarget.LT) {
      (x - (rect.left + edgeMargin)) / effectiveSpan
    } else {
      ((rect.right - edgeMargin) - x) / effectiveSpan
    }
    return raw.coerceIn(0f, 1f)
  }

  /**
   * Computes normalized stick deflection (outXY[0] = +X right, outXY[1] = +Y up)
   * clamped smoothly to the unit circle.
   */
  fun computeStickNormalized(zone: CircleZone, x: Float, y: Float, outXY: FloatArray) {
    val maxTravel = (zone.radius * 0.72f).coerceAtLeast(1f)
    var dx = (x - zone.cx) / maxTravel
    var dy = -(y - zone.cy) / maxTravel
    val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
    if (dist > 1f) {
      dx /= dist
      dy /= dist
    }
    outXY[0] = dx.coerceIn(-1f, 1f)
    outXY[1] = dy.coerceIn(-1f, 1f)
  }
}
