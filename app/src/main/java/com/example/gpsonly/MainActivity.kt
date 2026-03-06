package com.example.gpsonly

import android.Manifest
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.text.DecimalFormat

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PAIRED_OBD_DEVICE_NAME = "ESP32-OBD2"

        private const val PREFS_NAME = "gpsonly_prefs"
        private const val KEY_REFRESH_MS = "refresh_ms"

        // Threshold keys (float). ถ้าไม่มี key = ปิดการเตือนค่านั้น
        private const val THR_SPEED = "thr_speed"
        private const val THR_RPM = "thr_rpm"
        private const val THR_COOLANT = "thr_coolant"
        private const val THR_INTAKE = "thr_intake"
        private const val THR_MAF = "thr_maf"
        private const val THR_MAP = "thr_map"
        private const val THR_THROTTLE = "thr_throttle"
        private const val THR_TIMING = "thr_timing"
        private const val THR_LOAD = "thr_load"
        private const val THR_FUEL = "thr_fuel"
    }

    private data class AlertField(
        val title: String,
        val unit: String,
        val key: String,
        val example: String
    )

    private val alertFields = listOf(
        AlertField("Speed", "Km/h", THR_SPEED, "เช่น 120"),
        AlertField("RPM", "Rpm", THR_RPM, "เช่น 6000"),
        AlertField("Coolant", "°C", THR_COOLANT, "เช่น 105"),
        AlertField("Intake", "°C", THR_INTAKE, "เช่น 60"),
        AlertField("MAF", "g/s", THR_MAF, "เช่น 120.5"),
        AlertField("MAP", "Kpa", THR_MAP, "เช่น 180"),
        AlertField("Throttle", "%", THR_THROTTLE, "เช่น 90"),
        AlertField("Timing", "°", THR_TIMING, "เช่น 40"),
        AlertField("Load", "%", THR_LOAD, "เช่น 85"),
        AlertField("Fuel", "%", THR_FUEL, "เช่น 95")
    )

    private lateinit var tvSubTitle: TextView
    private lateinit var btnObdToggle: MaterialButton
    private lateinit var btnSettings: ImageButton

    private lateinit var tvSpeedValue: TextView
    private lateinit var tvRpmValue: TextView
    private lateinit var tvCoolantValue: TextView
    private lateinit var tvIntakeValue: TextView
    private lateinit var tvMafValue: TextView
    private lateinit var tvMapValue: TextView
    private lateinit var tvThrottleValue: TextView
    private lateinit var tvTimingValue: TextView
    private lateinit var tvLoadValue: TextView
    private lateinit var tvFuelValue: TextView

    private val df1 = DecimalFormat("0.0")

    private var lastConnected = false
    private var lastConnecting = false

    private val prefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }

    // ✅ Refresh Rate default = 1 sec และบังคับช่วง 1–5 sec
    private var refreshIntervalMs: Long = 1000L

    // ✅ สีปกติ/สีเกิน threshold
    private var normalColor: Int = 0
    private var exceedColor: Int = 0

    private val notifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* no-op */ }

    private val requestPermsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->

            val btOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                grants[Manifest.permission.BLUETOOTH_CONNECT] == true
            } else true

            if (!btOk) {
                setStatus("Bluetooth permission denied")
                return@registerForActivityResult
            }

            startObdService()
        }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ObdForegroundService.ACTION_UPDATE) return

            val status = intent.getStringExtra(ObdForegroundService.EXTRA_STATUS) ?: ""
            val connected = intent.getBooleanExtra(ObdForegroundService.EXTRA_CONNECTED, false)
            val connecting = intent.getBooleanExtra(ObdForegroundService.EXTRA_CONNECTING, false)

            lastConnected = connected
            lastConnecting = connecting

            setStatus(status)
            setButtonState(connected = connected, connecting = connecting)

            // ถ้า disconnected -> ล้าง
            if (!connected && !connecting) {
                renderDashes()
                return
            }

            // ✅ อัปเดตค่า + เปลี่ยนสีตาม threshold (เฉพาะค่าที่มากับ intent)
            if (intent.hasExtra(ObdForegroundService.EXTRA_SPEED)) {
                val v = intent.getIntExtra(ObdForegroundService.EXTRA_SPEED, 0)
                tvSpeedValue.text = v.toString()
                setValueColor(tvSpeedValue, isExceeded(THR_SPEED, v.toFloat()))
            }
            if (intent.hasExtra(ObdForegroundService.EXTRA_RPM)) {
                val v = intent.getIntExtra(ObdForegroundService.EXTRA_RPM, 0)
                tvRpmValue.text = v.toString()
                setValueColor(tvRpmValue, isExceeded(THR_RPM, v.toFloat()))
            }
            if (intent.hasExtra(ObdForegroundService.EXTRA_COOLANT)) {
                val v = intent.getIntExtra(ObdForegroundService.EXTRA_COOLANT, 0)
                tvCoolantValue.text = v.toString()
                setValueColor(tvCoolantValue, isExceeded(THR_COOLANT, v.toFloat()))
            }
            if (intent.hasExtra(ObdForegroundService.EXTRA_INTAKE)) {
                val v = intent.getIntExtra(ObdForegroundService.EXTRA_INTAKE, 0)
                tvIntakeValue.text = v.toString()
                setValueColor(tvIntakeValue, isExceeded(THR_INTAKE, v.toFloat()))
            }
            if (intent.hasExtra(ObdForegroundService.EXTRA_MAF)) {
                val maf = intent.getFloatExtra(ObdForegroundService.EXTRA_MAF, Float.NaN)
                if (!maf.isNaN()) {
                    tvMafValue.text = df1.format(maf)
                    setValueColor(tvMafValue, isExceeded(THR_MAF, maf))
                }
            }
            if (intent.hasExtra(ObdForegroundService.EXTRA_MAP)) {
                val v = intent.getIntExtra(ObdForegroundService.EXTRA_MAP, 0)
                tvMapValue.text = v.toString()
                setValueColor(tvMapValue, isExceeded(THR_MAP, v.toFloat()))
            }
            if (intent.hasExtra(ObdForegroundService.EXTRA_THROTTLE)) {
                val v = intent.getIntExtra(ObdForegroundService.EXTRA_THROTTLE, 0)
                tvThrottleValue.text = v.toString()
                setValueColor(tvThrottleValue, isExceeded(THR_THROTTLE, v.toFloat()))
            }
            if (intent.hasExtra(ObdForegroundService.EXTRA_TIMING)) {
                val v = intent.getIntExtra(ObdForegroundService.EXTRA_TIMING, 0)
                tvTimingValue.text = v.toString()
                setValueColor(tvTimingValue, isExceeded(THR_TIMING, v.toFloat()))
            }
            if (intent.hasExtra(ObdForegroundService.EXTRA_LOAD)) {
                val v = intent.getIntExtra(ObdForegroundService.EXTRA_LOAD, 0)
                tvLoadValue.text = v.toString()
                setValueColor(tvLoadValue, isExceeded(THR_LOAD, v.toFloat()))
            }
            if (intent.hasExtra(ObdForegroundService.EXTRA_FUEL)) {
                val v = intent.getIntExtra(ObdForegroundService.EXTRA_FUEL, 0)
                tvFuelValue.text = v.toString()
                setValueColor(tvFuelValue, isExceeded(THR_FUEL, v.toFloat()))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvSubTitle = findViewById(R.id.tvSubTitle)
        btnObdToggle = findViewById(R.id.btnObdToggle)
        btnSettings = findViewById(R.id.btnSettings)

        tvSpeedValue = findViewById(R.id.tvSpeedValue)
        tvRpmValue = findViewById(R.id.tvRpmValue)
        tvCoolantValue = findViewById(R.id.tvCoolantValue)
        tvIntakeValue = findViewById(R.id.tvIntakeValue)
        tvMafValue = findViewById(R.id.tvMafValue)
        tvMapValue = findViewById(R.id.tvMapValue)
        tvThrottleValue = findViewById(R.id.tvThrottleValue)
        tvTimingValue = findViewById(R.id.tvTimingValue)
        tvLoadValue = findViewById(R.id.tvLoadValue)
        tvFuelValue = findViewById(R.id.tvFuelValue)

        // ✅ สีปกติ (ขาวตามธีม) + สีแดงเมื่อเกิน
        normalColor = ContextCompat.getColor(this, R.color.text_primary)
        exceedColor = ContextCompat.getColor(this, android.R.color.holo_red_light)

        // ✅ โหลด refresh แบบ 1–5 sec และ default = 1 sec
        refreshIntervalMs = prefs.getLong(KEY_REFRESH_MS, 1000L).coerceIn(1000L, 5000L)

        renderDashes()
        setStatus("Ready")
        setButtonState(connected = false, connecting = false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        btnSettings.setOnClickListener { showSettingsMenu() }

        btnObdToggle.setOnClickListener {
            if (lastConnected || lastConnecting) stopObdService()
            else ensurePermissionsThenStart()
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(ObdForegroundService.ACTION_UPDATE)
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStop() {
        super.onStop()
        try { unregisterReceiver(receiver) } catch (_: Exception) {}
    }

    // =========================
    // Settings Menu
    // =========================
    private fun showSettingsMenu() {
        val items = arrayOf(
            "Refresh Rate",
            "Alert Thresholds"
        )

        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showRefreshRateDialog()
                    1 -> showAlertThresholdsDialog()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ✅ Refresh Rate = 1..5 sec
    private fun showRefreshRateDialog() {
        val labels = arrayOf("1 sec", "2 sec", "3 sec", "4 sec", "5 sec")
        val values = longArrayOf(1000L, 2000L, 3000L, 4000L, 5000L)

        var checked = values.indexOf(refreshIntervalMs)
        if (checked < 0) checked = 0

        AlertDialog.Builder(this)
            .setTitle("Refresh Rate")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                applyRefreshRate(values[which])
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun applyRefreshRate(newMs: Long) {
        val safeMs = newMs.coerceIn(1000L, 5000L)
        refreshIntervalMs = safeMs
        prefs.edit().putLong(KEY_REFRESH_MS, safeMs).apply()

        if (lastConnected || lastConnecting) {
            val i = Intent(this, ObdForegroundService::class.java).apply {
                action = ObdForegroundService.ACTION_SET_REFRESH
                putExtra(ObdForegroundService.EXTRA_REFRESH_MS, refreshIntervalMs)
            }
            startService(i)
        }
    }

    // =========================
    // Alert Thresholds (10 ค่า)
    // =========================
    private fun showAlertThresholdsDialog() {
        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 16, 28, 8)
        }
        scroll.addView(container)

        val inputMap = LinkedHashMap<String, TextInputEditText>()

        val note = TextView(this).apply {
            text = "ใส่ค่า Threshold แล้วจะแจ้งเตือนเมื่อ “ค่าปัจจุบัน > Threshold”\nปล่อยว่าง = ปิดการแจ้งเตือนค่านั้น"
            setPadding(0, 0, 0, 18)
        }
        container.addView(note)

        for (f in alertFields) {
            val til = TextInputLayout(this).apply {
                hint = "${f.title} threshold (${f.unit}) • ${f.example}"
                isHintEnabled = true
                boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            }

            val et = TextInputEditText(til.context).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or
                        InputType.TYPE_NUMBER_FLAG_DECIMAL or
                        InputType.TYPE_NUMBER_FLAG_SIGNED

                if (prefs.contains(f.key)) {
                    val v = prefs.getFloat(f.key, 0f)
                    setText(if (f.title == "maf") df1.format(v) else v.toInt().toString())
                } else {
                    setText("")
                }
            }

            til.addView(et)
            container.addView(til)
            inputMap[f.key] = et
        }

        AlertDialog.Builder(this)
            .setTitle("Alert Thresholds")
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                val ed = prefs.edit()
                for (f in alertFields) {
                    val et = inputMap[f.key] ?: continue
                    val txt = et.text?.toString()?.trim().orEmpty()
                    if (txt.isBlank()) {
                        ed.remove(f.key)
                    } else {
                        val v = txt.toFloatOrNull()
                        if (v != null) ed.putFloat(f.key, v)
                    }
                }
                ed.apply()

                // ✅ อัปเดตสีบนหน้าจอทันที ตาม threshold ใหม่
                updateAllColorsFromDisplayedValues()
            }
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Disable All") { _, _ ->
                val ed = prefs.edit()
                for (f in alertFields) ed.remove(f.key)
                ed.apply()

                updateAllColorsFromDisplayedValues()
            }
            .show()
    }

    // =========================
    // Threshold color helpers
    // =========================
    private fun isExceeded(thrKey: String, value: Float?): Boolean {
        if (value == null) return false
        if (!prefs.contains(thrKey)) return false
        val thr = prefs.getFloat(thrKey, 0f)
        return value > thr
    }

    private fun setValueColor(tv: TextView, exceeded: Boolean) {
        tv.setTextColor(if (exceeded) exceedColor else normalColor)
    }

    private fun parseFloatFromText(tv: TextView): Float? {
        val s = tv.text?.toString()?.trim().orEmpty()
        if (s.isBlank() || s == "--") return null
        return s.replace(",", "").toFloatOrNull()
    }

    private fun updateAllColorsFromDisplayedValues() {
        setValueColor(tvSpeedValue, isExceeded(THR_SPEED, parseFloatFromText(tvSpeedValue)))
        setValueColor(tvRpmValue, isExceeded(THR_RPM, parseFloatFromText(tvRpmValue)))
        setValueColor(tvCoolantValue, isExceeded(THR_COOLANT, parseFloatFromText(tvCoolantValue)))
        setValueColor(tvIntakeValue, isExceeded(THR_INTAKE, parseFloatFromText(tvIntakeValue)))
        setValueColor(tvMafValue, isExceeded(THR_MAF, parseFloatFromText(tvMafValue)))
        setValueColor(tvMapValue, isExceeded(THR_MAP, parseFloatFromText(tvMapValue)))
        setValueColor(tvThrottleValue, isExceeded(THR_THROTTLE, parseFloatFromText(tvThrottleValue)))
        setValueColor(tvTimingValue, isExceeded(THR_TIMING, parseFloatFromText(tvTimingValue)))
        setValueColor(tvLoadValue, isExceeded(THR_LOAD, parseFloatFromText(tvLoadValue)))
        setValueColor(tvFuelValue, isExceeded(THR_FUEL, parseFloatFromText(tvFuelValue)))
    }

    // =========================
    // UI helpers
    // =========================
    private fun renderDashes() {
        tvSpeedValue.text = "--"
        tvRpmValue.text = "--"
        tvCoolantValue.text = "--"
        tvIntakeValue.text = "--"
        tvMafValue.text = "--"
        tvMapValue.text = "--"
        tvThrottleValue.text = "--"
        tvTimingValue.text = "--"
        tvLoadValue.text = "--"
        tvFuelValue.text = "--"

        // ✅ กลับเป็นสีปกติ
        setValueColor(tvSpeedValue, false)
        setValueColor(tvRpmValue, false)
        setValueColor(tvCoolantValue, false)
        setValueColor(tvIntakeValue, false)
        setValueColor(tvMafValue, false)
        setValueColor(tvMapValue, false)
        setValueColor(tvThrottleValue, false)
        setValueColor(tvTimingValue, false)
        setValueColor(tvLoadValue, false)
        setValueColor(tvFuelValue, false)
    }

    private fun setStatus(msg: String) {
        tvSubTitle.text = msg
    }

    private fun setButtonState(connected: Boolean, connecting: Boolean) {
        btnObdToggle.isEnabled = !connecting
        btnObdToggle.text = when {
            connecting -> "CONNECTING..."
            connected -> "DISCONNECT OBD2 (BLUETOOTH)"
            else -> "CONNECT OBD2 (BLUETOOTH)"
        }
    }

    // =========================
    // Permission + Service control
    // =========================
    private fun ensurePermissionsThenStart() {
        val need = mutableListOf<String>()

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            need += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                need += Manifest.permission.BLUETOOTH_CONNECT
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                need += Manifest.permission.POST_NOTIFICATIONS
            }
        }

        if (need.isNotEmpty()) {
            requestPermsLauncher.launch(need.toTypedArray())
            return
        }
        startObdService()
    }

    private fun startObdService() {
        val i = Intent(this, ObdForegroundService::class.java).apply {
            action = ObdForegroundService.ACTION_START
            putExtra(ObdForegroundService.EXTRA_DEVICE_NAME, PAIRED_OBD_DEVICE_NAME)
            putExtra(ObdForegroundService.EXTRA_REFRESH_MS, refreshIntervalMs)
        }
        ContextCompat.startForegroundService(this, i)
        setStatus("Starting service...")
        setButtonState(connected = false, connecting = true)
    }

    private fun stopObdService() {
        lastConnected = false
        lastConnecting = false
        renderDashes()
        setStatus("Disconnecting...")
        setButtonState(connected = false, connecting = false)

        val i = Intent(this, ObdForegroundService::class.java).apply {
            action = ObdForegroundService.ACTION_STOP
        }
        startService(i)
    }
}