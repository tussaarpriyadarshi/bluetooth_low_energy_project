package com.example.verifierapp.ble  // change to holderapp.ble in Holder project

import java.util.UUID

object BleConstants {
    // Fixed characteristic UUIDs — same in both apps.
    // The SERVICE UUID is session-specific (comes from QR), not hardcoded.
    val AUTH_CHAR_UUID: UUID = UUID.fromString("0000aaaa-0000-1000-8000-00805f9b34fb")
    val REQUEST_CHAR_UUID: UUID = UUID.fromString("0000bbbb-0000-1000-8000-00805f9b34fb")
    val RESPONSE_CHAR_UUID: UUID = UUID.fromString("0000cccc-0000-1000-8000-00805f9b34fb")
    val CANCEL_CHAR_UUID: UUID = UUID.fromString("0000dddd-0000-1000-8000-00805f9b34fb")
    val ACK_CHAR_UUID: UUID = UUID.fromString("0000eeee-0000-1000-8000-00805f9b34fb")

    // Standard CCCD UUID for enabling notifications
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val REQUESTED_MTU = 517
}
