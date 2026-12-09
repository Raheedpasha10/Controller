package com.macgamepad.controller.bt

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.macgamepad.controller.MainActivity
import com.macgamepad.controller.input.InputState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/**
 * Service that owns the Bluetooth HID session and sends input reports.
 *
 * Lifecycle:
 *  - The activity only *binds* to this service. Nothing Bluetooth-related or
 *    foreground-related happens until [startSession], which the activity calls
 *    after the Bluetooth permissions are granted. (Starting a
 *    `connectedDevice` foreground service without BLUETOOTH_CONNECT throws a
 *    SecurityException on Android 14+, which crashed the app at launch.)
 *  - [startSession] promotes the service to foreground so the controller keeps
 *    working while the screen is off or another app is open.
 *
 * Threading: all HID reports are sent from one dedicated thread. Input updates
 * only store the latest state and wake that thread, so the newest state is
 * always delivered (no dropped releases) and reports never pile up.
 */
class GamepadService : Service(), SensorEventListener {

    companion object {
        private const val TAG = "GamepadService"
        private const val NOTIFICATION_ID = 901
        private const val CHANNEL_ID = "macgamepad_service_channel"

        /** Minimum spacing between reports (125 Hz), keeps the BT queue from saturating. */
        private const val MIN_REPORT_INTERVAL_MS = 8L
        /** Idle keep-alive interval in gamepad mode. */
        private const val HEARTBEAT_INTERVAL_MS = 200L

        enum class Mode {
            GAMEPAD,
            KEYBOARD
        }
    }

    inner class LocalBinder : Binder() {
        fun getService(): GamepadService = this@GamepadService
    }

    private val binder = LocalBinder()

    private val _mode = kotlinx.coroutines.flow.MutableStateFlow(Mode.GAMEPAD)
    val mode: kotlinx.coroutines.flow.StateFlow<Mode> = _mode

    @Volatile var sensitivity: Float = 1.0f
    @Volatile var deadZone: Float = 0.15f
    @Volatile var gyroEnabled: Boolean = false

    private var sensorManager: SensorManager? = null
    private var gyroSensor: Sensor? = null
    private val gyroLock = Any()
    private var gyroAccumX = 0f
    private var gyroAccumY = 0f
    private var gyroListening = false

    lateinit var btService: BluetoothGamepadService
        private set

    private lateinit var senderExecutor: java.util.concurrent.ExecutorService
    private lateinit var senderDispatcher: ExecutorCoroutineDispatcher
    private lateinit var serviceScope: CoroutineScope
    private var senderJob: Job? = null
    private val inputSignal = Channel<Unit>(Channel.CONFLATED)

    @Volatile private var currentInputState = InputState()
    @Volatile private var isForeground = false
    @Volatile private var sessionActive = false

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Creating GamepadService")
        createNotificationChannel()
        btService = BluetoothGamepadService(applicationContext)
        if (hasBluetoothConnectPermission()) btService.restoreNameIfPending()
        senderExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "hid-sender").apply { priority = Thread.MAX_PRIORITY }
        }
        senderDispatcher = senderExecutor.asCoroutineDispatcher()
        serviceScope = CoroutineScope(SupervisorJob() + senderDispatcher)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        gyroSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!sessionActive) {
            // Started without a session (e.g. restarted by the system): nothing to do.
            stopSelf(startId)
            return START_NOT_STICKY
        }
        promoteToForeground()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private fun hasBluetoothConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    // ================================================================
    // Session control
    // ================================================================

    /** Start the Bluetooth HID session. Call only after permissions are granted. */
    fun startSession() {
        sessionActive = true
        try {
            // Plain startService (the app is in the foreground when the user taps
            // Connect). onStartCommand then *tries* to go foreground. Unlike
            // startForegroundService, a refused promotion here can never turn
            // into a "did not call startForeground" crash.
            startService(Intent(this, GamepadService::class.java))
        } catch (e: Exception) {
            // Background-start limits or OEM policy. The session still works while the app is open.
            Log.w(TAG, "Could not start service", e)
        }
        btService.setMode(_mode.value)
        btService.initialize()
        startSender()
    }

    /** Stop the session, release Bluetooth and leave the foreground state. */
    fun stopSession() {
        sessionActive = false
        stopSender()
        btService.shutdown()
        leaveForeground()
        stopSelf()
    }

    fun setMode(newMode: Mode) {
        if (_mode.value == newMode) return
        Log.i(TAG, "Switching mode to: $newMode")
        _mode.value = newMode
        btService.setMode(newMode)
        // Release everything held in the previous mode.
        currentInputState = InputState()
        inputSignal.trySend(Unit)
    }

    fun updatePreferences(sens: Float, dz: Float, gyro: Boolean, autoReconnect: Boolean) {
        sensitivity = sens
        deadZone = dz
        btService.autoReconnect = autoReconnect
        val changed = gyroEnabled != gyro
        gyroEnabled = gyro
        if (changed && senderJob?.isActive == true) {
            if (gyro) registerGyroListener() else unregisterGyroListener()
        }
    }

    /** Store the newest input state and wake the sender. Safe to call from any thread. */
    fun updateInputState(state: InputState) {
        currentInputState = state
        inputSignal.trySend(Unit)
    }

    // ================================================================
    // Sender loop
    // ================================================================

    private fun startSender() {
        if (senderJob?.isActive == true) return
        if (gyroEnabled) registerGyroListener()
        senderJob = serviceScope.launch {
            val keyboardBuffer = ByteBuffer.allocate(KeyboardHidDescriptor.KEYBOARD_REPORT_SIZE)
            val mouseBuffer = ByteBuffer.allocate(KeyboardHidDescriptor.MOUSE_REPORT_SIZE)
            var lastSentKeys: List<Byte> = emptyList()
            var mouseWasMoving = false
            var lastSendAt = 0L
            var wasConnected = false

            while (isActive) {
                val continuous = gyroEnabled || _mode.value == Mode.KEYBOARD
                val wait = if (continuous) MIN_REPORT_INTERVAL_MS else HEARTBEAT_INTERVAL_MS
                withTimeoutOrNull(wait) { inputSignal.receive() }

                val connected =
                    btService.connectionState.value == BluetoothGamepadService.ConnectionState.CONNECTED
                if (!connected) {
                    wasConnected = false
                    lastSentKeys = emptyList()
                    mouseWasMoving = false
                    drainGyro()
                    continue
                }

                // Respect the minimum report spacing.
                val sinceLast = SystemClock.elapsedRealtime() - lastSendAt
                if (sinceLast < MIN_REPORT_INTERVAL_MS) delay(MIN_REPORT_INTERVAL_MS - sinceLast)

                val state = currentInputState
                val (gx, gy) = drainGyro()

                when (_mode.value) {
                    Mode.GAMEPAD -> {
                        val out = if (gyroEnabled && (gx != 0f || gy != 0f)) {
                            state.copy(
                                rightStickX = (state.rightStickX + gx / 60f).coerceIn(-1f, 1f),
                                rightStickY = (state.rightStickY + gy / 60f).coerceIn(-1f, 1f)
                            )
                        } else state
                        btService.sendReport(out)
                    }
                    Mode.KEYBOARD -> {
                        val keys = getKeyboardKeys(state)
                        if (keys != lastSentKeys || !wasConnected) {
                            sendKeyboardReport(keys, keyboardBuffer)
                            lastSentKeys = keys
                        }
                        val stickX = if (gyroEnabled) state.rightStickX * 32f * sensitivity else 0f
                        val stickY = if (gyroEnabled) state.rightStickY * 32f * sensitivity else 0f
                        val dx = (stickX + gx).toInt().coerceIn(-127, 127)
                        val dy = (stickY + gy).toInt().coerceIn(-127, 127)
                        if (dx != 0 || dy != 0) {
                            sendMouseReport(dx.toByte(), dy.toByte(), 0, mouseBuffer)
                            mouseWasMoving = true
                        } else if (mouseWasMoving) {
                            sendMouseReport(0, 0, 0, mouseBuffer)
                            mouseWasMoving = false
                        }
                    }
                }
                wasConnected = true
                lastSendAt = SystemClock.elapsedRealtime()
            }
        }
    }

    private fun stopSender() {
        senderJob?.cancel()
        senderJob = null
        unregisterGyroListener()
        currentInputState = InputState()
    }

    // ================================================================
    // Gyroscope
    // ================================================================

    private fun registerGyroListener() {
        val manager = sensorManager ?: return
        val sensor = gyroSensor ?: return
        if (gyroListening) return
        gyroListening = manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
    }

    private fun unregisterGyroListener() {
        if (gyroListening) sensorManager?.unregisterListener(this)
        gyroListening = false
        drainGyro()
    }

    private fun drainGyro(): Pair<Float, Float> = synchronized(gyroLock) {
        val r = gyroAccumX to gyroAccumY
        gyroAccumX = 0f
        gyroAccumY = 0f
        r
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || !gyroEnabled || event.sensor.type != Sensor.TYPE_GYROSCOPE) return
        val pitch = event.values[0]
        val yaw = event.values[1]
        synchronized(gyroLock) {
            gyroAccumX += -yaw * 160f * sensitivity
            gyroAccumY += -pitch * 160f * sensitivity
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ================================================================
    // Keyboard / mouse reports
    // ================================================================

    private fun getKeyboardKeys(state: InputState): List<Byte> {
        val keys = mutableListOf<Byte>()
        if (state.leftStickY < -0.4f) keys.add(KeyboardHidDescriptor.Keycodes.W)
        if (state.leftStickY > 0.4f) keys.add(KeyboardHidDescriptor.Keycodes.S)
        if (state.leftStickX < -0.4f) keys.add(KeyboardHidDescriptor.Keycodes.A)
        if (state.leftStickX > 0.4f) keys.add(KeyboardHidDescriptor.Keycodes.D)

        if (!gyroEnabled) {
            if (state.rightStickY < -0.4f) keys.add(KeyboardHidDescriptor.Keycodes.I)
            if (state.rightStickY > 0.4f) keys.add(KeyboardHidDescriptor.Keycodes.K)
            if (state.rightStickX < -0.4f) keys.add(KeyboardHidDescriptor.Keycodes.J)
            if (state.rightStickX > 0.4f) keys.add(KeyboardHidDescriptor.Keycodes.L)
        }

        if (state.dpadUp) keys.add(KeyboardHidDescriptor.Keycodes.UP)
        if (state.dpadDown) keys.add(KeyboardHidDescriptor.Keycodes.DOWN)
        if (state.dpadLeft) keys.add(KeyboardHidDescriptor.Keycodes.LEFT)
        if (state.dpadRight) keys.add(KeyboardHidDescriptor.Keycodes.RIGHT)

        if (state.buttonA) keys.add(KeyboardHidDescriptor.Keycodes.Z)
        if (state.buttonB) keys.add(KeyboardHidDescriptor.Keycodes.X)
        if (state.buttonX) keys.add(KeyboardHidDescriptor.Keycodes.C)
        if (state.buttonY) keys.add(KeyboardHidDescriptor.Keycodes.V)

        if (state.buttonL1) keys.add(KeyboardHidDescriptor.Keycodes.E)
        if (state.buttonR1) keys.add(KeyboardHidDescriptor.Keycodes.U)

        if (state.leftTrigger > 0.4f) keys.add(KeyboardHidDescriptor.Keycodes.Q)
        if (state.rightTrigger > 0.4f) keys.add(KeyboardHidDescriptor.Keycodes.O)

        if (state.buttonL3) keys.add(KeyboardHidDescriptor.Keycodes.F)
        if (state.buttonR3) keys.add(KeyboardHidDescriptor.Keycodes.H)

        if (state.buttonStart) keys.add(KeyboardHidDescriptor.Keycodes.EQUALS)
        if (state.buttonSelect) keys.add(KeyboardHidDescriptor.Keycodes.MINUS)

        // A boot keyboard report carries at most 6 keys.
        return if (keys.size > 6) keys.subList(0, 6).toList() else keys
    }

    private fun sendKeyboardReport(keys: List<Byte>, buffer: ByteBuffer) {
        buffer.clear()
        buffer.put(0x00) // modifiers
        buffer.put(0x00) // reserved
        for (i in 0 until 6) buffer.put(keys.getOrElse(i) { KeyboardHidDescriptor.Keycodes.NONE })
        btService.sendRawReport(KeyboardHidDescriptor.KEYBOARD_REPORT_ID.toInt(), buffer.array().copyOf())
    }

    private fun sendMouseReport(dx: Byte, dy: Byte, buttons: Byte, buffer: ByteBuffer) {
        buffer.clear()
        buffer.put(buttons)
        buffer.put(dx)
        buffer.put(dy)
        buffer.put(0x00) // wheel
        btService.sendRawReport(KeyboardHidDescriptor.MOUSE_REPORT_ID.toInt(), buffer.array().copyOf())
    }

    /** Touchpad drag (PS5 skin). Runs on the sender thread. */
    fun sendMouseMovement(dx: Float, dy: Float) {
        val rx = (dx * sensitivity).toInt().coerceIn(-127, 127).toByte()
        val ry = (dy * sensitivity).toInt().coerceIn(-127, 127).toByte()
        if (rx.toInt() == 0 && ry.toInt() == 0) return
        serviceScope.launch {
            sendMouseReport(rx, ry, 0, ByteBuffer.allocate(KeyboardHidDescriptor.MOUSE_REPORT_SIZE))
        }
    }

    /** Touchpad tap (PS5 skin): left click. */
    fun triggerMouseClick() {
        serviceScope.launch {
            val buffer = ByteBuffer.allocate(KeyboardHidDescriptor.MOUSE_REPORT_SIZE)
            sendMouseReport(0, 0, 0x01, buffer)
            delay(50)
            sendMouseReport(0, 0, 0x00, buffer)
        }
    }

    // ================================================================
    // Foreground notification
    // ================================================================

    @SuppressLint("InlinedApi")
    private fun promoteToForeground() {
        if (isForeground) return
        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else 0
            ServiceCompat.startForeground(this, NOTIFICATION_ID, createNotification(), type)
            isForeground = true
        } catch (e: Exception) {
            // SecurityException (missing BT permission) or
            // ForegroundServiceStartNotAllowedException: keep running as a bound service.
            Log.w(TAG, "startForeground refused", e)
        }
    }

    private fun leaveForeground() {
        if (!isForeground) return
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        isForeground = false
    }

    private fun createNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MacGamepad is active")
            .setContentText("Acting as a Bluetooth game controller")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "MacGamepad Connection Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the Bluetooth controller connection alive in the background"
            }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        sessionActive = false
        stopSender()
        btService.release()
        serviceScope.cancel()
        senderExecutor.shutdown()
        super.onDestroy()
    }
}
