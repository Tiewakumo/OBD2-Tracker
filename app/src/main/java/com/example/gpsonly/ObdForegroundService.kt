package com.example.gpsonly

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.roundToInt

class ObdForegroundService : Service() {

    companion object {
        private const val TAG = "ObdForegroundService"

        const val ACTION_START = "com.example.gpsonly.action.OBD_START"
        const val ACTION_STOP = "com.example.gpsonly.action.OBD_STOP"
        const val ACTION_UPDATE = "com.example.gpsonly.action.OBD_UPDATE"

        const val ACTION_SET_REFRESH = "com.example.gpsonly.action.OBD_SET_REFRESH"
        const val EXTRA_REFRESH_MS = "extra_refresh_ms"

        const val EXTRA_DEVICE_NAME = "extra_device_name"
        const val EXTRA_STATUS = "extra_status"
        const val EXTRA_CONNECTED = "extra_connected"
        const val EXTRA_CONNECTING = "extra_connecting"

        const val EXTRA_SPEED = "speed"
        const val EXTRA_RPM = "rpm"
        const val EXTRA_COOLANT = "coolant"
        const val EXTRA_INTAKE = "intake"
        const val EXTRA_MAF = "maf"
        const val EXTRA_MAP = "map"
        const val EXTRA_THROTTLE = "throttle"
        const val EXTRA_TIMING = "timing"
        const val EXTRA_LOAD = "load"
        const val EXTRA_FUEL = "fuel"

        private val SPP_UUID: UUID =
            UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        private const val CONNECT_TIMEOUT_MS = 8000L

        private const val CHANNEL_ID = "obd_channel"
        private const val NOTIF_ID = 2001
        private const val ALERT_CHANNEL_ID = "obd_alerts"

        private const val PREF = "obd_fg_pref"
        private const val KEY_RUNNING = "running"
        private const val KEY_DEVICE = "device_name"
        private const val KEY_REFRESH = "refresh_ms"

        private const val MAIN_PREFS = "gpsonly_prefs"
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

        private const val TB_BASE_URL = "https://tboard.ngrok.app"
        private const val TB_DEVICE_TOKEN = "AJOTqwSvpClBsEFynp6t"
        private const val TB_MIN_SEND_INTERVAL_MS = 800L
    }

    // ✅ Refresh rate 1–5 sec
    @Volatile private var refreshMs: Long = 1000L
    private fun setRefresh(ms: Long) { refreshMs = ms.coerceIn(1000L, 5000L) }

    private val exceededState = HashMap<String, Boolean>()

    data class ObdSnapshot(
        val speed: Int? = null,
        val rpm: Int? = null,
        val coolant: Int? = null,
        val intake: Int? = null,
        val maf: Float? = null,
        val map: Int? = null,
        val throttle: Int? = null,
        val timing: Int? = null,
        val load: Int? = null,
        val fuel: Int? = null
    ) {
        fun merge(newer: ObdSnapshot): ObdSnapshot = ObdSnapshot(
            speed = newer.speed ?: speed,
            rpm = newer.rpm ?: rpm,
            coolant = newer.coolant ?: coolant,
            intake = newer.intake ?: intake,
            maf = newer.maf ?: maf,
            map = newer.map ?: map,
            throttle = newer.throttle ?: throttle,
            timing = newer.timing ?: timing,
            load = newer.load ?: load,
            fuel = newer.fuel ?: fuel
        )

        fun isAllNull(): Boolean =
            speed == null && rpm == null && coolant == null && intake == null &&
                    maf == null && map == null && throttle == null && timing == null &&
                    load == null && fuel == null
    }

    @Volatile private var lastSnap: ObdSnapshot? = null

    private var btAdapter: BluetoothAdapter? = null
    private var btSocket: BluetoothSocket? = null
    private var inStream: InputStream? = null
    private var outStream: OutputStream? = null

    private val isConnected = AtomicBoolean(false)
    private val isConnecting = AtomicBoolean(false)
    private val isReading = AtomicBoolean(false)
    @Volatile private var readThread: Thread? = null

    private val fused by lazy { LocationServices.getFusedLocationProviderClient(this) }
    @Volatile private var lastLat: Double? = null
    @Volatile private var lastLon: Double? = null
    @Volatile private var lastAcc: Float? = null
    @Volatile private var lastTimeMs: Long? = null

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            lastLat = loc.latitude
            lastLon = loc.longitude
            lastAcc = loc.accuracy
            lastTimeMs = loc.time
        }
    }

    private val httpClient = OkHttpClient()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private var lastDebugLogMs: Long = 0L
    private val debugLogEveryMs = 10_000L

    @Volatile private var lastTbSendMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        btAdapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {

            ACTION_START -> {
                val name = intent.getStringExtra(EXTRA_DEVICE_NAME) ?: ""
                if (name.isBlank()) return START_NOT_STICKY

                val ms = intent.getLongExtra(EXTRA_REFRESH_MS, 1000L)
                setRefresh(ms)

                startAsForeground("Starting OBD2 + GPS...")

                getSharedPreferences(PREF, MODE_PRIVATE).edit()
                    .putBoolean(KEY_RUNNING, true)
                    .putString(KEY_DEVICE, name)
                    .putLong(KEY_REFRESH, refreshMs)
                    .apply()

                startLocationIfPermitted()
                connectAndStart(name)
            }

            ACTION_SET_REFRESH -> {
                val ms = intent.getLongExtra(EXTRA_REFRESH_MS, refreshMs)
                setRefresh(ms)
                getSharedPreferences(PREF, MODE_PRIVATE).edit()
                    .putLong(KEY_REFRESH, refreshMs)
                    .apply()
            }

            ACTION_STOP -> stopSelfSafely("Disconnected")

            else -> {
                val pref = getSharedPreferences(PREF, MODE_PRIVATE)
                val running = pref.getBoolean(KEY_RUNNING, false)
                val name = pref.getString(KEY_DEVICE, "") ?: ""
                val savedRefresh = pref.getLong(KEY_REFRESH, 1000L)

                if (running && name.isNotBlank()) {
                    setRefresh(savedRefresh)
                    startAsForeground("Restoring OBD2 + GPS...")
                    startLocationIfPermitted()
                    connectAndStart(name)
                    return START_STICKY
                } else stopSelf()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopSelfSafely("Service destroyed")
        super.onDestroy()
    }

    // ===== Notification =====
    private fun createNotificationChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "OBD2 Service", NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(ALERT_CHANNEL_ID, "OBD Alerts", NotificationManager.IMPORTANCE_HIGH)
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val piFlags =
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0) or
                    PendingIntent.FLAG_UPDATE_CURRENT
        val pi = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("GPSOnly - OBD2 + GPS")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun startAsForeground(text: String) {
        val notif = buildNotification(text)
        val type = if (Build.VERSION.SDK_INT >= 29) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        } else 0
        ServiceCompat.startForeground(this, NOTIF_ID, notif, type)
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun postAlertNotification(param: String, value: String, thr: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

        val id = (param.hashCode() and 0x7fffffff)

        val openIntent = Intent(this, MainActivity::class.java)
        val piFlags =
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0) or
                    PendingIntent.FLAG_UPDATE_CURRENT
        val pi = PendingIntent.getActivity(this, id, openIntent, piFlags)

        val n = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("OBD Alert: $param exceeded")
            .setContentText("$param = $value  >  $thr")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        nm.notify(id, n)
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    // ===== GPS =====
    private fun hasFineLocation(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun startLocationIfPermitted() {
        if (!hasFineLocation()) return
        val req = LocationRequest.Builder(2000L)
            .setMinUpdateIntervalMillis(1000L)
            .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
            .build()
        fused.requestLocationUpdates(req, locationCallback, Looper.getMainLooper())
    }

    private fun stopLocation() {
        fused.removeLocationUpdates(locationCallback)
    }

    // ===== Broadcast =====
    private fun sendUpdate(status: String, connected: Boolean, connecting: Boolean, snap: ObdSnapshot? = null) {
        val i = Intent(ACTION_UPDATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATUS, status)
            putExtra(EXTRA_CONNECTED, connected)
            putExtra(EXTRA_CONNECTING, connecting)

            snap?.speed?.let { putExtra(EXTRA_SPEED, it) }
            snap?.rpm?.let { putExtra(EXTRA_RPM, it) }
            snap?.coolant?.let { putExtra(EXTRA_COOLANT, it) }
            snap?.intake?.let { putExtra(EXTRA_INTAKE, it) }
            snap?.maf?.let { putExtra(EXTRA_MAF, it) }
            snap?.map?.let { putExtra(EXTRA_MAP, it) }
            snap?.throttle?.let { putExtra(EXTRA_THROTTLE, it) }
            snap?.timing?.let { putExtra(EXTRA_TIMING, it) }
            snap?.load?.let { putExtra(EXTRA_LOAD, it) }
            snap?.fuel?.let { putExtra(EXTRA_FUEL, it) }
        }
        sendBroadcast(i)
    }

    // ===== Connect =====
    private fun hasBtConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                    PackageManager.PERMISSION_GRANTED
        } else true
    }

    private fun connectAndStart(deviceName: String) {
        if (isConnecting.getAndSet(true)) return

        sendUpdate("Connecting OBD2...", connected = false, connecting = true)
        updateNotification("Connecting OBD2...")

        thread(name = "obd-connect") {
            try {
                stopReading(joinMs = 300)
                disconnectSocket()

                val adapter = btAdapter ?: throw IllegalStateException("Bluetooth adapter is null")
                if (!adapter.isEnabled) throw IllegalStateException("Bluetooth disabled")
                if (!hasBtConnectPermission()) throw IllegalStateException("Bluetooth permission missing")

                val device = findPairedDeviceByName(adapter, deviceName)
                    ?: throw IllegalStateException("Paired device not found: $deviceName")

                val socket = createSocketWithFallback(device)
                btSocket = socket

                connectWithTimeout(socket, CONNECT_TIMEOUT_MS)

                inStream = socket.inputStream
                outStream = socket.outputStream

                isConnected.set(true)
                isConnecting.set(false)

                val st = if (hasFineLocation()) "Receiving OBD2 + GPS ✅" else "Receiving OBD2 ✅ (GPS denied)"
                sendUpdate(st, connected = true, connecting = false)
                updateNotification(st)

                startReading()

            } catch (e: Exception) {
                Log.e(TAG, "connect error", e)
                isConnected.set(false)
                isConnecting.set(false)
                stopReading(joinMs = 300)
                disconnectSocket()

                sendUpdate("OBD connect failed: ${e.message}", connected = false, connecting = false)
                updateNotification("OBD connect failed")
            }
        }
    }

    private fun stopSelfSafely(status: String) {
        isConnected.set(false)
        isConnecting.set(false)

        exceededState.clear()
        lastSnap = null

        stopReading(joinMs = 500)
        disconnectSocket()
        stopLocation()

        getSharedPreferences(PREF, MODE_PRIVATE).edit()
            .putBoolean(KEY_RUNNING, false)
            .apply()

        sendUpdate(status, connected = false, connecting = false)
        updateNotification(status)

        stopForegroundCompat()
        stopSelf()
    }

    @SuppressLint("MissingPermission")
    private fun findPairedDeviceByName(adapter: BluetoothAdapter, deviceName: String): BluetoothDevice? {
        if (!hasBtConnectPermission()) return null
        return try {
            adapter.bondedDevices.firstOrNull { d ->
                d.name?.equals(deviceName, ignoreCase = true) == true
            }
        } catch (_: SecurityException) {
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun createSocketWithFallback(device: BluetoothDevice): BluetoothSocket {
        return try {
            device.createRfcommSocketToServiceRecord(SPP_UUID)
        } catch (_: Exception) {
            device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
        }
    }

    private fun connectWithTimeout(socket: BluetoothSocket, timeoutMs: Long) {
        var err: Exception? = null
        val t = Thread {
            try { socket.connect() } catch (e: Exception) { err = e }
        }
        t.start()
        t.join(timeoutMs)

        if (t.isAlive) {
            try { socket.close() } catch (_: Exception) {}
            throw RuntimeException("Connect timeout (${timeoutMs}ms)")
        }
        err?.let { throw it }
    }

    private fun disconnectSocket() {
        try { inStream?.close() } catch (_: Exception) {}
        try { outStream?.close() } catch (_: Exception) {}
        try { btSocket?.close() } catch (_: Exception) {}
        inStream = null
        outStream = null
        btSocket = null
    }

    // ===== Reading loop =====
    private fun startReading() {
        if (isReading.getAndSet(true)) return

        readThread = thread(name = "obd-read", start = true) {
            while (isReading.get() && isConnected.get()) {
                val loopStart = SystemClock.elapsedRealtime()
                try {
                    val raw = sendElmSafe("012F", timeoutMs = 1500L) ?: break

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastDebugLogMs >= debugLogEveryMs) {
                        lastDebugLogMs = now
                        Log.d(TAG, "RAW_012F=\n$raw")
                    }

                    val snap = parseTextSnapshotFromBlock(raw)
                    if (snap != null && !snap.isAllNull()) {
                        lastSnap = (lastSnap ?: ObdSnapshot()).merge(snap)

                        lastSnap?.let { checkThresholdAndNotify(it) }

                        val st = if (hasFineLocation()) "Receiving OBD2 + GPS ✅" else "Receiving OBD2 ✅ (GPS denied)"
                        sendUpdate(st, connected = true, connecting = false, snap = lastSnap)
                        updateNotification(st)

                        lastSnap?.let { sendTelemetryToThingsBoard(it) }
                    } else {
                        val st = if (hasFineLocation()) "Receiving OBD2 + GPS ✅" else "Receiving OBD2 ✅ (GPS denied)"
                        sendUpdate(st, connected = true, connecting = false, snap = null)
                    }

                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    val msg = e.message ?: ""
                    if (msg.contains("not connected", true)) break
                    Log.e(TAG, "read loop error", e)
                }

                val elapsed = SystemClock.elapsedRealtime() - loopStart
                val sleepMs = (refreshMs - elapsed).coerceAtLeast(150L)
                try { Thread.sleep(sleepMs) } catch (_: InterruptedException) { break }
            }
        }
    }

    private fun stopReading(joinMs: Long = 0) {
        isReading.set(false)
        readThread?.interrupt()
        if (joinMs > 0) {
            try { readThread?.join(joinMs) } catch (_: Exception) {}
        }
        readThread = null
    }

    // ===== Alert logic =====
    private fun checkThresholdAndNotify(s: ObdSnapshot) {
        val p = getSharedPreferences(MAIN_PREFS, MODE_PRIVATE)

        checkOne(p, "speed", THR_SPEED, s.speed?.toFloat()) { v, t ->
            postAlertNotification("speed", v.toInt().toString(), t.toInt().toString())
        }
        checkOne(p, "rpm", THR_RPM, s.rpm?.toFloat()) { v, t ->
            postAlertNotification("rpm", v.toInt().toString(), t.toInt().toString())
        }
        checkOne(p, "coolant", THR_COOLANT, s.coolant?.toFloat()) { v, t ->
            postAlertNotification("coolant", v.toInt().toString(), t.toInt().toString())
        }
        checkOne(p, "intake", THR_INTAKE, s.intake?.toFloat()) { v, t ->
            postAlertNotification("intake", v.toInt().toString(), t.toInt().toString())
        }
        checkOne(p, "maf", THR_MAF, s.maf) { v, t ->
            postAlertNotification("maf", String.format("%.1f", v), String.format("%.1f", t))
        }
        checkOne(p, "map", THR_MAP, s.map?.toFloat()) { v, t ->
            postAlertNotification("map", v.toInt().toString(), t.toInt().toString())
        }
        checkOne(p, "throttle", THR_THROTTLE, s.throttle?.toFloat()) { v, t ->
            postAlertNotification("throttle", v.toInt().toString(), t.toInt().toString())
        }
        checkOne(p, "timing", THR_TIMING, s.timing?.toFloat()) { v, t ->
            postAlertNotification("timing", v.toInt().toString(), t.toInt().toString())
        }
        checkOne(p, "load", THR_LOAD, s.load?.toFloat()) { v, t ->
            postAlertNotification("load", v.toInt().toString(), t.toInt().toString())
        }
        checkOne(p, "fuel", THR_FUEL, s.fuel?.toFloat()) { v, t ->
            postAlertNotification("fuel", v.toInt().toString(), t.toInt().toString())
        }
    }

    private inline fun checkOne(
        prefs: SharedPreferences,
        name: String,
        key: String,
        value: Float?,
        onTrigger: (value: Float, thr: Float) -> Unit
    ) {
        if (value == null || !prefs.contains(key)) {
            exceededState[name] = false
            return
        }

        val thr = prefs.getFloat(key, 0f)
        val nowExceeded = value > thr
        val prev = exceededState[name] ?: false

        if (nowExceeded && !prev) onTrigger(value, thr)
        exceededState[name] = nowExceeded
    }

    // ===== Safe send =====
    @Synchronized
    private fun sendElmSafe(cmd: String, timeoutMs: Long): String? {
        val out = outStream ?: return null
        val input = inStream ?: return null
        if (!isConnected.get() || !isReading.get()) return null

        out.write((cmd.trim() + "\r").toByteArray())
        out.flush()

        return readUntilIdle(input, timeoutMs = timeoutMs, idleMs = 200L)
    }

    private fun readUntilIdle(input: InputStream, timeoutMs: Long, idleMs: Long): String {
        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        val buf = ByteArray(256)

        var lastDataTime = 0L
        var gotAny = false

        while (System.currentTimeMillis() < deadline) {
            val available = try { input.available() } catch (_: Exception) { 0 }
            if (available > 0) {
                val n = input.read(buf, 0, minOf(buf.size, available))
                if (n > 0) {
                    gotAny = true
                    lastDataTime = System.currentTimeMillis()
                    sb.append(String(buf, 0, n))
                }
            } else {
                if (gotAny && (System.currentTimeMillis() - lastDataTime) >= idleMs) break
                Thread.sleep(10)
            }
        }
        return sb.toString()
    }

    private fun parseTextSnapshotFromBlock(raw: String): ObdSnapshot? {
        val s = raw.replace("\r", "\n")
        val lines = s.split("\n").map { it.trim() }.filter { it.isNotBlank() }

        fun firstNumber(line: String): String? =
            Regex("""-?\d+(?:\.\d+)?""").find(line)?.value

        fun findLine(vararg keys: String): String? =
            lines.firstOrNull { ln -> keys.any { k -> ln.contains(k, ignoreCase = true) } }

        fun findInt(vararg keys: String): Int? =
            findLine(*keys)?.let { firstNumber(it) }?.toDoubleOrNull()?.roundToInt()

        fun findFloat(vararg keys: String): Float? =
            findLine(*keys)?.let { firstNumber(it) }?.toFloatOrNull()

        val speed = findInt("Vehicle speed", "Vehicle Speed Sensor")
        val rpm = findInt("Engine RPM")
        val coolant = findInt("Engine coolant temperature", "Coolant")
        val intake = findInt("Intake air temperature", "Intake")
        val maf = findFloat("MAF air flow rate", "MAF", "Mass Air Flow")
        val map = findInt("Intake manifold absolute pressure", "Intake manifold pressure", "MAP")
        val throttle = findInt("Throttle position", "Throttle")
        val timing = findInt("Ignition timing advance", "Ignition Timing Advance", "Timing")
        val load = findInt("Calculated Load Value", "Calculated load", "Load")
        val fuel = findInt("Fuel Tank Level Input", "Fuel Level Input", "Fuel Level", "Fuel")

        val snap = ObdSnapshot(speed, rpm, coolant, intake, maf, map, throttle, timing, load, fuel)
        return if (snap.isAllNull()) null else snap
    }

    private fun sendTelemetryToThingsBoard(snap: ObdSnapshot) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTbSendMs < TB_MIN_SEND_INTERVAL_MS) return
        lastTbSendMs = now

        if (TB_DEVICE_TOKEN.isBlank()) {
            Log.e(TAG, "TB token is blank")
            return
        }

        val values = JSONObject().apply {
            snap.speed?.let { put("speed", it) }
            snap.rpm?.let { put("rpm", it) }
            snap.coolant?.let { put("coolant", it) }
            snap.intake?.let { put("intake", it) }
            snap.maf?.let { put("maf", it) }
            snap.map?.let { put("map", it) }
            snap.throttle?.let { put("throttle", it) }
            snap.timing?.let { put("timing", it) }
            snap.load?.let { put("load", it) }
            snap.fuel?.let { put("fuel", it) }

            lastLat?.let { put("lat", it) }
            lastLon?.let { put("lon", it) }
            lastAcc?.let { put("acc", it) }
            lastTimeMs?.let { put("time_ms", it) }
        }

        val base = TB_BASE_URL.trimEnd('/')
        val url = "$base/api/v1/$TB_DEVICE_TOKEN/telemetry"
        Log.d(TAG, "TB POST -> $url payload=$values")

        val req = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .post(values.toString().toRequestBody(jsonMedia))
            .build()

        httpClient.newCall(req).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                Log.e(TAG, "TB send failed", e)
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                val body = try { response.body?.string() } catch (_: Exception) { null }
                Log.d(TAG, "TB resp code=${response.code} body=$body")
                response.close()
            }
        })
    }
}