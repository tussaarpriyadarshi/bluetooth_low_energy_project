package com.example.verifierapp.ble

import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import kotlin.math.ceil
import kotlin.math.min

data class ResponseChunk(
    val messageId: Int,
    val chunkIndex: Int,
    val chunkCount: Int,
    val totalLength: Int,
    val payload: ByteArray
) {
    fun toBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(MAGIC_0)
        out.write(MAGIC_1)
        out.write(VERSION)
        out.write(0)
        writeInt(out, messageId)
        writeShort(out, chunkIndex)
        writeShort(out, chunkCount)
        writeInt(out, totalLength)
        out.write(payload)
        return out.toByteArray()
    }

    companion object {
        const val HEADER_BYTES = 16
        private const val MAGIC_0 = 0x48
        private const val MAGIC_1 = 0x52
        private const val VERSION = 1

        fun fromBytes(bytes: ByteArray): ResponseChunk {
            require(bytes.size >= HEADER_BYTES) { "Chunk too short" }
            require((bytes[0].toInt() and 0xff) == MAGIC_0 && (bytes[1].toInt() and 0xff) == MAGIC_1) {
                "Bad chunk magic"
            }
            require((bytes[2].toInt() and 0xff) == VERSION) { "Unsupported chunk version" }
            return ResponseChunk(
                messageId = readInt(bytes, 4),
                chunkIndex = readShort(bytes, 8),
                chunkCount = readShort(bytes, 10),
                totalLength = readInt(bytes, 12),
                payload = bytes.copyOfRange(HEADER_BYTES, bytes.size)
            )
        }

        private fun writeShort(out: ByteArrayOutputStream, value: Int) {
            out.write((value ushr 8) and 0xff)
            out.write(value and 0xff)
        }

        private fun writeInt(out: ByteArrayOutputStream, value: Int) {
            out.write((value ushr 24) and 0xff)
            out.write((value ushr 16) and 0xff)
            out.write((value ushr 8) and 0xff)
            out.write(value and 0xff)
        }

        private fun readShort(bytes: ByteArray, offset: Int): Int =
            ((bytes[offset].toInt() and 0xff) shl 8) or
                    (bytes[offset + 1].toInt() and 0xff)

        private fun readInt(bytes: ByteArray, offset: Int): Int =
            ((bytes[offset].toInt() and 0xff) shl 24) or
                    ((bytes[offset + 1].toInt() and 0xff) shl 16) or
                    ((bytes[offset + 2].toInt() and 0xff) shl 8) or
                    (bytes[offset + 3].toInt() and 0xff)
    }
}

class ResponseReassembler {
    private var messageId: Int? = null
    private var chunkCount: Int = 0
    private var totalLength: Int = 0
    private var chunks: Array<ByteArray?> = emptyArray()

    fun reset() {
        messageId = null
        chunkCount = 0
        totalLength = 0
        chunks = emptyArray()
    }

    fun add(packet: ByteArray): ByteArray? {
        val chunk = ResponseChunk.fromBytes(packet)
        if (messageId != chunk.messageId) {
            messageId = chunk.messageId
            chunkCount = chunk.chunkCount
            totalLength = chunk.totalLength
            chunks = arrayOfNulls(chunkCount)
        }

        require(chunk.chunkCount == chunkCount) { "Chunk count changed" }
        require(chunk.totalLength == totalLength) { "Total length changed" }
        require(chunk.chunkIndex in 0 until chunkCount) { "Chunk index out of range" }

        chunks[chunk.chunkIndex] = chunk.payload
        if (chunks.any { it == null }) return null

        val out = ByteArrayOutputStream(totalLength)
        chunks.forEach { out.write(it!!) }
        val result = out.toByteArray()
        require(result.size == totalLength) { "Reassembled response length mismatch" }
        reset()
        return result
    }
}

object ResponseChunker {
    fun buildChunks(data: ByteArray, maxPacketBytes: Int): List<ByteArray> {
        val payloadBytes = (maxPacketBytes - ResponseChunk.HEADER_BYTES)
            .coerceAtLeast(1)
        val chunkCount = ceil(data.size / payloadBytes.toDouble()).toInt().coerceAtLeast(1)
        require(chunkCount <= 0xffff) { "Response too large for chunk header" }
        val messageId = SecureRandom().nextInt()

        return (0 until chunkCount).map { index ->
            val start = index * payloadBytes
            val end = min(start + payloadBytes, data.size)
            ResponseChunk(
                messageId = messageId,
                chunkIndex = index,
                chunkCount = chunkCount,
                totalLength = data.size,
                payload = data.copyOfRange(start, end)
            ).toBytes()
        }
    }
}
