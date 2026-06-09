package com.example.verifierapp.session  // adjust package for Holder



import org.json.JSONArray
import org.json.JSONObject


/**
 * What the QR code contains. Serialized as JSON for readability.
 * In production this would be CBOR-encoded DeviceEngagement per ISO 18013-5.
 */
data class SessionPayload(
    val version: Int,
    val serviceUuid: String,
    val sessionToken: String,    // base64, authenticates the connector
    val sessionKey: String,      // base64 AES-256 key
    val requestedFields: List<String>
) {
    fun toJson(): String = JSONObject().apply {
        put("v", version)
        put("uuid", serviceUuid)
        put("tok", sessionToken)
        put("key", sessionKey)
        put("fields", JSONArray(requestedFields))
    }.toString()

    companion object {
        fun fromJson(raw: String): SessionPayload {
            val j = JSONObject(raw)
            val arr = j.getJSONArray("fields")
            val fields = (0 until arr.length()).map { arr.getString(it) }
            return SessionPayload(
                version = j.getInt("v"),
                serviceUuid = j.getString("uuid"),
                sessionToken = j.getString("tok"),
                sessionKey = j.getString("key"),
                requestedFields = fields
            )
        }
    }
}