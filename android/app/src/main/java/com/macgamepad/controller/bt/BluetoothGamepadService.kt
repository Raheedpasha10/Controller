package com.macgamepad.controller.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.macgamepad.controller.input.InputState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/**
 * Manages the Bluetooth HID Device profile connection.
 *
 * 1. Registers the app as a Bluetooth HID Device (gamepad + keyboard + mouse)
 * 2. Tracks pairing/connection with the host (macOS)
 * 3. Sends HID input reports via [sendReport] / [sendRawReport]
 *
 * Uses Android's [BluetoothHidDevice] API (API 28+). Some phone makers ship
 * Bluetooth stacks without the HID Device profile; that case is detected with
 * a timeout and reported through [errorMessage] instead of hanging.
 *
 * Every Bluetooth call is guarded: a missing permission, an adapter that turns
 * off mid-session or a vendor stack quirk must never crash the app.
 */
class BluetoothGamepadService(private val context: Context) {

    companion object {
        private const val TAG = "BTGamepad"

        private const val DEVICE_DESCRIPTION = "Virtual Gamepad Controller"
        private const val DEVICE_PROVIDER = "MacGamepad"

        private const val PREFS_NAME = "macgamepad_bt"
        private const val KEY_ORIGINAL_NAME = "original_adapter_name"
        private const val KEY_LAST_HOST = "last_host_address"

        /** How long to wait for the HID proxy / registration callback before giving up. */
        private const val SETUP_TIMEOUT_MS = 8_000L

        const val ERROR_HID_UNSUPPORTED =
            "This phone's Bluetooth does not support acting as a game controller " +
                "(HID Device profile is missing or disabled by the phone maker)."
    }

    enum class ConnectionState {
        DISCONNECTED,
        REGISTERING,
        REGISTERED_WAITING,   // Registered, waiting for host to connect
        CONNECTING,
        CONNECTED,
        ERROR
    }

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _connectedDeviceName = MutableStateFlow<String?>(null)
    val connectedDeviceName: StateFlow<String?> = _connectedDeviceName.asStateFlow()

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val callbackExecutor = Executors.newSingleThreadExecutor()

    private var bluetoothAdapter: BluetoothAdapter? = null
    @Volatile private var hidDevice: BluetoothHidDevice? = null
    @Volatile private var hostDevice: BluetoothDevice? = null

    /** Incremented on every initialize/shutdown so stale callbacks are ignored. */
    @Volatile private var sessionGeneration = 0
    @Volatile private var appRegistered = false

    private val reportPacker = HidReportPacker()
    @Volatile private var lastGamepadReport = ByteArray(KeyboardHidDescriptor.GAMEPAD_REPORT_SIZE)

    @Volatile private var activeMode = GamepadService.Companion.Mode.GAMEPAD
    @Volatile private var targetDeviceName = "Wireless Controller"
    @Volatile var autoReconnect: Boolean = false

    private val setupTimeout = Runnable {
        if (_connectionState.value == ConnectionState.REGISTERING) {
            Log.e(TAG, "HID setup timed out")
            fail(ERROR_HID_UNSUPPORTED)
            releaseProxy()
        }
    }

    // ================================================================
    // Public API
    // ================================================================

    /**
     * Initialize the Bluetooth HID Device service.
     * Must only be called after BLUETOOTH_CONNECT is granted (Android 12+).
     */
    @SuppressLint("MissingPermission")
    fun initialize() {
        val state = _connectionState.value
        if (state == ConnectionState.REGISTERING || state == ConnectionState.REGISTERED_WAITING ||
            state == ConnectionState.CONNECTING || state == ConnectionState.CONNECTED
        ) {
            Log.i(TAG, "initialize() ignored, session already active ($state)")
            return
        }

        _errorMessage.value = null
        val generation = ++sessionGeneration

        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        bluetoothAdapter = adapter
        if (adapter == null) {
            fail("Bluetooth is not available on this device.")
            return
        }
        val enabled = try { adapter.isEnabled } catch (e: SecurityException) { false }
        if (!enabled) {
            fail("Bluetooth is turned off. Turn it on and try again.")
            return
        }

        _connectionState.value = ConnectionState.REGISTERING
        Log.i(TAG, "Requesting HID Device profile proxy...")

        renameAdapter(adapter)

        val requested = try {
            adapter.getProfileProxy(context, makeServiceListener(generation), BluetoothProfile.HID_DEVICE)
        } catch (e: SecurityException) {
            Log.e(TAG, "getProfileProxy denied", e)
            fail("Bluetooth permission was not granted.")
            return
        } catch (e: Exception) {
            Log.e(TAG, "getProfileProxy failed", e)
            false
        }
        if (!requested) {
            fail(ERROR_HID_UNSUPPORTED)
            restoreAdapterName()
            return
        }
        mainHandler.removeCallbacks(setupTimeout)
        mainHandler.postDelayed(setupTimeout, SETUP_TIMEOUT_MS)
    }

    /** Currently bonded (paired) devices. Empty if permission is missing. */
    @SuppressLint("MissingPermission")
    fun getBondedDevices(): List<BluetoothDevice> = try {
        bluetoothAdapter?.bondedDevices?.toList() ?: emptyList()
    } catch (e: SecurityException) {
        emptyList()
    }

    /** Ask the HID profile to connect to an already-paired host. */
    @SuppressLint("MissingPermission")
    fun connectToDevice(device: BluetoothDevice): Boolean {
        val hid = hidDevice ?: return false
        if (!appRegistered) return false
        return try {
            Log.i(TAG, "Attempting to connect to: ${device.address}")
            hid.connect(device)
        } catch (e: Exception) {
            Log.e(TAG, "connect() failed", e)
            false
        }
    }

    fun setMode(mode: GamepadService.Companion.Mode) {
        activeMode = mode
    }

    fun setTargetDeviceName(name: String) {
        targetDeviceName = name
    }

    /** Report a problem detected outside this class (e.g. permission denied). */
    fun reportError(message: String) {
        _errorMessage.value = message
        if (_connectionState.value == ConnectionState.DISCONNECTED) {
            _connectionState.value = ConnectionState.ERROR
        }
    }

    /** Send a raw report. Returns false if not connected or the stack rejects it. */
    @SuppressLint("MissingPermission")
    fun sendRawReport(reportId: Int, reportData: ByteArray): Boolean {
        val device = hostDevice ?: return false
        val hid = hidDevice ?: return false
        return try {
            hid.sendReport(device, reportId, reportData)
        } catch (e: Exception) {
            Log.w(TAG, "sendReport failed", e)
            false
        }
    }

    /** Pack and send the gamepad report (Report ID 3). Call from one sender thread only. */
    fun sendReport(state: InputState): Boolean {
        if (hostDevice == null || hidDevice == null) return false
        val report = reportPacker.pack(state)
        lastGamepadReport = report
        return sendRawReport(KeyboardHidDescriptor.GAMEPAD_REPORT_ID.toInt(), report)
    }

    /** Disconnect from the host, unregister the HID app and restore the adapter name. */
    @SuppressLint("MissingPermission")
    fun shutdown() {
        sessionGeneration++
        mainHandler.removeCallbacks(setupTimeout)
        val hid = hidDevice
        try {
            hostDevice?.let { hid?.disconnect(it) }
        } catch (e: Exception) {
            Log.w(TAG, "disconnect failed", e)
        }
        try {
            if (appRegistered) hid?.unregisterApp()
        } catch (e: Exception) {
            Log.w(TAG, "unregisterApp failed", e)
        }
        releaseProxy()
        restoreAdapterName()
        appRegistered = false
        hostDevice = null
        _connectedDeviceName.value = null
        _connectionState.value = ConnectionState.DISCONNECTED
    }

    /**
     * If a previous run was killed mid-session, the phone may still carry the
     * controller name. Put the user's own name back. No-op without permission.
     */
    fun restoreNameIfPending() {
        if (!prefs.contains(KEY_ORIGINAL_NAME)) return
        if (bluetoothAdapter == null) {
            bluetoothAdapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        }
        restoreAdapterName()
    }

    /** Final cleanup when the owning service is destroyed. */
    fun release() {
        shutdown()
        callbackExecutor.shutdown()
    }

    // ================================================================
    // Internal
    // ================================================================

    private fun fail(message: String) {
        Log.e(TAG, message)
        _errorMessage.value = message
        _connectionState.value = ConnectionState.ERROR
        mainHandler.removeCallbacks(setupTimeout)
    }

    private fun releaseProxy() {
        val hid = hidDevice ?: return
        try {
            bluetoothAdapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid)
        } catch (e: Exception) {
            Log.w(TAG, "closeProfileProxy failed", e)
        }
        hidDevice = null
    }

    /**
     * Rename the phone's Bluetooth adapter so the Mac lists it as a controller.
     * The original name is persisted first, so it is restored even if the app
     * was killed before it could clean up last time.
     */
    @SuppressLint("MissingPermission")
    private fun renameAdapter(adapter: BluetoothAdapter) {
        try {
            val current = adapter.name
            if (!prefs.contains(KEY_ORIGINAL_NAME) && current != null && current != targetDeviceName) {
                prefs.edit().putString(KEY_ORIGINAL_NAME, current).apply()
            }
            if (current != targetDeviceName) adapter.name = targetDeviceName
        } catch (e: Exception) {
            Log.w(TAG, "Could not rename Bluetooth adapter", e)
        }
    }

    @SuppressLint("MissingPermission")
    private fun restoreAdapterName() {
        val original = prefs.getString(KEY_ORIGINAL_NAME, null) ?: return
        try {
            bluetoothAdapter?.let { adapter ->
                if (adapter.name != original) adapter.name = original
                Log.i(TAG, "Restored Bluetooth name to '$original'")
            }
            prefs.edit().remove(KEY_ORIGINAL_NAME).apply()
        } catch (e: Exception) {
            Log.w(TAG, "Could not restore Bluetooth name (will retry next session)", e)
        }
    }

    private fun makeServiceListener(generation: Int) = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            val hid = proxy as? BluetoothHidDevice
            if (generation != sessionGeneration) {
                // Session was cancelled while the proxy was being created.
                try { bluetoothAdapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, proxy) } catch (_: Exception) {}
                return
            }
            if (hid == null) {
                fail(ERROR_HID_UNSUPPORTED)
                return
            }
            hidDevice = hid
            Log.i(TAG, "HID Device profile proxy obtained")
            registerHidApp(hid, generation)
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile != BluetoothProfile.HID_DEVICE || generation != sessionGeneration) return
            Log.w(TAG, "HID Device profile service disconnected")
            hidDevice = null
            hostDevice = null
            appRegistered = false
            _connectedDeviceName.value = null
            _connectionState.value = ConnectionState.DISCONNECTED
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerHidApp(hid: BluetoothHidDevice, generation: Int) {
        val sdpSettings = BluetoothHidDeviceAppSdpSettings(
            targetDeviceName,
            DEVICE_DESCRIPTION,
            DEVICE_PROVIDER,
            BluetoothHidDevice.SUBCLASS2_GAMEPAD,
            KeyboardHidDescriptor.descriptor
        )
        val result = try {
            hid.registerApp(sdpSettings, null, null, callbackExecutor, makeHidCallback(generation))
        } catch (e: Exception) {
            Log.e(TAG, "registerApp threw", e)
            false
        }
        if (result) {
            Log.i(TAG, "registerApp() accepted, waiting for callback...")
        } else {
            fail("Could not register as a Bluetooth controller. Another controller app may be active; close it and try again.")
            releaseProxy()
        }
    }

    @SuppressLint("MissingPermission")
    private fun makeHidCallback(generation: Int) = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            if (generation != sessionGeneration) return
            appRegistered = registered
            if (registered) {
                mainHandler.removeCallbacks(setupTimeout)
                _connectionState.value = ConnectionState.REGISTERED_WAITING
                Log.i(TAG, "HID app registered, waiting for host")
                if (autoReconnect) reconnectLastHost(pluggedDevice)
            } else {
                hostDevice = null
                _connectedDeviceName.value = null
                _connectionState.value = ConnectionState.DISCONNECTED
                Log.w(TAG, "HID app unregistered")
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
            if (generation != sessionGeneration) return
            val deviceName = safeName(device)
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    hostDevice = device
                    _connectedDeviceName.value = deviceName
                    _errorMessage.value = null
                    _connectionState.value = ConnectionState.CONNECTED
                    device?.address?.let { prefs.edit().putString(KEY_LAST_HOST, it).apply() }
                    Log.i(TAG, "Connected to host: $deviceName")
                }
                BluetoothProfile.STATE_CONNECTING -> {
                    _connectionState.value = ConnectionState.CONNECTING
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    hostDevice = null
                    _connectedDeviceName.value = null
                    _connectionState.value =
                        if (appRegistered) ConnectionState.REGISTERED_WAITING else ConnectionState.DISCONNECTED
                    Log.i(TAG, "Disconnected from: $deviceName")
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice?, type: Byte, id: Byte, bufferSize: Int) {
            val hid = hidDevice ?: return
            val reportId = id.toInt() and 0xFF
            try {
                if (type != BluetoothHidDevice.REPORT_TYPE_INPUT) {
                    hid.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
                    return
                }
                val data = when (reportId) {
                    KeyboardHidDescriptor.GAMEPAD_REPORT_ID.toInt() -> lastGamepadReport
                    else -> KeyboardHidDescriptor.reportSize(reportId)?.let { ByteArray(it) }
                }
                if (data == null) {
                    hid.reportError(device, BluetoothHidDevice.ERROR_RSP_INVALID_RPT_ID)
                } else {
                    hid.replyReport(device, type, id, data)
                }
            } catch (e: Exception) {
                Log.w(TAG, "onGetReport reply failed", e)
            }
        }

        override fun onSetReport(device: BluetoothDevice?, type: Byte, id: Byte, data: ByteArray?) {
            // No output/feature reports are defined; acknowledge so the host doesn't stall.
            try {
                hidDevice?.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS)
            } catch (e: Exception) {
                Log.w(TAG, "onSetReport ack failed", e)
            }
        }

        override fun onInterruptData(device: BluetoothDevice?, reportId: Byte, data: ByteArray?) {
            // Host output reports (LEDs etc.) are not used.
        }
    }

    @SuppressLint("MissingPermission")
    private fun reconnectLastHost(pluggedDevice: BluetoothDevice?) {
        val target = pluggedDevice ?: run {
            val address = prefs.getString(KEY_LAST_HOST, null) ?: return
            getBondedDevices().firstOrNull { it.address == address }
        } ?: return
        Log.i(TAG, "Auto-reconnecting to last host")
        connectToDevice(target)
    }

    @SuppressLint("MissingPermission")
    private fun safeName(device: BluetoothDevice?): String = try {
        device?.name ?: device?.address ?: "unknown"
    } catch (e: SecurityException) {
        device?.address ?: "unknown"
    }
}
