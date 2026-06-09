package com.example.holderapp

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Base64
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.holderapp.ble.BleConstants
import com.example.holderapp.ble.ResponseChunker
import com.example.holderapp.crypto.SessionCrypto
import com.example.holderapp.session.CredentialCbor
import com.example.holderapp.session.CredentialResponse
import com.example.holderapp.session.SessionPayload
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID

private const val TAG = "HOLDER"
private const val CONNECTION_POLL_INTERVAL_MS = 3_000L
private const val KEEP_ALIVE_TIMEOUT_MS = 10_000L  // 10 seconds without keep-alive = disconnected
private const val CONSENT_TIMEOUT_MS = 60_000L     // 60 seconds to respond to consent prompt
private const val RESPONSE_DELIVERY_TIMEOUT_MS = 5_000L
private const val RESPONSE_ACK_TIMEOUT_MS = 8_000L
private const val DEFAULT_ATT_MTU = 23
private const val MAX_NOTIFICATION_PACKET_BYTES = 512

private val LICENCE_DATA = mapOf(
    "name"           to "Tushar",
    "dob"            to "1998-05-12",
    "licence_number" to "DL-0420230012345",
    "licence_class"  to "LMV",
    "valid_upto"     to "2034-01-14"
)

enum class HolderPhase {
    IDLE,
    ADVERTISING,
    CONSENT_PROMPT,
    SENDING_RESPONSE,
    RESPONDED
}

class MainActivity : ComponentActivity() {

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var gattServer: BluetoothGattServer? = null
    private var isAdvertising = false
    private var connectedDevice: BluetoothDevice? = null

    private var currentSession: SessionPayload? = null
    private var verifierAuthenticated = false
    private var decryptedRequestFields: List<String> = emptyList()
    private var lastRequestingDevice: BluetoothDevice? = null
    private var isVerifierConnected = false
    private var lastKeepAliveTimestamp: Long = 0  // Track last keep-alive ping time
    private var pendingResponseDevice: BluetoothDevice? = null
    private var pendingConsentAllowed: Boolean? = null
    private var pendingResponseChunks: List<ByteArray> = emptyList()
    private var pendingResponseChunkIndex = 0
    private var responseNotificationInFlight = false
    private var negotiatedMtu = DEFAULT_ATT_MTU

    private var phase by mutableStateOf(HolderPhase.IDLE)
    private var statusLine by mutableStateOf("")
    private var requestedFieldsForUi by mutableStateOf<List<String>>(emptyList())
    private var finalMessage by mutableStateOf("")

    // ─────────────────────────────────────────────────────────────────────────
    // POLLING: every 3 s, ask BluetoothManager directly if the verifier device
    // is still in the connected-devices list.  This works even when the GATT
    // server callback (onConnectionStateChange) fails to fire — which is a
    // known Android issue on many devices.
    // ─────────────────────────────────────────────────────────────────────────
    private val mainHandler = Handler(Looper.getMainLooper())

    private val connectionPollRunnable = object : Runnable {
        @SuppressLint("MissingPermission")
        override fun run() {
            val device = lastRequestingDevice ?: connectedDevice
            if (device == null) {
                Log.d(TAG, "Poll: connectedDevice is null — treating as disconnected")
                handleDisconnectDetected()
                return
            }

            // Check keep-alive timeout - ESPECIALLY during CONSENT_PROMPT phase
            // This detects when Verifier crashes/disconnects even if BluetoothManager still reports connected
            val timeSinceLastKeepAlive = System.currentTimeMillis() - lastKeepAliveTimestamp
            if (lastKeepAliveTimestamp > 0 && timeSinceLastKeepAlive > KEEP_ALIVE_TIMEOUT_MS) {
                Log.w(TAG, "Keep-alive timeout: ${timeSinceLastKeepAlive}ms since last ping — verifier disconnected")
                handleDisconnectDetected()
                return
            }

            val mgr = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val stillConnected = try {
                mgr.getConnectedDevices(BluetoothProfile.GATT_SERVER)
                    .any { it.address == device.address }
            } catch (e: SecurityException) {
                Log.w(TAG, "SecurityException polling connected devices", e)
                true // assume still connected on permission error; don't false-positive
            }

            Log.d(TAG, "Poll: device=${device.address} stillConnected=$stillConnected keepAliveAge=${timeSinceLastKeepAlive}ms")

            if (!stillConnected) {
                Log.w(TAG, "Poll: verifier is gone — dismissing consent screen")
                handleDisconnectDetected()
            } else {
                mainHandler.postDelayed(this, CONNECTION_POLL_INTERVAL_MS)
            }
        }
    }

    private val responseDeliveryTimeoutRunnable = Runnable {
        Log.w(TAG, "Response delivery timed out after ${RESPONSE_DELIVERY_TIMEOUT_MS}ms")
        failActiveSession("Connection lost - response was not delivered")
    }

    private val responseAckTimeoutRunnable = Runnable {
        Log.w(TAG, "Verifier ACK timed out after ${RESPONSE_ACK_TIMEOUT_MS}ms")
        failActiveSession("Connection lost - officer did not confirm receipt")
    }

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                Log.w(TAG, "Bluetooth turned off on Holder")
                failActiveSession("Bluetooth is off - turn it on to share")
            }
        }
    }

    private fun startConnectionPolling() {
        Log.d(TAG, "Connection polling started")
        mainHandler.removeCallbacks(connectionPollRunnable)
        mainHandler.postDelayed(connectionPollRunnable, CONNECTION_POLL_INTERVAL_MS)
    }

    private fun stopConnectionPolling() {
        mainHandler.removeCallbacks(connectionPollRunnable)
        Log.d(TAG, "Connection polling stopped")
    }

    // ─────────────────────────────────────────────────────────────────────────
    // CONSENT TIMEOUT: Independent 60-second timer that starts when consent
    // screen appears. This ensures both Holder and Verifier timeout at the
    // same time, regardless of network delays or keep-alive timing.
    // ─────────────────────────────────────────────────────────────────────────
    private val consentTimeoutRunnable = Runnable {
        Log.w(TAG, "Consent timeout after ${CONSENT_TIMEOUT_MS / 1000}s — user did not respond")
        runOnUiThread {
            if (phase == HolderPhase.CONSENT_PROMPT) {
                phase = HolderPhase.IDLE
                statusLine = "Request timed out — you did not respond in time"
            }
        }
        // Clean up connection
        handleDisconnectDetected()
    }

    private fun startConsentTimeout() {
        Log.d(TAG, "Starting ${CONSENT_TIMEOUT_MS / 1000}s consent timeout")
        mainHandler.removeCallbacks(consentTimeoutRunnable)
        mainHandler.postDelayed(consentTimeoutRunnable, CONSENT_TIMEOUT_MS)
    }

    private fun stopConsentTimeout() {
        mainHandler.removeCallbacks(consentTimeoutRunnable)
        Log.d(TAG, "Consent timeout stopped")
    }

    private fun startResponseDeliveryTimeout() {
        mainHandler.removeCallbacks(responseDeliveryTimeoutRunnable)
        mainHandler.postDelayed(responseDeliveryTimeoutRunnable, RESPONSE_DELIVERY_TIMEOUT_MS)
    }

    private fun stopResponseDeliveryTimeout() {
        mainHandler.removeCallbacks(responseDeliveryTimeoutRunnable)
    }

    private fun startResponseAckTimeout() {
        mainHandler.removeCallbacks(responseAckTimeoutRunnable)
        mainHandler.postDelayed(responseAckTimeoutRunnable, RESPONSE_ACK_TIMEOUT_MS)
    }

    private fun stopResponseAckTimeout() {
        mainHandler.removeCallbacks(responseAckTimeoutRunnable)
    }

    /** Single place that handles "verifier is gone" regardless of how we detected it. */
    private fun handleDisconnectDetected() {
        failActiveSession("Connection lost - officer disconnected")
    }

    private fun failActiveSession(message: String) {
        isVerifierConnected = false
        connectedDevice = null
        lastRequestingDevice = null
        pendingResponseDevice = null
        pendingConsentAllowed = null
        pendingResponseChunks = emptyList()
        pendingResponseChunkIndex = 0
        responseNotificationInFlight = false
        verifierAuthenticated = false
        lastKeepAliveTimestamp = 0  // Reset keep-alive tracking
        stopConnectionPolling()
        stopConsentTimeout()  // Also stop consent timeout
        stopResponseDeliveryTimeout()
        stopResponseAckTimeout()

        runOnUiThread {
            if (phase == HolderPhase.ADVERTISING ||
                phase == HolderPhase.CONSENT_PROMPT ||
                phase == HolderPhase.SENDING_RESPONSE
            ) {
                Log.w(TAG, "Auto-dismissing consent screen — verifier disconnected")
                phase = HolderPhase.IDLE
                statusLine = message
            }
        }
    }

    // ──────────────────────────────────────────────────────────────────────────

    private fun keepAliveAgeMs(now: Long = System.currentTimeMillis()): Long =
        if (lastKeepAliveTimestamp > 0) now - lastKeepAliveTimestamp else Long.MAX_VALUE

    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        if (result.contents == null) { Log.d(TAG, "QR scan cancelled"); return@registerForActivityResult }
        Log.d(TAG, "QR scanned length=${result.contents.length}")
        onQrScanned(result.contents)
    }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            Log.d(TAG, "Permissions: $result")
            if (!result.values.all { it }) statusLine = "Permissions required"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mgr = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = mgr.adapter
        requestAllPermissions()
        registerReceiver(bluetoothStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))

        setContent {
            MaterialTheme {
                HolderScreen(
                    phase = phase,
                    statusLine = statusLine,
                    requestedFields = requestedFieldsForUi,
                    finalMessage = finalMessage,
                    onScanQr = { launchQrScanner() },
                    onAllow = { handleConsent(allowed = true) },
                    onDeny = { handleConsent(allowed = false) },
                    onReset = { resetSession() }
                )
            }
        }
    }

    override fun onStop() {
        super.onStop()
        teardown()
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(bluetoothStateReceiver) } catch (_: Exception) {}
    }

    private fun requestAllPermissions() {
        val perms = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms += listOf(
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN
            )
        } else {
            perms += Manifest.permission.ACCESS_FINE_LOCATION
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permLauncher.launch(missing.toTypedArray())
    }

    private fun launchQrScanner() {
        if (!ensureBluetoothReady()) return
        qrScanLauncher.launch(ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("Scan verifier's QR code")
            setBeepEnabled(false)
            setOrientationLocked(true)
        })
    }

    // ──────────────────── SESSION ────────────────────

    private fun onQrScanned(json: String) {
        try {
            if (!ensureBluetoothReady()) return
            val session = SessionPayload.fromJson(json)
            Log.d(TAG, "Parsed session uuid=${session.serviceUuid} fields=${session.requestedFields}")
            currentSession = session
            requestedFieldsForUi = session.requestedFields
            startGattServer()
            phase = HolderPhase.ADVERTISING
            statusLine = "Waiting for officer to connect..."
        } catch (e: Exception) {
            Log.e(TAG, "Invalid QR content", e)
            statusLine = "Invalid QR"
        }
    }

    @SuppressLint("MissingPermission")
    private fun startGattServer() {
        val sess = currentSession ?: return
        if (!ensureBluetoothReady()) return
        val mgr = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        gattServer = mgr.openGattServer(this, gattServerCallback)
        if (gattServer == null) {
            statusLine = "Could not start BLE sharing - turn Bluetooth on"
            phase = HolderPhase.IDLE
            return
        }

        val service = BluetoothGattService(
            UUID.fromString(sess.serviceUuid),
            BluetoothGattService.SERVICE_TYPE_PRIMARY
        )
        val authChar = BluetoothGattCharacteristic(
            BleConstants.AUTH_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        val reqChar = BluetoothGattCharacteristic(
            BleConstants.REQUEST_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        val respChar = BluetoothGattCharacteristic(
            BleConstants.RESPONSE_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ
        )
        val cccd = BluetoothGattDescriptor(
            BleConstants.CCCD_UUID,
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        )
        respChar.addDescriptor(cccd)
        val cancelChar = BluetoothGattCharacteristic(
            BleConstants.CANCEL_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        val ackChar = BluetoothGattCharacteristic(
            BleConstants.ACK_CHAR_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        service.addCharacteristic(authChar)
        service.addCharacteristic(reqChar)
        service.addCharacteristic(respChar)
        service.addCharacteristic(cancelChar)
        service.addCharacteristic(ackChar)
        gattServer?.addService(service)
        Log.d(TAG, "GATT addService called for ${sess.serviceUuid}")
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertising() {
        val sess = currentSession ?: return
        if (!ensureBluetoothReady()) return
        if (isAdvertising) return
        advertiser = bluetoothAdapter?.bluetoothLeAdvertiser
        if (advertiser == null) {
            Log.e(TAG, "Advertiser unavailable")
            phase = HolderPhase.IDLE
            statusLine = "BLE advertising unavailable - turn Bluetooth on"
            return
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true).setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH).build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(UUID.fromString(sess.serviceUuid))).build()
        advertiser?.startAdvertising(settings, data, advertiseCallback)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(s: AdvertiseSettings) { isAdvertising = true; Log.d(TAG, "Advertising started") }
        override fun onStartFailure(e: Int) { Log.e(TAG, "Advertising failed: $e"); statusLine = "Advertising failed ($e)" }
    }

    private val gattServerCallback = object : BluetoothGattServerCallback() {

        @SuppressLint("MissingPermission")
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            Log.d(TAG, "onServiceAdded status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS) startAdvertising()
            else Log.e(TAG, "addService failed status=$status")
        }

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            Log.d(TAG, "Server conn: ${device.address} state=$newState status=$status")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                if (phase != HolderPhase.CONSENT_PROMPT && phase != HolderPhase.SENDING_RESPONSE) {
                    connectedDevice = device
                    isVerifierConnected = false
                }
                try { advertiser?.stopAdvertising(advertiseCallback) } catch (_: Exception) {}
                isAdvertising = false
                // Start polling on main thread
                mainHandler.post { startConnectionPolling() }

            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.w(TAG, "onConnectionStateChange fired DISCONNECTED")
                val activeDevice = lastRequestingDevice ?: connectedDevice
                if (activeDevice == null || activeDevice.address == device.address) {
                    handleDisconnectDetected()
                } else {
                    Log.d(TAG, "Ignoring disconnect from non-session device ${device.address}")
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            negotiatedMtu = mtu
            Log.d(TAG, "Server MTU changed: $mtu for ${device.address}")
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray
        ) {
            Log.d(TAG, "Write on ${characteristic.uuid} len=${value.size}")
            when (characteristic.uuid) {
                BleConstants.AUTH_CHAR_UUID    -> handleAuthWrite(device, requestId, value, responseNeeded)
                BleConstants.REQUEST_CHAR_UUID -> handleRequestWrite(device, requestId, value, responseNeeded)
                BleConstants.CANCEL_CHAR_UUID  -> handleCancelWrite(device, requestId, responseNeeded)
                BleConstants.ACK_CHAR_UUID     -> handleAckWrite(device, requestId, value, responseNeeded)
                else -> if (responseNeeded) gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray
        ) {
            if (responseNeeded) gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value)
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            Log.d(TAG, "Response notification sent status=$status device=${device.address}")
            handleResponseDeliveryResult(device, status)
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleAuthWrite(device: BluetoothDevice, requestId: Int, value: ByteArray, responseNeeded: Boolean) {
        val sess = currentSession ?: run {
            if (responseNeeded) gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            return
        }
        val expected = Base64.decode(sess.sessionToken, Base64.NO_WRAP)
        val match = value.contentEquals(expected)
        if (!verifierAuthenticated) {
            Log.d(TAG, "Auth match=$match got=${value.size}B expected=${expected.size}B")
            // First auth - initialize keep-alive timestamp
            if (match) {
                lastKeepAliveTimestamp = System.currentTimeMillis()
            }
        } else {
            // This is a keep-alive ping - update timestamp
            Log.v(TAG, "Keep-alive ping match=$match")
            if (match) {
                lastKeepAliveTimestamp = System.currentTimeMillis()
                Log.d(TAG, "Keep-alive timestamp updated")
            }
        }
        if (match) {
            verifierAuthenticated = true
            connectedDevice = device
            isVerifierConnected = true
            if (responseNeeded) gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        } else {
            verifierAuthenticated = false
            if (responseNeeded) gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            gattServer?.cancelConnection(device)
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleRequestWrite(device: BluetoothDevice, requestId: Int, value: ByteArray, responseNeeded: Boolean) {
        val sess = currentSession
        if (sess == null || !verifierAuthenticated) {
            if (responseNeeded) gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            return
        }
        try {
            val plaintext = SessionCrypto.decrypt(value, sess.sessionKey)
            val json = JSONObject(String(plaintext))
            val arr = json.getJSONArray("fields")
            decryptedRequestFields = (0 until arr.length()).map { arr.getString(it) }
            Log.d(TAG, "Decrypted request fields: $decryptedRequestFields")
            connectedDevice = device
            lastRequestingDevice = device
            isVerifierConnected = true
            if (responseNeeded) gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            runOnUiThread {
                requestedFieldsForUi = decryptedRequestFields
                phase = HolderPhase.CONSENT_PROMPT
                statusLine = "Officer is requesting your data"
                // Start 60-second consent timeout
                startConsentTimeout()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Request decryption failed", e)
            if (responseNeeded) gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleCancelWrite(device: BluetoothDevice, requestId: Int, responseNeeded: Boolean) {
        Log.w(TAG, "INSTANT: Received cancel signal from Verifier")
        if (responseNeeded) {
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        }
        stopConsentTimeout()
        stopConnectionPolling()
        
        runOnUiThread {
            if (phase == HolderPhase.CONSENT_PROMPT) {
                phase = HolderPhase.IDLE
                statusLine = "Request cancelled - officer timed out"
            }
        }
        
        // Clean up connection
        handleDisconnectDetected()
    }

    @SuppressLint("MissingPermission")
    private fun handleAckWrite(device: BluetoothDevice, requestId: Int, value: ByteArray, responseNeeded: Boolean) {
        val pendingDevice = pendingResponseDevice
        val ackOk = value.isNotEmpty() && value[0] == 0x01.toByte()
        if (pendingDevice == null || pendingDevice.address != device.address || !ackOk) {
            if (responseNeeded) gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            return
        }

        if (responseNeeded) {
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        }

        val allowed = pendingConsentAllowed
        pendingResponseDevice = null
        pendingConsentAllowed = null
        pendingResponseChunks = emptyList()
        pendingResponseChunkIndex = 0
        responseNotificationInFlight = false
        stopConnectionPolling()
        stopResponseAckTimeout()

        runOnUiThread {
            phase = HolderPhase.RESPONDED
            statusLine = ""
            finalMessage = if (allowed == true) "Data shared with officer" else "Request denied"
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleConsent(allowed: Boolean) {
        if (phase == HolderPhase.SENDING_RESPONSE) return

        // Guard 1: flag-based check
        if (!isVerifierConnected) {
            Log.w(TAG, "Consent tapped but isVerifierConnected=false")
            failActiveSession("Connection lost - session expired")
            return
        }

        // Guard 2: real-time BluetoothManager check — belt AND suspenders
        val device = lastRequestingDevice ?: return
        val mgr = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val stillConnected = try {
            mgr.getConnectedDevices(BluetoothProfile.GATT_SERVER).any { it.address == device.address }
        } catch (e: SecurityException) { false }

        if (!stillConnected) {
            Log.w(TAG, "Consent tapped but BluetoothManager says device is gone")
            failActiveSession("Connection lost - session expired")
            return
        }

        val keepAliveAge = keepAliveAgeMs()
        if (keepAliveAge > KEEP_ALIVE_TIMEOUT_MS) {
            Log.w(TAG, "Consent tapped after stale keep-alive age=${keepAliveAge}ms")
            failActiveSession("Connection lost - session expired")
            return
        }

        val sess = currentSession ?: return
        val data = linkedMapOf<String, String>()
        var portrait: ByteArray? = null
        if (allowed) {
            decryptedRequestFields.forEach { key ->
                if (key == "photo") {
                    portrait = loadCompressedHolderPortraitJpeg()
                } else {
                    LICENCE_DATA[key]?.let { data[key] = it }
                }
            }
        }

        val responseCbor = CredentialCbor.encode(
            CredentialResponse(
                status = if (allowed) "ok" else "denied",
                data = data,
                portrait = portrait,
                portraitMime = portrait?.let { "image/jpeg" }
            )
        )
        Log.d(TAG, "Response CBOR=${responseCbor.size}B portrait=${portrait?.size ?: 0}B")

        val ciphertext = SessionCrypto.encrypt(responseCbor, sess.sessionKey)
        val chunkPacketCap = maxNotificationPacketBytes()
        pendingResponseChunks = ResponseChunker.buildChunks(ciphertext, chunkPacketCap)
        Log.d(
            TAG,
            "Encrypted response=${ciphertext.size}B chunkPacketCap=$chunkPacketCap chunks=${pendingResponseChunks.size}"
        )
        pendingResponseChunkIndex = 0
        pendingResponseDevice = device
        pendingConsentAllowed = allowed
        stopConsentTimeout()
        phase = HolderPhase.SENDING_RESPONSE
        statusLine = "Sending response..."

        sendNextResponseChunk(device)
    }

    @SuppressLint("MissingPermission")
    private fun sendNextResponseChunk(device: BluetoothDevice) {
        if (responseNotificationInFlight) return
        val sess = currentSession ?: return
        val chunkIndex = pendingResponseChunkIndex
        val chunk = pendingResponseChunks.getOrNull(chunkIndex) ?: return
        val service = gattServer?.getService(UUID.fromString(sess.serviceUuid))
        val respChar = service?.getCharacteristic(BleConstants.RESPONSE_CHAR_UUID)
        if (respChar == null) {
            Log.e(TAG, "Response characteristic missing")
            failActiveSession("Connection lost - response was not delivered")
            return
        }

        respChar.value = chunk
        val currentChunkNumber = chunkIndex + 1
        runOnUiThread {
            statusLine = "Sending response $currentChunkNumber/${pendingResponseChunks.size}..."
        }

        // Advance state before notify; some Android stacks call onNotificationSent
        // before notifyCharacteristicChanged returns to this frame.
        pendingResponseChunkIndex = chunkIndex + 1
        responseNotificationInFlight = true
        val ok = gattServer?.notifyCharacteristicChanged(device, respChar, false) ?: false
        Log.d(
            TAG,
            "notify chunk=$currentChunkNumber/${pendingResponseChunks.size} size=${chunk.size} ok=$ok"
        )

        if (ok) {
            startResponseDeliveryTimeout()
        } else {
            responseNotificationInFlight = false
            pendingResponseChunkIndex = chunkIndex
            failActiveSession("Connection lost - response was not delivered")
        }
    }

    private fun handleResponseDeliveryResult(device: BluetoothDevice, status: Int) {
        val pendingDevice = pendingResponseDevice ?: return
        if (pendingDevice.address != device.address) return

        stopResponseDeliveryTimeout()
        responseNotificationInFlight = false

        if (status != BluetoothGatt.GATT_SUCCESS) {
            failActiveSession("Connection lost - response was not delivered")
            return
        }

        if (pendingResponseChunkIndex < pendingResponseChunks.size) {
            mainHandler.post { sendNextResponseChunk(device) }
            return
        }

        if (pendingConsentAllowed == null) {
            failActiveSession("Connection lost - response was not delivered")
            return
        }

        runOnUiThread {
            statusLine = "Waiting for officer confirmation..."
        }
        startResponseAckTimeout()
    }

    private fun ensureBluetoothReady(): Boolean {
        val adapter = bluetoothAdapter
        if (adapter == null) {
            phase = HolderPhase.IDLE
            statusLine = "Bluetooth not available on this phone"
            return false
        }
        if (!adapter.isEnabled) {
            phase = HolderPhase.IDLE
            statusLine = "Turn on Bluetooth before scanning the verifier QR"
            return false
        }
        return true
    }

    private fun maxNotificationPacketBytes(): Int {
        val attPayloadBytes = (negotiatedMtu - 3).coerceAtLeast(20)
        // Some Android BLE stacks report MTU 517 but still deliver notifications
        // capped at 512 bytes. Stay inside that practical ceiling so chunks are
        // not silently clipped before the Verifier reassembles them.
        return attPayloadBytes.coerceAtMost(MAX_NOTIFICATION_PACKET_BYTES)
    }

    private fun loadCompressedHolderPortraitJpeg(): ByteArray {
        val bitmap = BitmapFactory.decodeResource(resources, R.drawable.tushar_priyadarshi_passport)
            ?: return createDemoPortraitJpeg()
        return compressPortraitJpeg(bitmap)
    }

    private fun compressPortraitJpeg(bitmap: Bitmap): ByteArray {
        val maxSide = 480
        val scale = minOf(
            maxSide.toFloat() / bitmap.width.toFloat(),
            maxSide.toFloat() / bitmap.height.toFloat(),
            1f
        )
        val outputBitmap = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } else {
            bitmap
        }

        return ByteArrayOutputStream().use { out ->
            outputBitmap.compress(Bitmap.CompressFormat.JPEG, 68, out)
            out.toByteArray()
        }
    }

    private fun createDemoPortraitJpeg(): ByteArray {
        val bitmap = Bitmap.createBitmap(320, 400, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        canvas.drawColor(AndroidColor.rgb(238, 241, 246))

        paint.color = AndroidColor.rgb(70, 50, 120)
        canvas.drawRoundRect(RectF(44f, 236f, 276f, 392f), 42f, 42f, paint)

        paint.color = AndroidColor.rgb(235, 188, 145)
        canvas.drawCircle(160f, 154f, 82f, paint)

        paint.color = AndroidColor.rgb(50, 36, 72)
        canvas.drawArc(RectF(72f, 52f, 248f, 190f), 186f, 168f, true, paint)

        paint.color = AndroidColor.rgb(38, 30, 48)
        canvas.drawCircle(132f, 150f, 7f, paint)
        canvas.drawCircle(188f, 150f, 7f, paint)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 6f
        paint.color = AndroidColor.rgb(150, 72, 72)
        canvas.drawArc(RectF(128f, 168f, 192f, 214f), 18f, 144f, false, paint)
        paint.style = Paint.Style.FILL

        paint.color = AndroidColor.WHITE
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = 34f
        paint.isFakeBoldText = true
        canvas.drawText("DL", 160f, 326f, paint)

        return compressPortraitJpeg(bitmap)
    }

    @SuppressLint("MissingPermission")
    private fun teardown() {
        stopConnectionPolling()
        stopConsentTimeout()
        stopResponseDeliveryTimeout()
        stopResponseAckTimeout()
        try { advertiser?.stopAdvertising(advertiseCallback) } catch (_: Exception) {}
        isAdvertising = false
        isVerifierConnected = false
        try {
            connectedDevice?.let { gattServer?.cancelConnection(it) }
            gattServer?.clearServices()
            gattServer?.close()
        } catch (_: Exception) {}
        gattServer = null
        connectedDevice = null
        pendingResponseDevice = null
        pendingConsentAllowed = null
        pendingResponseChunks = emptyList()
        pendingResponseChunkIndex = 0
        responseNotificationInFlight = false
    }

    private fun resetSession() {
        teardown()
        stopConsentTimeout()  // Stop consent timeout if active
        stopResponseAckTimeout()
        currentSession = null
        verifierAuthenticated = false
        decryptedRequestFields = emptyList()
        requestedFieldsForUi = emptyList()
        lastRequestingDevice = null
        finalMessage = ""
        isVerifierConnected = false
        lastKeepAliveTimestamp = 0  // Reset keep-alive tracking
        pendingResponseDevice = null
        pendingConsentAllowed = null
        pendingResponseChunks = emptyList()
        pendingResponseChunkIndex = 0
        responseNotificationInFlight = false
        negotiatedMtu = DEFAULT_ATT_MTU
        phase = HolderPhase.IDLE
        statusLine = ""
    }
}

// ──────────────────── UI ────────────────────

@Composable
fun HolderScreen(
    phase: HolderPhase, statusLine: String, requestedFields: List<String>,
    finalMessage: String, onScanQr: () -> Unit, onAllow: () -> Unit,
    onDeny: () -> Unit, onReset: () -> Unit
) {
    Column(Modifier.fillMaxSize().background(Color(0xFFF4F2F8)).padding(16.dp)) {
        Text("DigiLocker", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color(0xFF2D1B69))
        Text("Document Sharing", fontSize = 13.sp, color = Color.Gray)
        Spacer(Modifier.height(24.dp))
        when (phase) {
            HolderPhase.IDLE           -> IdleScreen(onScanQr, statusLine)
            HolderPhase.ADVERTISING    -> AdvertisingScreen(statusLine)
            HolderPhase.CONSENT_PROMPT -> ConsentScreen(requestedFields, onAllow, onDeny)
            HolderPhase.SENDING_RESPONSE -> SendingResponseScreen()
            HolderPhase.RESPONDED      -> RespondedScreen(finalMessage, onReset)
        }
    }
}

@Composable
fun IdleScreen(onScan: () -> Unit, statusLine: String) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (statusLine.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            Box(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFFFFEBEE)).padding(14.dp)
            ) { Text(statusLine, color = Color(0xFFB71C1C), fontWeight = FontWeight.SemiBold) }
            Spacer(Modifier.height(16.dp))
        } else {
            Spacer(Modifier.height(80.dp))
        }
        Button(
            onClick = onScan,
            modifier = Modifier.fillMaxWidth().height(56.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2D1B69))
        ) { Text("Scan Verifier's QR Code", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
    }
}

@Composable
fun AdvertisingScreen(status: String) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color.White).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        CircularProgressIndicator(color = Color(0xFF2D1B69))
        Spacer(Modifier.height(16.dp))
        Text(status, color = Color(0xFF2D1B69), fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun ConsentScreen(requestedFields: List<String>, onAllow: () -> Unit, onDeny: () -> Unit) {
    val labels = mapOf(
        "name" to "Name", "dob" to "Date of Birth",
        "licence_number" to "Licence Number", "licence_class" to "Licence Class",
        "valid_upto" to "Valid Upto", "photo" to "Photo"
    )
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color.White).padding(16.dp)) {
        Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                .background(Color(0xFFFFF3E0)).padding(12.dp)
        ) {
            Text("Traffic Police is requesting your Driving Licence",
                color = Color(0xFFB85C00), fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(12.dp))
        Text("REQUESTING ACCESS TO", fontSize = 11.sp, color = Color.Gray)
        Spacer(Modifier.height(6.dp))
        requestedFields.forEach { key ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp)
                    .clip(RoundedCornerShape(8.dp)).background(Color(0xFFF4F2F8)).padding(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(10.dp).clip(RoundedCornerShape(5.dp)).background(Color(0xFF2D1B69)))
                Spacer(Modifier.width(8.dp))
                Text(labels[key] ?: key, color = Color(0xFF2D1B69), fontWeight = FontWeight.SemiBold)
            }
        }
        Spacer(Modifier.height(8.dp))
        Text("${6 - requestedFields.size} other fields will NOT be shared", fontSize = 12.sp, color = Color.Gray)
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(Color(0xFF4CAF50)))
            Spacer(Modifier.width(6.dp))
            Text("Secure connection established", fontSize = 12.sp, color = Color(0xFF2D1B69))
        }
        Spacer(Modifier.height(16.dp))
        Row {
            Button(
                onClick = onAllow, modifier = Modifier.weight(1f).height(50.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2D1B69))
            ) { Text("Allow", fontWeight = FontWeight.Bold) }
            Spacer(Modifier.width(12.dp))
            OutlinedButton(onClick = onDeny, modifier = Modifier.weight(1f).height(50.dp)) {
                Text("Deny", color = Color.Red, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
fun SendingResponseScreen() {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color.White).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        CircularProgressIndicator(color = Color(0xFF2D1B69))
        Spacer(Modifier.height(16.dp))
        Text("Sending response...", color = Color(0xFF2D1B69), fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun RespondedScreen(message: String, onReset: () -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("✓", fontSize = 60.sp, color = Color(0xFF2E7D32))
        Text(message, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(24.dp))
        Button(onClick = onReset) { Text("Done") }
    }
}
