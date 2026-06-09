package com.example.verifierapp.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.content.Context
import android.util.Log
import no.nordicsemi.android.ble.BleManager
import no.nordicsemi.android.ble.data.Data
import java.util.UUID

private const val TAG = "VERIFIER_BLE"

/**
 * Nordic BLE Manager — handles all the queuing, retries, and state machine
 * quirks that raw Android BLE gets wrong.
 *
 * Callbacks (onAuthSuccess, onResponseReceived, etc.) are invoked on the
 * main thread, so UI updates are safe.
 */
class VerifierBleManager(
    context: Context,
    private val serviceUuid: UUID,
    private val onServicesReady: () -> Unit,
    private val onAuthResult: (success: Boolean, errorMsg: String?) -> Unit,
    private val onResponseReceived: (ByteArray) -> Unit,
    private val onConnectionLost: (String) -> Unit
) : BleManager(context) {

    private var authChar: BluetoothGattCharacteristic? = null
    private var requestChar: BluetoothGattCharacteristic? = null
    private var responseChar: BluetoothGattCharacteristic? = null

    override fun getMinLogPriority(): Int = Log.VERBOSE
    override fun log(priority: Int, message: String) {
        Log.println(priority, TAG, message)
    }

    override fun getGattCallback(): BleManagerGattCallback = VerifierGattCallback()

    private inner class VerifierGattCallback : BleManagerGattCallback() {

        override fun isRequiredServiceSupported(gatt: BluetoothGatt): Boolean {
            val service = gatt.getService(serviceUuid)
            if (service == null) {
                log(Log.ERROR, "Session service not found on peer")
                return false
            }
            authChar = service.getCharacteristic(BleConstants.AUTH_CHAR_UUID)
            requestChar = service.getCharacteristic(BleConstants.REQUEST_CHAR_UUID)
            responseChar = service.getCharacteristic(BleConstants.RESPONSE_CHAR_UUID)

            val ok = authChar != null && requestChar != null && responseChar != null
            log(Log.DEBUG, "Required characteristics present = $ok")
            return ok
        }

        override fun initialize() {
            log(Log.DEBUG, "initialize() — requesting MTU, then notifications")

            // Step 1: Request a larger MTU so writes up to ~509 bytes work
            requestMtu(517)
                .with { _, mtu -> log(Log.DEBUG, "MTU negotiated: $mtu") }
                .fail { _, status -> log(Log.WARN, "MTU request failed status=$status — continuing") }
                .enqueue()

            // Step 2: Set up notification listener
            setNotificationCallback(responseChar).with { _, data ->
                val bytes = data.value ?: return@with
                log(Log.DEBUG, "Response notification: ${bytes.size} bytes")
                onResponseReceived(bytes)
            }

            // Step 3: Enable notifications on the response char
            enableNotifications(responseChar)
                .done {
                    log(Log.DEBUG, "Notifications enabled — signaling ready")
                    onServicesReady()
                }
                .fail { _, status -> log(Log.ERROR, "enableNotifications failed status=$status") }
                .enqueue()
        }

        override fun onServicesInvalidated() {
            authChar = null
            requestChar = null
            responseChar = null
        }
    }

    /**
     * Write the session token to the AUTH characteristic.
     * Nordic queues this after init() operations complete.
     */
    @SuppressLint("MissingPermission")
    fun writeAuthToken(tokenBytes: ByteArray) {
        val ch = authChar ?: run {
            onAuthResult(false, "AUTH char unavailable")
            return
        }
        log(Log.DEBUG, "Queuing AUTH write (${tokenBytes.size} bytes)")
        writeCharacteristic(ch, tokenBytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            .done {
                log(Log.DEBUG, "AUTH write succeeded")
                onAuthResult(true, null)
            }
            .fail { _, status ->
                log(Log.ERROR, "AUTH write failed status=$status")
                onAuthResult(false, "Auth write failed (status=$status)")
            }
            .enqueue()
    }

    /**
     * Write the encrypted request to the REQUEST characteristic.
     */
    @SuppressLint("MissingPermission")
    fun writeRequest(ciphertext: ByteArray) {
        val ch = requestChar ?: run {
            onConnectionLost("REQUEST char unavailable")
            return
        }
        log(Log.DEBUG, "Queuing REQUEST write (${ciphertext.size} bytes)")
        writeCharacteristic(ch, ciphertext, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
            .done { log(Log.DEBUG, "REQUEST write succeeded") }
            .fail { _, status ->
                log(Log.ERROR, "REQUEST write failed status=$status")
                onConnectionLost("Request write failed (status=$status)")
            }
            .enqueue()
    }

    /**
     * Attempt connection. Nordic handles retries, MTU, and service discovery internally.
     */
    @SuppressLint("MissingPermission")
    fun connectTo(device: BluetoothDevice) {
        log(Log.DEBUG, "connectTo ${device.address}")
        connect(device)
            .retry(3, 300)       // 3 retries with 300ms between attempts
            .useAutoConnect(false)
            .timeout(15_000)     // 15 second overall timeout
            .done { log(Log.DEBUG, "Connected + ready") }
            .fail { _, status ->
                log(Log.ERROR, "connect failed status=$status")
                onConnectionLost("Connection failed (status=$status)")
            }
            .enqueue()
    }
}