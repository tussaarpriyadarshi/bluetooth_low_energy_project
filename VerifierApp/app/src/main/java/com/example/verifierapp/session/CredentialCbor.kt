package com.example.verifierapp.session

import java.io.ByteArrayOutputStream

data class CredentialResponse(
    val status: String,
    val data: Map<String, String> = emptyMap(),
    val portrait: ByteArray? = null,
    val portraitMime: String? = null
)

object CredentialCbor {
    fun encode(response: CredentialResponse): ByteArray {
        val values = linkedMapOf<String, Any>(
            "status" to response.status
        )
        if (response.data.isNotEmpty()) values["data"] = response.data
        response.portrait?.let { values["portrait"] = it }
        response.portraitMime?.let { values["portrait_mime"] = it }
        return CborWriter().apply { writeMap(values) }.toByteArray()
    }

    fun decode(bytes: ByteArray): CredentialResponse {
        val root = CborReader(bytes).readMap()
        val data = (root["data"] as? Map<*, *>)
            ?.mapNotNull { (key, value) ->
                val k = key as? String ?: return@mapNotNull null
                val v = value as? String ?: return@mapNotNull null
                k to v
            }
            ?.toMap()
            ?: emptyMap()

        return CredentialResponse(
            status = root["status"] as? String ?: "",
            data = data,
            portrait = root["portrait"] as? ByteArray,
            portraitMime = root["portrait_mime"] as? String
        )
    }
}

private class CborWriter {
    private val out = ByteArrayOutputStream()

    fun toByteArray(): ByteArray = out.toByteArray()

    fun writeMap(values: Map<String, Any>) {
        writeTypeAndLength(5, values.size.toLong())
        values.forEach { (key, value) ->
            writeText(key)
            writeValue(value)
        }
    }

    private fun writeValue(value: Any) {
        when (value) {
            is String -> writeText(value)
            is ByteArray -> writeBytes(value)
            is Map<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                writeMap(value as Map<String, Any>)
            }
            else -> error("Unsupported CBOR value: ${value::class.java.name}")
        }
    }

    private fun writeText(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        writeTypeAndLength(3, bytes.size.toLong())
        out.write(bytes)
    }

    private fun writeBytes(value: ByteArray) {
        writeTypeAndLength(2, value.size.toLong())
        out.write(value)
    }

    private fun writeTypeAndLength(major: Int, length: Long) {
        require(length >= 0)
        fun initial(additional: Int) = ((major shl 5) or additional)
        when {
            length < 24 -> out.write(initial(length.toInt()))
            length <= 0xff -> {
                out.write(initial(24))
                out.write(length.toInt())
            }
            length <= 0xffff -> {
                out.write(initial(25))
                out.write(((length.toInt() ushr 8) and 0xff))
                out.write((length.toInt() and 0xff))
            }
            length <= 0xffffffffL -> {
                out.write(initial(26))
                out.write(((length ushr 24) and 0xff).toInt())
                out.write(((length ushr 16) and 0xff).toInt())
                out.write(((length ushr 8) and 0xff).toInt())
                out.write((length and 0xff).toInt())
            }
            else -> {
                out.write(initial(27))
                for (shift in 56 downTo 0 step 8) {
                    out.write(((length ushr shift) and 0xff).toInt())
                }
            }
        }
    }
}

private class CborReader(private val bytes: ByteArray) {
    private var offset = 0

    fun readMap(): Map<String, Any> {
        val value = readValue()
        require(value is Map<*, *>) { "Expected CBOR map" }
        @Suppress("UNCHECKED_CAST")
        return value as Map<String, Any>
    }

    private fun readValue(): Any {
        val first = readByte()
        val major = first ushr 5
        val additional = first and 0x1f
        val length = readLength(additional)
        return when (major) {
            2 -> readBytes(length)
            3 -> String(readBytes(length), Charsets.UTF_8)
            5 -> {
                val map = linkedMapOf<String, Any>()
                repeat(length.toInt()) {
                    val key = readValue() as? String ?: error("CBOR map key must be text")
                    map[key] = readValue()
                }
                map
            }
            else -> error("Unsupported CBOR major type: $major")
        }
    }

    private fun readLength(additional: Int): Long {
        return when (additional) {
            in 0..23 -> additional.toLong()
            24 -> readByte().toLong()
            25 -> ((readByte() shl 8) or readByte()).toLong()
            26 -> {
                var value = 0L
                repeat(4) { value = (value shl 8) or readByte().toLong() }
                value
            }
            27 -> {
                var value = 0L
                repeat(8) { value = (value shl 8) or readByte().toLong() }
                value
            }
            else -> error("Unsupported CBOR additional info: $additional")
        }
    }

    private fun readBytes(length: Long): ByteArray {
        require(length <= Int.MAX_VALUE) { "CBOR item too large" }
        val end = offset + length.toInt()
        require(end <= bytes.size) { "CBOR truncated" }
        return bytes.copyOfRange(offset, end).also { offset = end }
    }

    private fun readByte(): Int {
        require(offset < bytes.size) { "CBOR truncated" }
        return bytes[offset++].toInt() and 0xff
    }
}
