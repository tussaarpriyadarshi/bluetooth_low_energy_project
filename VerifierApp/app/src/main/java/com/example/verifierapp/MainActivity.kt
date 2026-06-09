package com.example.verifierapp

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.verifierapp.ble.BleConstants
import com.example.verifierapp.ble.ResponseReassembler
import com.example.verifierapp.crypto.SessionCrypto
import com.example.verifierapp.session.CredentialCbor
import com.example.verifierapp.session.SessionPayload
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.util.UUID

private const val TAG = "VERIFIER"
private const val KEEP_ALIVE_INTERVAL_MS = 4_000L
private const val CONSENT_TIMEOUT_MS = 60_000L

enum class VerifierPhase {
    SELECT_FIELDS,
    SHOWING_QR_WAITING,
    CONNECTED_REQUESTING,
    VERIFIED,
    FAILED
}

class MainActivity : ComponentActivity() {

    private var bluetoothAdapter: BluetoothAdapter? = null
    private var scanner: BluetoothLeScanner? = null
    private var isScanning = false
    private var gatt: BluetoothGatt? = null

    private var currentSession: SessionPayload? = null
    private var requestAlreadySent = false
    private var pendingRequestFields: List<String> = emptyList()

    private var phase by mutableStateOf(VerifierPhase.SELECT_FIELDS)
    private var statusLine by mutableStateOf("")
    private var qrBitmap by mutableStateOf<Bitmap?>(null)
    private var disclosedData by mutableStateOf<Map<String, String>>(emptyMap())
    private var disclosedPortrait by mutableStateOf<Bitmap?>(null)
    private var errorMessage by mutableStateOf("")

    private val mainHandler = Handler(Looper.getMainLooper())
    private val responseReassembler = ResponseReassembler()

    private val keepAliveRunnable = object : Runnable {
        override fun run() {
            sendKeepAlive()
            mainHandler.postDelayed(this, KEEP_ALIVE_INTERVAL_MS)
        }
    }

    private val consentTimeoutRunnable = Runnable {
        Log.w(TAG, "Consent timed out after ${CONSENT_TIMEOUT_MS / 1000}s")
        
        // Send cancel signal to Holder before disconnecting
        sendCancelSignal()
        
        errorMessage = "Request timed out. The citizen didn't respond in time."
        phase = VerifierPhase.FAILED
        
        // Small delay to ensure cancel signal is sent before teardown
        mainHandler.postDelayed({ teardown() }, 300)
    }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            Log.d(TAG, "Permissions: $result")
            if (result.values.all { it }) {
                Log.d(TAG, "All BLE permissions granted")
            } else {
                errorMessage = "Bluetooth permissions required"
                phase = VerifierPhase.FAILED
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mgr = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = mgr.adapter
        requestBlePermissions()

        setContent {
            MaterialTheme {
                VerifierScreen(
                    phase = phase,
                    statusLine = statusLine,
                    qrBitmap = qrBitmap,
                    disclosedData = disclosedData,
                    disclosedPortrait = disclosedPortrait,
                    requestedFields = pendingRequestFields,
                    errorMessage = errorMessage,
                    onStart = { fields ->
                        pendingRequestFields = fields
                        startVerificationSession(fields)
                    },
                    onReset = { resetSession() }
                )
            }
        }
    }

    override fun onStop() {
        super.onStop()
        teardown()
    }

    private fun requestBlePermissions() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isNotEmpty()) permLauncher.launch(missing.toTypedArray())
    }

    private fun startVerificationSession(fields: List<String>) {
        Log.d(TAG, "Starting session with fields=$fields")

        teardown()
        requestAlreadySent = false
        disclosedData = emptyMap()
        disclosedPortrait = null
        errorMessage = ""
        responseReassembler.reset()

        val sessionUuid = UUID.randomUUID().toString()

        val session = SessionPayload(
            version = 1,
            serviceUuid = sessionUuid,
            sessionToken = SessionCrypto.generateRandomBytesBase64(32),
            sessionKey = SessionCrypto.generateAesKeyBase64(),
            requestedFields = fields
        )

        currentSession = session

        qrBitmap = generateQr(session.toJson())

        phase = VerifierPhase.SHOWING_QR_WAITING

        statusLine = "Waiting for citizen scan..."

        startScanningForSession(session.serviceUuid)
    }

    @SuppressLint("MissingPermission")
    private fun startScanningForSession(serviceUuidStr: String) {

        if (isScanning) return

        val adapter = bluetoothAdapter ?: run {
            errorMessage = "Bluetooth not available"
            phase = VerifierPhase.FAILED
            return
        }

        if (!adapter.isEnabled) {
            errorMessage = "Please enable Bluetooth"
            phase = VerifierPhase.FAILED
            return
        }

        scanner = adapter.bluetoothLeScanner ?: run {
            errorMessage = "BLE scanner unavailable"
            phase = VerifierPhase.FAILED
            return
        }

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(UUID.fromString(serviceUuidStr)))
            .build()

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_FIRST_MATCH)
            .build()

        try {
            scanner!!.startScan(listOf(filter), settings, scanCallback)
            isScanning = true
            Log.d(TAG, "Scanning for session UUID=$serviceUuidStr")
        } catch (e: SecurityException) {
            Log.e(TAG, "startScan SecurityException", e)
        }
    }

    private val scanCallback = object : ScanCallback() {

        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {

            if (gatt != null) return

            Log.d(TAG, "Holder found: ${result.device.address} rssi=${result.rssi}")

            try {
                scanner?.stopScan(this)
            } catch (_: SecurityException) {}

            isScanning = false

            statusLine = "Connecting..."

            Handler(Looper.getMainLooper()).postDelayed({

                try {
                    gatt = result.device.connectGatt(
                        this@MainActivity,
                        false,
                        gattCallback,
                        BluetoothDevice.TRANSPORT_LE
                    )
                } catch (e: SecurityException) {
                    Log.e(TAG, "connectGatt SecurityException", e)
                }

            }, 500)
        }

        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "Scan failed: $errorCode")
            errorMessage = "Scan failed ($errorCode)"
            phase = VerifierPhase.FAILED
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(
            gatt: BluetoothGatt,
            status: Int,
            newState: Int
        ) {

            Log.d(TAG, "onConnectionStateChange status=$status state=$newState")

            if (gatt !== this@MainActivity.gatt) {
                Log.d(TAG, "Ignoring stale GATT connection callback")
                try {
                    gatt.close()
                } catch (_: Exception) {}
                return
            }

            if (status != BluetoothGatt.GATT_SUCCESS) {

                Log.e(TAG, "GATT error status=$status — closing")

                // Send cancel signal if we were waiting for consent
                if (phase == VerifierPhase.CONNECTED_REQUESTING) {
                    sendCancelSignal()
                }

                stopKeepAlive()
                stopConsentTimeout()

                try {
                    gatt.close()
                } catch (_: Exception) {}

                this@MainActivity.gatt = null

                if (phase != VerifierPhase.VERIFIED) {

                    errorMessage = "Connection failed (GATT error $status)"
                    phase = VerifierPhase.FAILED

                } else {

                    Log.i(TAG, "Disconnect after verification — expected")

                }

                return
            }

            if (newState == BluetoothProfile.STATE_CONNECTED) {

                statusLine = "Negotiating MTU..."

                val ok = gatt.requestMtu(517)

                Log.d(TAG, "requestMtu(517) accepted=$ok")
            }

            else if (newState == BluetoothProfile.STATE_DISCONNECTED) {

                Log.w(TAG, "Disconnected")

                // Send cancel signal if we were waiting for consent
                if (phase == VerifierPhase.CONNECTED_REQUESTING) {
                    sendCancelSignal()
                }

                stopKeepAlive()
                stopConsentTimeout()

                try {
                    gatt.close()
                } catch (_: Exception) {}

                this@MainActivity.gatt = null

                if (phase != VerifierPhase.VERIFIED) {

                    errorMessage = "Connection lost"
                    phase = VerifierPhase.FAILED

                } else {

                    Log.i(TAG, "Session completed successfully")

                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(
            gatt: BluetoothGatt,
            mtu: Int,
            status: Int
        ) {

            Log.d(TAG, "MTU negotiated: $mtu (status=$status)")

            if (gatt !== this@MainActivity.gatt) {
                Log.d(TAG, "Ignoring stale MTU callback")
                return
            }

            statusLine = "Discovering services..."

            gatt.discoverServices()
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(
            gatt: BluetoothGatt,
            status: Int
        ) {

            Log.d(TAG, "Services discovered status=$status")

            if (gatt !== this@MainActivity.gatt) {
                Log.d(TAG, "Ignoring stale services callback")
                return
            }

            val sess = currentSession ?: return

            val service = gatt.getService(UUID.fromString(sess.serviceUuid))
                ?: run {
                    errorMessage = "Service not found on Holder"
                    phase = VerifierPhase.FAILED
                    return
                }

            val respChar = service.getCharacteristic(
                BleConstants.RESPONSE_CHAR_UUID
            ) ?: run {
                errorMessage = "Response characteristic missing"
                phase = VerifierPhase.FAILED
                return
            }

            gatt.setCharacteristicNotification(respChar, true)

            val cccd = respChar.getDescriptor(BleConstants.CCCD_UUID)

            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE

            gatt.writeDescriptor(cccd)
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {

            Log.d(TAG, "Descriptor write status=$status — sending auth token")

            if (gatt !== this@MainActivity.gatt) {
                Log.d(TAG, "Ignoring stale descriptor callback")
                return
            }

            val sess = currentSession ?: return

            val service = gatt.getService(UUID.fromString(sess.serviceUuid)) ?: return

            val authChar = service.getCharacteristic(
                BleConstants.AUTH_CHAR_UUID
            ) ?: return

            authChar.value = android.util.Base64.decode(
                sess.sessionToken,
                android.util.Base64.NO_WRAP
            )

            authChar.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT

            val ok = gatt.writeCharacteristic(authChar)

            Log.d(TAG, "writeCharacteristic(AUTH) returned $ok")
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {

            Log.d(TAG, "Write to ${characteristic.uuid} status=$status")

            if (gatt !== this@MainActivity.gatt) {
                Log.d(TAG, "Ignoring stale write callback")
                return
            }

            if (status != BluetoothGatt.GATT_SUCCESS) {

                errorMessage = "Write failed on ${characteristic.uuid} (status=$status)"

                phase = VerifierPhase.FAILED

                return
            }

            if (
                characteristic.uuid == BleConstants.AUTH_CHAR_UUID &&
                !requestAlreadySent
            ) {

                Log.d(TAG, "Initial AUTH write — sending request")

                requestAlreadySent = true

                sendEncryptedRequest(gatt)
            }
        }

        @SuppressLint("MissingPermission")
        private fun sendEncryptedRequest(gatt: BluetoothGatt) {

            val sess = currentSession ?: return

            val service = gatt.getService(UUID.fromString(sess.serviceUuid)) ?: return

            val reqChar = service.getCharacteristic(
                BleConstants.REQUEST_CHAR_UUID
            ) ?: return

            val requestJson = org.json.JSONObject()
                .put("fields", org.json.JSONArray(sess.requestedFields))
                .toString()

            Log.d(TAG, "Plaintext request: $requestJson")

            val ciphertext = SessionCrypto.encrypt(
                requestJson.toByteArray(),
                sess.sessionKey
            )

            reqChar.value = ciphertext

            reqChar.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT

            gatt.writeCharacteristic(reqChar)

            statusLine = "Awaiting citizen consent..."

            phase = VerifierPhase.CONNECTED_REQUESTING

            startKeepAlive()

            startConsentTimeout()
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {

            if (gatt !== this@MainActivity.gatt) {
                Log.d(TAG, "Ignoring stale notification callback")
                return
            }

            if (characteristic.uuid != BleConstants.RESPONSE_CHAR_UUID) return

            val sess = currentSession ?: return

            val packet = characteristic.value

            Log.d(TAG, "Response chunk (${packet.size} bytes) received")

            try {
                val blob = responseReassembler.add(packet) ?: return

                stopKeepAlive()

                stopConsentTimeout()

                Log.d(TAG, "Encrypted response reassembled (${blob.size} bytes)")

                val plaintext = SessionCrypto.decrypt(blob, sess.sessionKey)

                val response = CredentialCbor.decode(plaintext)

                Log.d(
                    TAG,
                    "Decoded CBOR response status=${response.status} fields=${response.data.keys} portrait=${response.portrait?.size ?: 0}B"
                )

                sendResponseAck(gatt)

                if (response.status == "denied") {

                    errorMessage = "Citizen denied the request"

                    phase = VerifierPhase.FAILED

                    return
                }

                disclosedData = response.data
                disclosedPortrait = response.portrait?.let {
                    BitmapFactory.decodeByteArray(it, 0, it.size)
                }

                phase = VerifierPhase.VERIFIED

                statusLine = "Verified"

                val completedGatt = gatt
                mainHandler.postDelayed({
                    if (this@MainActivity.gatt === completedGatt) {
                        safeDisconnectGatt()
                    } else {
                        try {
                            completedGatt.disconnect()
                            completedGatt.close()
                        } catch (_: Exception) {}
                    }
                }, 2000)

            } catch (e: Exception) {

                Log.e(TAG, "Decryption/parse failed", e)

                errorMessage = "Response decryption failed"

                phase = VerifierPhase.FAILED
            }
        }
    }

    private fun startKeepAlive() {
        Log.d(TAG, "Starting keep-alive pings")
        mainHandler.postDelayed(keepAliveRunnable, KEEP_ALIVE_INTERVAL_MS)
    }

    private fun stopKeepAlive() {
        mainHandler.removeCallbacks(keepAliveRunnable)
    }

    private fun startConsentTimeout() {
        Log.d(TAG, "Starting ${CONSENT_TIMEOUT_MS / 1000}s consent timeout")
        mainHandler.postDelayed(consentTimeoutRunnable, CONSENT_TIMEOUT_MS)
    }

    private fun stopConsentTimeout() {
        mainHandler.removeCallbacks(consentTimeoutRunnable)
    }

    @SuppressLint("MissingPermission")
    private fun sendKeepAlive() {

        val sess = currentSession ?: return

        val g = gatt ?: return

        val service = g.getService(UUID.fromString(sess.serviceUuid)) ?: return

        val authChar = service.getCharacteristic(
            BleConstants.AUTH_CHAR_UUID
        ) ?: return

        authChar.value = android.util.Base64.decode(
            sess.sessionToken,
            android.util.Base64.NO_WRAP
        )

        authChar.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE

        try {
            g.writeCharacteristic(authChar)
            Log.v(TAG, "keep-alive ping sent")
        } catch (e: Exception) {
            Log.w(TAG, "keep-alive write failed", e)
        }
    }

    @SuppressLint("MissingPermission")
    private fun sendCancelSignal() {
        val sess = currentSession ?: return
        val g = gatt ?: return
        
        try {
            val service = g.getService(UUID.fromString(sess.serviceUuid)) ?: return
            val cancelChar = service.getCharacteristic(BleConstants.CANCEL_CHAR_UUID) ?: return
            
            cancelChar.value = byteArrayOf(0x01)
            // Use WRITE_TYPE_DEFAULT to ensure delivery even during disconnect
            cancelChar.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            
            val success = g.writeCharacteristic(cancelChar)
            Log.d(TAG, "Cancel signal write initiated: $success")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send cancel signal", e)
        }
    }

    @SuppressLint("MissingPermission")
    private fun sendResponseAck(g: BluetoothGatt) {
        val sess = currentSession ?: return

        try {
            val service = g.getService(UUID.fromString(sess.serviceUuid)) ?: return
            val ackChar = service.getCharacteristic(BleConstants.ACK_CHAR_UUID) ?: return

            ackChar.value = byteArrayOf(0x01)
            ackChar.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT

            val success = g.writeCharacteristic(ackChar)
            Log.d(TAG, "Response ACK write initiated: $success")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send response ACK", e)
        }
    }

    @SuppressLint("MissingPermission")
    private fun teardown() {

        stopKeepAlive()
        stopConsentTimeout()
        responseReassembler.reset()

        try {
            scanner?.stopScan(scanCallback)
        } catch (_: Exception) {}

        isScanning = false

        val oldGatt = gatt
        gatt = null

        try {
            oldGatt?.disconnect()

            mainHandler.postDelayed({
                try {
                    oldGatt?.close()
                } catch (_: Exception) {}
            }, 200)

        } catch (_: Exception) {
            gatt = null
        }
    }
    @SuppressLint("MissingPermission")
    private fun resetSession() {

        teardown()

        currentSession = null
        requestAlreadySent = false

        qrBitmap = null

        disclosedData = emptyMap()
        disclosedPortrait = null

        errorMessage = ""

        phase = VerifierPhase.SELECT_FIELDS
    }

    private fun generateQr(content: String): Bitmap {

        val size = 600

        val writer = QRCodeWriter()

        val matrix = writer.encode(
            content,
            BarcodeFormat.QR_CODE,
            size,
            size
        )

        val bmp = Bitmap.createBitmap(
            size,
            size,
            Bitmap.Config.ARGB_8888
        )

        for (x in 0 until size) {
            for (y in 0 until size) {
                bmp.setPixel(
                    x,
                    y,
                    if (matrix[x, y]) AndroidColor.BLACK else AndroidColor.WHITE
                )
            }
        }

        return bmp
    }
    @SuppressLint("MissingPermission")
    private fun safeDisconnectGatt() {

        val oldGatt = gatt
        gatt = null

        try {

            oldGatt?.disconnect()

            mainHandler.postDelayed({

                try {
                    oldGatt?.close()
                } catch (_: Exception) {}

            }, 200)

        } catch (_: Exception) {

            gatt = null
        }
    }
}

// ──────────────────── UI ────────────────────

@Composable
fun VerifierScreen(
    phase: VerifierPhase,
    statusLine: String,
    qrBitmap: Bitmap?,
    disclosedData: Map<String, String>,
    disclosedPortrait: Bitmap?,
    requestedFields: List<String>,
    errorMessage: String,
    onStart: (List<String>) -> Unit,
    onReset: () -> Unit
) {
    Column(
        Modifier.fillMaxSize()
            .background(Color(0xFFF4F2F8))
            .padding(16.dp)
    ) {
        Text(
            "Traffic Police App",
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            color = Color(0xFF2D1B69)
        )

        Text(
            "Field Verification Unit",
            fontSize = 13.sp,
            color = Color.Gray
        )

        Spacer(Modifier.height(24.dp))

        when (phase) {
            VerifierPhase.SELECT_FIELDS -> FieldSelectScreen(onStart)
            VerifierPhase.SHOWING_QR_WAITING -> QrDisplayScreen(
                qrBitmap,
                requestedFields,
                statusLine
            )
            VerifierPhase.CONNECTED_REQUESTING -> StatusCard(
                statusLine,
                Color(0xFF4CAF50)
            )
            VerifierPhase.VERIFIED -> VerifiedScreen(
                disclosedData,
                disclosedPortrait,
                onReset
            )
            VerifierPhase.FAILED -> FailedScreen(
                errorMessage,
                onReset
            )
        }
    }
}

@Composable
fun FieldSelectScreen(onStart: (List<String>) -> Unit) {

    val allFields = listOf(
        "name" to "Name",
        "dob" to "Date of Birth",
        "licence_number" to "Licence Number",
        "licence_class" to "Licence Class",
        "valid_upto" to "Valid Upto",
        "photo" to "Photo"
    )

    val selected = remember {
        mutableStateMapOf<String, Boolean>().apply {
            allFields.forEach {
                put(
                    it.first,
                    it.first in listOf(
                        "licence_class",
                        "valid_upto",
                        "photo"
                    )
                )
            }
        }
    }

    Text(
        "SELECT FIELDS TO REQUEST",
        fontSize = 12.sp,
        color = Color.Gray
    )

    Spacer(Modifier.height(8.dp))

    allFields.forEach { (key, label) ->

        Row(
            Modifier.fillMaxWidth()
                .padding(vertical = 4.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color.White)
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {

            Checkbox(
                checked = selected[key] == true,
                onCheckedChange = {
                    selected[key] = it
                }
            )

            Text(
                label,
                fontSize = 16.sp
            )
        }
    }

    Spacer(Modifier.height(16.dp))

    Button(
        onClick = {
            val picked = selected
                .filter { it.value }
                .keys
                .toList()

            if (picked.isNotEmpty()) {
                onStart(picked)
            }
        },
        modifier = Modifier.fillMaxWidth()
            .height(56.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color(0xFF2D1B69)
        )
    ) {
        Text(
            "Generate QR Code",
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
fun QrDisplayScreen(
    qr: Bitmap?,
    requestedFields: List<String>,
    statusLine: String
) {

    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White)
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {

        Text(
            "Ask citizen to scan this code",
            fontSize = 14.sp,
            color = Color.Gray
        )

        Spacer(Modifier.height(12.dp))

        qr?.let {
            Image(
                bitmap = it.asImageBitmap(),
                contentDescription = "QR",
                modifier = Modifier.size(250.dp)
            )
        }

        Spacer(Modifier.height(16.dp))

        Text(
            "Requesting: ${requestedFields.joinToString(", ")}",
            fontSize = 13.sp,
            color = Color(0xFF2D1B69),
            modifier = Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(6.dp))
                .background(Color(0xFFE8E3F5))
                .padding(10.dp)
        )

        Spacer(Modifier.height(8.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically
        ) {

            Box(
                Modifier.size(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color(0xFF4CAF50))
            )

            Spacer(Modifier.width(8.dp))

            Text(
                statusLine,
                fontSize = 13.sp,
                color = Color(0xFF2D1B69)
            )
        }
    }
}

@Composable
fun StatusCard(
    status: String,
    dotColor: Color
) {

    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {

        Box(
            Modifier.size(10.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(dotColor)
        )

        Spacer(Modifier.width(10.dp))

        Text(
            status,
            fontSize = 15.sp,
            color = Color(0xFF2D1B69)
        )
    }
}

@Composable
fun VerifiedScreen(
    data: Map<String, String>,
    portrait: Bitmap?,
    onReset: () -> Unit
) {

    val labels = mapOf(
        "name" to "Name",
        "dob" to "Date of Birth",
        "licence_number" to "Licence Number",
        "licence_class" to "Licence Class",
        "valid_upto" to "Valid Upto"
    )

    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {

        Text(
            "VERIFIED",
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold,
            color = Color(0xFF2E7D32)
        )

        Spacer(Modifier.height(16.dp))

        Column(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color.White)
                .padding(16.dp)
        ) {
            portrait?.let {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = "Citizen photo",
                    modifier = Modifier
                        .size(width = 128.dp, height = 160.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .align(Alignment.CenterHorizontally)
                )

                Spacer(Modifier.height(12.dp))
            }

            data.forEach { (k, v) ->

                Row(
                    Modifier.fillMaxWidth()
                        .padding(vertical = 6.dp)
                ) {

                    Text(
                        labels[k] ?: k,
                        modifier = Modifier.weight(1f),
                        color = Color.DarkGray
                    )

                    Text(
                        v,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        Spacer(Modifier.height(24.dp))

        Button(
            onClick = onReset,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("New Verification")
        }
    }
}

@Composable
fun FailedScreen(
    msg: String,
    onReset: () -> Unit
) {

    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {

        Text(
            "FAILED",
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            color = Color.Red
        )

        Spacer(Modifier.height(12.dp))

        Text(
            msg,
            color = Color.DarkGray
        )

        Spacer(Modifier.height(24.dp))

        Button(onClick = onReset) {
            Text("Try Again")
        }
    }
}
