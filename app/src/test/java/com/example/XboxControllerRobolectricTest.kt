package com.example

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import android.view.MotionEvent.PointerCoords
import android.view.MotionEvent.PointerProperties
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.example.input.ControllerStateStore
import com.example.input.XboxButton
import com.example.settings.ControllerSettings
import com.example.settings.SettingsRepository
import com.example.ui.controller.XboxControllerView
import com.example.ui.testmode.TestModeActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class XboxControllerRobolectricTest {

  private lateinit var context: Context
  private lateinit var view: XboxControllerView
  private lateinit var store: ControllerStateStore

  @Before
  fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    store = ControllerStateStore()
    view = XboxControllerView(context)
    view.attachStateStore(store)
    view.applySettings(ControllerSettings(hapticsEnabled = false))
    // Simulate a 1920x1080 landscape layout
    view.measure(
      View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
      View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
    )
    view.layout(0, 0, 1920, 1080)
  }

  @Test
  fun `every face button responds independently and releases cleanly`() {
    val buttons = listOf(
      XboxButton.A to view.geometry.btnA,
      XboxButton.B to view.geometry.btnB,
      XboxButton.X to view.geometry.btnX,
      XboxButton.Y to view.geometry.btnY
    )
    for ((btn, zone) in buttons) {
      dispatchSingleTouch(MotionEvent.ACTION_DOWN, 0, zone.cx, zone.cy)
      assertTrue("${btn.label} should be pressed", store.currentState.isPressed(btn))
      assertEquals(btn.bitmask, store.currentState.buttons)

      dispatchSingleTouch(MotionEvent.ACTION_UP, 0, zone.cx, zone.cy)
      assertFalse("${btn.label} should release", store.currentState.isPressed(btn))
      assertTrue(store.currentState.isNeutral())
    }
  }

  @Test
  fun `both analog sticks move smoothly in 360 degrees and return to neutral on release`() {
    val ls = view.geometry.leftStick
    val rs = view.geometry.rightStick
    val travel = ls.radius * 0.72f

    // Push left stick up-right while pushing right stick down-left simultaneously
    val downTime = SystemClock.uptimeMillis()
    dispatchMultiTouch(
      downTime,
      MotionEvent.ACTION_DOWN,
      listOf(TouchPoint(0, ls.cx, ls.cy))
    )
    dispatchMultiTouch(
      downTime,
      MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
      listOf(
        TouchPoint(0, ls.cx + travel * 0.8f, ls.cy - travel * 0.8f),
        TouchPoint(1, rs.cx, rs.cy)
      )
    )
    dispatchMultiTouch(
      downTime,
      MotionEvent.ACTION_MOVE,
      listOf(
        TouchPoint(0, ls.cx + travel * 0.8f, ls.cy - travel * 0.8f),
        TouchPoint(1, rs.cx - travel * 0.8f, rs.cy + travel * 0.8f)
      )
    )

    val moved = store.currentState
    assertTrue("Left stick X positive", moved.leftStickX > 15000)
    assertTrue("Left stick Y positive (up)", moved.leftStickY > 15000)
    assertTrue("Right stick X negative", moved.rightStickX < -15000)
    assertTrue("Right stick Y negative (down)", moved.rightStickY < -15000)

    // Release pointer 0 (left stick) -> right stick MUST remain active
    dispatchMultiTouch(
      downTime,
      MotionEvent.ACTION_POINTER_UP or (0 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
      listOf(
        TouchPoint(0, ls.cx + travel * 0.8f, ls.cy - travel * 0.8f),
        TouchPoint(1, rs.cx - travel * 0.8f, rs.cy + travel * 0.8f)
      )
    )
    assertEquals(0.toShort(), store.currentState.leftStickX)
    assertEquals(0.toShort(), store.currentState.leftStickY)
    assertTrue("Right stick stays active after left stick release", store.currentState.rightStickX < -15000)

    // Release pointer 1 -> both neutral
    dispatchSingleTouch(MotionEvent.ACTION_UP, 1, rs.cx, rs.cy)
    assertTrue(store.currentState.isNeutral())
  }

  @Test
  fun `analog triggers LT and RT produce continuous 0 to 255 values on drag`() {
    val lt = view.geometry.ltRect
    val rt = view.geometry.rtRect

    // LT drag from outer left to mid to full right
    dispatchSingleTouch(MotionEvent.ACTION_DOWN, 0, lt.left + lt.width() * 0.08f, lt.centerY())
    assertEquals(0, store.currentState.leftTrigger)

    dispatchSingleTouch(MotionEvent.ACTION_MOVE, 0, lt.centerX(), lt.centerY())
    assertTrue("LT mid pull should be near 128", store.currentState.leftTrigger in 115..140)

    dispatchSingleTouch(MotionEvent.ACTION_MOVE, 0, lt.right - lt.width() * 0.05f, lt.centerY())
    assertEquals(255, store.currentState.leftTrigger)

    dispatchSingleTouch(MotionEvent.ACTION_UP, 0, lt.right, lt.centerY())
    assertEquals(0, store.currentState.leftTrigger)

    // RT mirror-symmetric pull from outer right inward to left
    dispatchSingleTouch(MotionEvent.ACTION_DOWN, 0, rt.right - rt.width() * 0.08f, rt.centerY())
    assertEquals(0, store.currentState.rightTrigger)

    dispatchSingleTouch(MotionEvent.ACTION_MOVE, 0, rt.left + rt.width() * 0.05f, rt.centerY())
    assertEquals(255, store.currentState.rightTrigger)

    dispatchSingleTouch(MotionEvent.ACTION_UP, 0, rt.left, rt.centerY())
    assertEquals(0, store.currentState.rightTrigger)
  }

  @Test
  fun `dpad supports cardinal and diagonal inputs`() {
    val dp = view.geometry.dpad
    val offset = dp.radius * 0.65f

    // Up-Right diagonal
    dispatchSingleTouch(MotionEvent.ACTION_DOWN, 0, dp.cx + offset, dp.cy - offset)
    assertTrue(store.currentState.isPressed(XboxButton.DPAD_UP))
    assertTrue(store.currentState.isPressed(XboxButton.DPAD_RIGHT))
    assertEquals("UP-RIGHT", store.currentState.dpadDirectionLabel())

    // Slide to Down-Left diagonal
    dispatchSingleTouch(MotionEvent.ACTION_MOVE, 0, dp.cx - offset, dp.cy + offset)
    assertTrue(store.currentState.isPressed(XboxButton.DPAD_DOWN))
    assertTrue(store.currentState.isPressed(XboxButton.DPAD_LEFT))
    assertEquals("DOWN-LEFT", store.currentState.dpadDirectionLabel())

    dispatchSingleTouch(MotionEvent.ACTION_UP, 0, dp.cx - offset, dp.cy + offset)
    assertEquals("NEUTRAL", store.currentState.dpadDirectionLabel())
  }

  @Test
  fun `multitouch supports holding LB with X and Y simultaneously and releasing one finger cleanly`() {
    val lb = view.geometry.lbRect
    val btnX = view.geometry.btnX
    val btnY = view.geometry.btnY
    val downTime = SystemClock.uptimeMillis()

    // Finger 0: LB
    dispatchMultiTouch(downTime, MotionEvent.ACTION_DOWN, listOf(TouchPoint(0, lb.centerX(), lb.centerY())))
    // Finger 1: X
    dispatchMultiTouch(
      downTime,
      MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
      listOf(TouchPoint(0, lb.centerX(), lb.centerY()), TouchPoint(1, btnX.cx, btnX.cy))
    )
    // Finger 2: Y
    dispatchMultiTouch(
      downTime,
      MotionEvent.ACTION_POINTER_DOWN or (2 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
      listOf(
        TouchPoint(0, lb.centerX(), lb.centerY()),
        TouchPoint(1, btnX.cx, btnX.cy),
        TouchPoint(2, btnY.cx, btnY.cy)
      )
    )

    assertTrue(store.currentState.isPressed(XboxButton.LB))
    assertTrue(store.currentState.isPressed(XboxButton.X))
    assertTrue(store.currentState.isPressed(XboxButton.Y))

    // Lift Finger 1 (X) -> LB and Y MUST stay pressed
    dispatchMultiTouch(
      downTime,
      MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
      listOf(
        TouchPoint(0, lb.centerX(), lb.centerY()),
        TouchPoint(1, btnX.cx, btnX.cy),
        TouchPoint(2, btnY.cx, btnY.cy)
      )
    )

    assertTrue(store.currentState.isPressed(XboxButton.LB))
    assertFalse(store.currentState.isPressed(XboxButton.X))
    assertTrue(store.currentState.isPressed(XboxButton.Y))
  }

  @Test
  fun `ACTION_CANCEL clears all active controls and prevents stuck buttons`() {
    val a = view.geometry.btnA
    val rt = view.geometry.rtRect
    val ls = view.geometry.leftStick
    val downTime = SystemClock.uptimeMillis()

    dispatchMultiTouch(downTime, MotionEvent.ACTION_DOWN, listOf(TouchPoint(0, a.cx, a.cy)))
    dispatchMultiTouch(
      downTime,
      MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
      listOf(TouchPoint(0, a.cx, a.cy), TouchPoint(1, rt.left + rt.width() * 0.1f, rt.centerY()))
    )
    dispatchMultiTouch(
      downTime,
      MotionEvent.ACTION_POINTER_DOWN or (2 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
      listOf(
        TouchPoint(0, a.cx, a.cy),
        TouchPoint(1, rt.left + rt.width() * 0.1f, rt.centerY()),
        TouchPoint(2, ls.cx + ls.radius * 0.7f, ls.cy)
      )
    )

    assertFalse(store.currentState.isNeutral())

    // Dispatch ACTION_CANCEL
    dispatchSingleTouch(MotionEvent.ACTION_CANCEL, 0, a.cx, a.cy)
    assertTrue("All controls must return to neutral on ACTION_CANCEL", store.currentState.isNeutral())
    assertEquals(0, view.multitouchEngine.activePointerCount())
  }

  @Test
  fun `L3 R3 View Menu and Guide special input all work independently`() {
    val l3 = view.geometry.l3
    val r3 = view.geometry.r3
    val viewBtn = view.geometry.btnView
    val menuBtn = view.geometry.btnMenu
    val guideBtn = view.geometry.btnGuide

    dispatchSingleTouch(MotionEvent.ACTION_DOWN, 0, l3.cx, l3.cy)
    assertTrue(store.currentState.isPressed(XboxButton.L3))
    dispatchSingleTouch(MotionEvent.ACTION_UP, 0, l3.cx, l3.cy)

    dispatchSingleTouch(MotionEvent.ACTION_DOWN, 0, r3.cx, r3.cy)
    assertTrue(store.currentState.isPressed(XboxButton.R3))
    dispatchSingleTouch(MotionEvent.ACTION_UP, 0, r3.cx, r3.cy)

    dispatchSingleTouch(MotionEvent.ACTION_DOWN, 0, viewBtn.cx, viewBtn.cy)
    assertTrue(store.currentState.isPressed(XboxButton.VIEW))
    dispatchSingleTouch(MotionEvent.ACTION_UP, 0, viewBtn.cx, viewBtn.cy)

    dispatchSingleTouch(MotionEvent.ACTION_DOWN, 0, menuBtn.cx, menuBtn.cy)
    assertTrue(store.currentState.isPressed(XboxButton.MENU))
    dispatchSingleTouch(MotionEvent.ACTION_UP, 0, menuBtn.cx, menuBtn.cy)

    dispatchSingleTouch(MotionEvent.ACTION_DOWN, 0, guideBtn.cx, guideBtn.cy)
    assertTrue(store.currentState.guidePressed)
    assertEquals("Guide must not mutate standard XInput bitmask", 0, store.currentState.buttons)
    dispatchSingleTouch(MotionEvent.ACTION_UP, 0, guideBtn.cx, guideBtn.cy)
    assertFalse(store.currentState.guidePressed)
  }

  @Test
  fun `test mode screen displays live values and resets cleanly`() {
    val controller = Robolectric.buildActivity(TestModeActivity::class.java).setup()
    val activity = controller.get()

    val pad = activity.findViewById<XboxControllerView>(R.id.test_xbox_controller_view)
    pad.measure(
      View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
      View.MeasureSpec.makeMeasureSpec(660, View.MeasureSpec.EXACTLY)
    )
    pad.layout(0, 0, 1920, 660)

    val a = pad.geometry.btnA
    val down = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, a.cx, a.cy, 0)
    pad.onTouchEvent(down)
    down.recycle()

    val tvMask = activity.findViewById<TextView>(R.id.tv_bitmask_hex)
    assertEquals("MASK 0x1000", tvMask.text.toString())

    // Tap Reset Neutral
    activity.findViewById<View>(R.id.btn_reset_neutral).performClick()
    assertEquals("MASK 0x0000", tvMask.text.toString())
    assertTrue(BondPadContainer.stateStore.currentState.isNeutral())
  }

  @Test
  fun `settings repository persists calibration changes and resets to defaults`() {
    val repo = SettingsRepository(context)
    repo.resetDefaults()
    repo.setHapticsEnabled(false)
    repo.setStickSensitivity(1.65f)
    repo.setLeftDeadZone(0.22f)
    repo.setRightDeadZone(0.18f)

    // Re-read from SharedPreferences in a new repository instance
    val reloaded = SettingsRepository(context).current
    assertFalse(reloaded.hapticsEnabled)
    assertEquals(1.65f, reloaded.stickSensitivity, 0.001f)
    assertEquals(0.22f, reloaded.leftDeadZone, 0.001f)
    assertEquals(0.18f, reloaded.rightDeadZone, 0.001f)

    repo.resetDefaults()
    assertEquals(ControllerSettings(), repo.current)
  }

  private data class TouchPoint(val pointerId: Int, val x: Float, val y: Float)

  private fun dispatchSingleTouch(action: Int, pointerId: Int, x: Float, y: Float) {
    dispatchMultiTouch(SystemClock.uptimeMillis(), action, listOf(TouchPoint(pointerId, x, y)))
  }

  private fun dispatchMultiTouch(downTime: Long, action: Int, points: List<TouchPoint>) {
    val props = Array(points.size) { i ->
      PointerProperties().apply {
        id = points[i].pointerId
        toolType = MotionEvent.TOOL_TYPE_FINGER
      }
    }
    val coords = Array(points.size) { i ->
      PointerCoords().apply {
        x = points[i].x
        y = points[i].y
        pressure = 1f
        size = 1f
      }
    }
    val event = MotionEvent.obtain(
      downTime,
      SystemClock.uptimeMillis(),
      action,
      points.size,
      props,
      coords,
      0,
      0,
      1f,
      1f,
      0,
      0,
      0,
      0
    )
    view.onTouchEvent(event)
    event.recycle()
  }
}
