package com.example.ui.testmode

import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.BondPadContainer
import com.example.R
import com.example.input.ControllerState
import com.example.input.XboxButton
import com.example.ui.controller.XboxControllerView
import kotlinx.coroutines.launch

/**
 * Dedicated local Controller Test Mode screen displaying real-time input diagnostics
 * alongside a live interactive touchscreen controller surface.
 */
class TestModeActivity : ComponentActivity() {

  private lateinit var controllerView: XboxControllerView
  private lateinit var radarLeftStick: StickTelemetryView
  private lateinit var radarRightStick: StickTelemetryView
  private lateinit var gaugeLt: TriggerGaugeView
  private lateinit var gaugeRt: TriggerGaugeView

  private lateinit var tvLeftCoords: TextView
  private lateinit var tvRightCoords: TextView
  private lateinit var tvLtValue: TextView
  private lateinit var tvRtValue: TextView
  private lateinit var tvBitmaskHex: TextView

  private lateinit var chipA: TextView
  private lateinit var chipB: TextView
  private lateinit var chipX: TextView
  private lateinit var chipY: TextView
  private lateinit var chipLb: TextView
  private lateinit var chipRb: TextView
  private lateinit var chipL3: TextView
  private lateinit var chipR3: TextView
  private lateinit var chipView: TextView
  private lateinit var chipMenu: TextView
  private lateinit var chipGuide: TextView
  private lateinit var chipDpad: TextView

  private var colorActiveText = 0
  private var colorInactiveText = 0

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    val windowController = WindowCompat.getInsetsController(window, window.decorView)
    windowController.isAppearanceLightStatusBars = false
    windowController.isAppearanceLightNavigationBars = false

    setContentView(R.layout.activity_test_mode)

    colorActiveText = ContextCompat.getColor(this, R.color.xbox_green_bright)
    colorInactiveText = ContextCompat.getColor(this, R.color.text_secondary)

    bindViews()
    applySafeAreaInsets()

    controllerView.setCompactDiagnosticMode(true)
    controllerView.attachStateStore(BondPadContainer.stateStore)

    val settingsRepo = BondPadContainer.settingsRepository(this)
    controllerView.applySettings(settingsRepo.current)

    findViewById<ImageButton>(R.id.btn_test_back).setOnClickListener { finish() }
    findViewById<View>(R.id.btn_reset_neutral).setOnClickListener {
      controllerView.resetAllInputs()
      BondPadContainer.stateStore.resetToNeutral()
    }

    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.STARTED) {
        launch {
          settingsRepo.settings.collect { settings ->
            controllerView.applySettings(settings)
            renderState(BondPadContainer.stateStore.currentState)
          }
        }
        launch {
          BondPadContainer.stateStore.stateFlow.collect { state ->
            renderState(state)
          }
        }
      }
    }
  }

  override fun onPause() {
    super.onPause()
    controllerView.resetAllInputs()
  }

  private fun bindViews() {
    controllerView = findViewById(R.id.test_xbox_controller_view)
    radarLeftStick = findViewById(R.id.radar_left_stick)
    radarRightStick = findViewById(R.id.radar_right_stick)
    gaugeLt = findViewById(R.id.gauge_lt)
    gaugeRt = findViewById(R.id.gauge_rt)

    tvLeftCoords = findViewById(R.id.tv_left_stick_coords)
    tvRightCoords = findViewById(R.id.tv_right_stick_coords)
    tvLtValue = findViewById(R.id.tv_lt_value)
    tvRtValue = findViewById(R.id.tv_rt_value)
    tvBitmaskHex = findViewById(R.id.tv_bitmask_hex)

    chipA = findViewById(R.id.chip_btn_a)
    chipB = findViewById(R.id.chip_btn_b)
    chipX = findViewById(R.id.chip_btn_x)
    chipY = findViewById(R.id.chip_btn_y)
    chipLb = findViewById(R.id.chip_btn_lb)
    chipRb = findViewById(R.id.chip_btn_rb)
    chipL3 = findViewById(R.id.chip_btn_l3)
    chipR3 = findViewById(R.id.chip_btn_r3)
    chipView = findViewById(R.id.chip_btn_view)
    chipMenu = findViewById(R.id.chip_btn_menu)
    chipGuide = findViewById(R.id.chip_btn_guide)
    chipDpad = findViewById(R.id.chip_dpad_status)
  }

  private fun applySafeAreaInsets() {
    val root = findViewById<View>(R.id.root_test_mode)
    val deck = findViewById<View>(R.id.diagnostics_deck)
    val baseH = (12 * resources.displayMetrics.density).toInt()
    val baseTop = (6 * resources.displayMetrics.density).toInt()
    val baseBottom = (8 * resources.displayMetrics.density).toInt()

    ViewCompat.setOnApplyWindowInsetsListener(root) { _, windowInsets ->
      val safe = windowInsets.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
      )
      deck.setPadding(
        baseH + safe.left,
        baseTop + safe.top,
        baseH + safe.right,
        baseBottom
      )
      controllerView.updateSafeInsets(safe.left, 0, safe.right, safe.bottom)
      windowInsets
    }
  }

  private var lastLeftStickX: Short = Short.MIN_VALUE
  private var lastLeftStickY: Short = Short.MIN_VALUE
  private var lastRightStickX: Short = Short.MIN_VALUE
  private var lastRightStickY: Short = Short.MIN_VALUE
  private var lastLeftTrigger: Int = -1
  private var lastRightTrigger: Int = -1
  private var lastButtonsMask: Int = -1
  private var lastGuidePressed: Boolean? = null
  private var lastDpadLabel: String = ""

  private fun renderState(state: ControllerState) {
    val settings = BondPadContainer.settingsRepository(this).current

    if (state.leftStickX != lastLeftStickX || state.leftStickY != lastLeftStickY) {
      lastLeftStickX = state.leftStickX
      lastLeftStickY = state.leftStickY
      radarLeftStick.updateAxis(state.leftStickX, state.leftStickY, settings.leftDeadZone)
      tvLeftCoords.text = String.format("LS X:%6d Y:%6d", state.leftStickX.toInt(), state.leftStickY.toInt())
    }

    if (state.rightStickX != lastRightStickX || state.rightStickY != lastRightStickY) {
      lastRightStickX = state.rightStickX
      lastRightStickY = state.rightStickY
      radarRightStick.updateAxis(state.rightStickX, state.rightStickY, settings.rightDeadZone)
      tvRightCoords.text = String.format("RS X:%6d Y:%6d", state.rightStickX.toInt(), state.rightStickY.toInt())
    }

    if (state.leftTrigger != lastLeftTrigger) {
      lastLeftTrigger = state.leftTrigger
      gaugeLt.setTriggerValue(state.leftTrigger)
      tvLtValue.text = String.format("LT:%3d", state.leftTrigger)
    }

    if (state.rightTrigger != lastRightTrigger) {
      lastRightTrigger = state.rightTrigger
      gaugeRt.setTriggerValue(state.rightTrigger)
      tvRtValue.text = String.format("RT:%3d", state.rightTrigger)
    }

    if (state.buttons != lastButtonsMask) {
      lastButtonsMask = state.buttons
      tvBitmaskHex.text = "MASK ${state.bitmaskHex()}"

      updateChip(chipA, state.isPressed(XboxButton.A))
      updateChip(chipB, state.isPressed(XboxButton.B))
      updateChip(chipX, state.isPressed(XboxButton.X))
      updateChip(chipY, state.isPressed(XboxButton.Y))
      updateChip(chipLb, state.isPressed(XboxButton.LB))
      updateChip(chipRb, state.isPressed(XboxButton.RB))
      updateChip(chipL3, state.isPressed(XboxButton.L3))
      updateChip(chipR3, state.isPressed(XboxButton.R3))
      updateChip(chipView, state.isPressed(XboxButton.VIEW))
      updateChip(chipMenu, state.isPressed(XboxButton.MENU))

      val dpadLabel = state.dpadDirectionLabel()
      if (dpadLabel != lastDpadLabel) {
        lastDpadLabel = dpadLabel
        chipDpad.text = "DPAD: $dpadLabel"
        updateChip(chipDpad, dpadLabel != "NEUTRAL")
      }
    }

    if (state.guidePressed != lastGuidePressed) {
      lastGuidePressed = state.guidePressed
      updateChip(chipGuide, state.guidePressed)
    }
  }

  private fun updateChip(view: TextView, active: Boolean) {
    if (view.tag == active) return
    view.tag = active
    view.setBackgroundResource(if (active) R.drawable.bg_chip_active else R.drawable.bg_chip_inactive)
    view.setTextColor(if (active) colorActiveText else colorInactiveText)
  }
}
