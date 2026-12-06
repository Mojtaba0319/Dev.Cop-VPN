package com.devcop.app.masque

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer

object QuicVarint {

    fun bytesNeeded(value: Long): Int {
        require(value in 0L..4611686018427387903L) { "Varint out of range: $value" }
        return when {
            value <= 63L -> 1
            value <= 16383L -> 2
            value <= 1073741823L -> 4
            else -> 8
        }
    }

    fun encode(value: Long): ByteArray {
        val len = bytesNeeded(value)
        val out = ByteArray(len)
        encodeInto(value, out, 0)
        return out
    }

    fun encodeInto(value: Long, dest: ByteArray, offset: Int): Int {
        val len = bytesNeeded(value)
        when (len) {
            1 -> {
                dest[offset] = value.toByte()
            }
            2 -> {
                dest[offset] = (0x40 or ((value ushr 8).toInt() and 0x3F)).toByte()
                dest[offset + 1] = value.toByte()
            }
            4 -> {
                dest[offset] = (0x80 or ((value ushr 24).toInt() and 0x3F)).toByte()
                dest[offset + 1] = (value ushr 16).toByte()
                dest[offset + 2] = (value ushr 8).toByte()
                dest[offset + 3] = value.toByte()
            }
            8 -> {
                dest[offset] = (0xC0 or ((value ushr 56).toInt() and 0x3F)).toByte()
                dest[offset + 1] = (value ushr 48).toByte()
                dest[offset + 2] = (value ushr 40).toByte()
                dest[offset + 3] = (value ushr 32).toByte()
                dest[offset + 4] = (value ushr 24).toByte()
                dest[offset + 5] = (value ushr 16).toByte()
                dest[offset + 6] = (value ushr 8).toByte()
                dest[offset + 7] = value.toByte()
            }
        }
        return len
    }

    fun write(out: ByteArrayOutputStream, value: Long) {
        out.write(encode(value))
    }

    data class ParseResult(val value: Long, val bytesRead: Int)

    fun parse(buf: ByteArray, offset: Int = 0, limit: Int = buf.size): ParseResult? {
        if (offset >= limit) return null
        val first = buf[offset].toInt() and 0xFF
        val len = 1 shl (first ushr 6)
        if (offset + len > limit) return null
        var value = (first and 0x3F).toLong()
        for (i in 1 until len) {
            value = (value shl 8) or (buf[offset + i].toInt() and 0xFF).toLong()
        }
        return ParseResult(value, len)
    }

    fun read(input: InputStream): Long {
        val first = input.read()
        if (first < 0) throw EOFException("EOF reading QUIC varint")
        val len = 1 shl (first ushr 6)
        var value = (first and 0x3F).toLong()
        for (i in 1 until len) {
            val b = input.read()
            if (b < 0) throw EOFException("Truncated QUIC varint")
            value = (value shl 8) or b.toLong()
        }
        return value
    }

    fun read(buffer: ByteBuffer): Long {
        if (!buffer.hasRemaining()) throw EOFException("Buffer empty")
        val first = buffer.get().toInt() and 0xFF
        val len = 1 shl (first ushr 6)
        if (buffer.remaining() < len - 1) throw EOFException("Truncated varint in ByteBuffer")
        var value = (first and 0x3F).toLong()
        for (i in 1 until len) {
            value = (value shl 8) or (buffer.get().toInt() and 0xFF).toLong()
        }
        return value
    }
}

object IpPacketValidator {
    /**
     * Validates an outgoing IP packet read from the Android TUN device and decrements TTL/HopLimit
     * per RFC 9484 CONNECT-IP forwarding rules. Returns false if packet should be dropped.
     */
    fun prepareOutgoingPacket(packet: ByteArray, length: Int): Boolean =
        prepareOutgoingPacket(packet, 0, length)

    fun prepareOutgoingPacket(packet: ByteArray, offset: Int, length: Int): Boolean {
        if (offset < 0 || length <= 0 || offset + length > packet.size) return false
        val version = (packet[offset].toInt() ushr 4) and 0x0F
        return when (version) {
            4 -> {
                if (length < 20) return false
                val ihlBytes = (packet[offset].toInt() and 0x0F) * 4
                if (ihlBytes < 20 || ihlBytes > length) return false
                val ttl = packet[offset + 8].toInt() and 0xFF
                if (ttl <= 1) return false
                packet[offset + 8] = (ttl - 1).toByte()
                // Clear and recompute IPv4 header checksum
                packet[offset + 10] = 0
                packet[offset + 11] = 0
                val checksum = computeIpv4Checksum(packet, ihlBytes, offset)
                packet[offset + 10] = (checksum ushr 8).toByte()
                packet[offset + 11] = (checksum and 0xFF).toByte()
                true
            }
            6 -> {
                if (length < 40) return false
                val hopLimit = packet[offset + 7].toInt() and 0xFF
                if (hopLimit <= 1) return false
                packet[offset + 7] = (hopLimit - 1).toByte()
                true
            }
            else -> false
        }
    }

    fun computeIpv4Checksum(header: ByteArray, headerLenBytes: Int, offset: Int = 0): Int {
        var sum = 0L
        var i = 0
        while (i + 1 < headerLenBytes) {
            val word = ((header[offset + i].toInt() and 0xFF) shl 8) or (header[offset + i + 1].toInt() and 0xFF)
            sum += word
            i += 2
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }
}
