package com.example.ui.settings

import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.example.BondPadContainer
import com.example.R
import com.example.settings.ControllerSettings
import com.example.settings.SettingsRepository
import kotlin.math.roundToInt

/**
 * Local calibration and preferences screen for BOND PAD.
 */
class SettingsActivity : ComponentActivity() {

  private lateinit var settingsRepo: SettingsRepository
  private lateinit var switchHaptics: Switch
  private lateinit var seekSensitivity: SeekBar
  private lateinit var seekLeftDz: SeekBar
  private lateinit var seekRightDz: SeekBar
  private lateinit var tvSensitivityValue: TextView
  private lateinit var tvLeftDzValue: TextView
  private lateinit var tvRightDzValue: TextView

  private var isBindingControls = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    val windowController = WindowCompat.getInsetsController(window, window.decorView)
    windowController.isAppearanceLightStatusBars = false
    windowController.isAppearanceLightNavigationBars = false

    setContentView(R.layout.activity_settings)
    settingsRepo = BondPadContainer.settingsRepository(this)

    bindViews()
    applySafeAreaInsets()
    renderSettings(settingsRepo.current)
    wireListeners()
  }

  private fun bindViews() {
    switchHaptics = findViewById(R.id.switch_haptics)
    seekSensitivity = findViewById(R.id.seek_sensitivity)
    seekLeftDz = findViewById(R.id.seek_left_dz)
    seekRightDz = findViewById(R.id.seek_right_dz)
    tvSensitivityValue = findViewById(R.id.tv_sensitivity_value)
    tvLeftDzValue = findViewById(R.id.tv_left_dz_value)
    tvRightDzValue = findViewById(R.id.tv_right_dz_value)
  }

  private fun applySafeAreaInsets() {
    val root = findViewById<View>(R.id.root_settings)
    ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
      val safe = windowInsets.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
      )
      view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
      windowInsets
    }
  }

  private fun renderSettings(settings: ControllerSettings) {
    isBindingControls = true
    switchHaptics.isChecked = settings.hapticsEnabled

    val sensProgress = ((settings.stickSensitivity - ControllerSettings.MIN_SENSITIVITY) * 100f)
      .roundToInt()
      .coerceIn(0, 150)
    seekSensitivity.progress = sensProgress
    tvSensitivityValue.text = String.format("%.2fx", settings.stickSensitivity)

    val leftPct = (settings.leftDeadZone * 100f).roundToInt().coerceIn(0, 35)
    seekLeftDz.progress = leftPct
    tvLeftDzValue.text = "$leftPct%"

    val rightPct = (settings.rightDeadZone * 100f).roundToInt().coerceIn(0, 35)
    seekRightDz.progress = rightPct
    tvRightDzValue.text = "$rightPct%"
    isBindingControls = false
  }

  private fun wireListeners() {
    findViewById<ImageButton>(R.id.btn_settings_back).setOnClickListener { finish() }

    switchHaptics.setOnCheckedChangeListener { _, isChecked ->
      if (!isBindingControls) {
        settingsRepo.setHapticsEnabled(isChecked)
      }
    }

    seekSensitivity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
        val value = ControllerSettings.MIN_SENSITIVITY + (progress / 100f)
        tvSensitivityValue.text = String.format("%.2fx", value)
        if (!isBindingControls) {
          settingsRepo.setStickSensitivity(value)
        }
      }
      override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
      override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
    })

    seekLeftDz.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
        tvLeftDzValue.text = "$progress%"
        if (!isBindingControls) {
          settingsRepo.setLeftDeadZone(progress / 100f)
        }
      }
      override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
      override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
    })

    seekRightDz.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
        tvRightDzValue.text = "$progress%"
        if (!isBindingControls) {
          settingsRepo.setRightDeadZone(progress / 100f)
        }
      }
      override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
      override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
    })

    findViewById<View>(R.id.btn_reset_settings).setOnClickListener {
      settingsRepo.resetDefaults()
      renderSettings(settingsRepo.current)
      Toast.makeText(this, R.string.toast_settings_reset, Toast.LENGTH_SHORT).show()
    }
  }
}
