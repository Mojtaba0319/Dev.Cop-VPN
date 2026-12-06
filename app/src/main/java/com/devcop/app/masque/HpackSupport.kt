/*
 * HTTP/2 HPACK status header decoding (RFC 7541 Appendix B Huffman) and RFC 9484
 * datagram capsule context handling (matching Aether masque.rs::strip_datagram_context).
 */
package com.devcop.app.masque

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

object HpackSupport {

    fun extractH2StatusCode(block: ByteArray): Int {
        if (block.isEmpty()) return 0
        var i = 0
        while (i < block.size) {
            val b = block[i].toInt() and 0xFF
            if ((b and 0x80) != 0) {
                val idx = readHpackInt(block, i, 7) ?: return 0
                i = idx.second
                when (idx.first) {
                    8 -> return 200
                    9 -> return 204
                    10 -> return 206
                    11 -> return 304
                    12 -> return 400
                    13 -> return 404
                    14 -> return 500
                }
            } else if ((b and 0xC0) == 0x40 || (b and 0xF0) == 0x00 || (b and 0xF0) == 0x10) {
                val prefixBits = if ((b and 0xC0) == 0x40) 6 else 4
                val nameIdxParsed = readHpackInt(block, i, prefixBits) ?: return 0
                val nameIdx = nameIdxParsed.first
                i = nameIdxParsed.second
                val name = if (nameIdx == 0) {
                    val (s, next) = readHpackString(block, i) ?: return 0
                    i = next
                    s
                } else if (nameIdx in 8..14) {
                    ":status"
                } else {
                    ""
                }
                val (valStr, next) = readHpackString(block, i) ?: return 0
                i = next
                if (name == ":status") {
                    return valStr.toIntOrNull() ?: 0
                }
            } else if ((b and 0xE0) == 0x20) {
                // Dynamic table size update
                val parsed = readHpackInt(block, i, 5) ?: return 0
                i = parsed.second
            } else {
                i++
            }
        }
        return 0
    }

    /**
     * Strips an optional varint context ID (0x00) from an HTTP Datagram capsule payload
     * while accepting bare IP packets directly, matching Aether `masque::strip_datagram_context`.
     */
    fun stripDatagramContext(payload: ByteArray): ByteArray? =
        stripDatagramContextSlice(payload, 0, payload.size)

    fun stripDatagramContextSlice(buf: ByteArray, offset: Int, length: Int): ByteArray? {
        if (length <= 0 || offset < 0 || offset + length > buf.size) return null
        val limit = offset + length
        val ctx = QuicVarint.parse(buf, offset, limit)
        if (ctx != null && ctx.value == 0L && ctx.bytesRead < length) {
            val innerOffset = offset + ctx.bytesRead
            val innerLen = length - ctx.bytesRead
            if (looksLikeIpPacket(buf, innerOffset, innerLen)) {
                return buf.copyOfRange(innerOffset, limit)
            }
        }
        if (looksLikeIpPacket(buf, offset, length)) {
            return if (offset == 0 && length == buf.size) buf else buf.copyOfRange(offset, limit)
        }
        return null
    }

    fun looksLikeIpPacket(data: ByteArray, offset: Int = 0, len: Int = data.size - offset): Boolean {
        if (len < 20 || offset < 0 || offset + len > data.size) return false
        val version = (data[offset].toInt() ushr 4) and 0x0F
        return version == 4 || version == 6
    }

    private fun readHpackInt(buf: ByteArray, start: Int, prefixBits: Int): Pair<Int, Int>? {
        if (start >= buf.size) return null
        val mask = (1 shl prefixBits) - 1
        var value = buf[start].toInt() and mask
        var idx = start + 1
        if (value == mask) {
            var shift = 0
            while (idx < buf.size) {
                val b = buf[idx++].toInt() and 0xFF
                value += (b and 0x7F) shl shift
                if ((b and 0x80) == 0) break
                shift += 7
            }
        }
        return value to idx
    }

    private fun readHpackString(buf: ByteArray, start: Int): Pair<String, Int>? {
        if (start >= buf.size) return null
        val huffman = (buf[start].toInt() and 0x80) != 0
        val (len, dataStart) = readHpackInt(buf, start, 7) ?: return null
        if (len < 0 || dataStart + len > buf.size) return null
        val raw = buf.copyOfRange(dataStart, dataStart + len)
        val str = if (huffman) {
            HpackHuffman.decode(raw).orEmpty()
        } else {
            String(raw, StandardCharsets.US_ASCII)
        }
        return str to (dataStart + len)
    }
}

/**
 * RFC 7541 Appendix B canonical HPACK Huffman decoder.
 */
private object HpackHuffman {
    private class Node {
        var sym: Int = -1
        var left: Node? = null
        var right: Node? = null
    }

    private val root: Node by lazy { buildTree() }

    fun decode(encoded: ByteArray): String? {
        val out = ByteArrayOutputStream(encoded.size * 2)
        var node = root
        var current = 0
        var bits = 0
        for (byte in encoded) {
            val b = byte.toInt() and 0xFF
            for (bitIdx in 7 downTo 0) {
                val bit = (b ushr bitIdx) and 1
                current = (current shl 1) or bit
                bits++
                node = (if (bit == 0) node.left else node.right) ?: return null
                if (node.sym >= 0) {
                    if (node.sym == 256) return null // EOS must not appear inside payload
                    out.write(node.sym)
                    node = root
                    current = 0
                    bits = 0
                }
            }
        }
        // Remaining padding must be <= 7 bits and all 1s (EOS prefix)
        if (bits > 7 || (bits > 0 && current != ((1 shl bits) - 1))) {
            return null
        }
        return String(out.toByteArray(), StandardCharsets.US_ASCII)
    }

    private fun buildTree(): Node {
        val r = Node()
        for (sym in CODES.indices) {
            val code = CODES[sym]
            val len = LENGTHS[sym]
            var cur = r
            for (shift in (len - 1) downTo 0) {
                val bit = (code ushr shift) and 1
                cur = if (bit == 0) {
                    cur.left ?: Node().also { cur.left = it }
                } else {
                    cur.right ?: Node().also { cur.right = it }
                }
            }
            cur.sym = sym
        }
        return r
    }

    private val CODES = intArrayOf(
        0x1ff8, 0x7fffd8, 0xfffffe2, 0xfffffe3, 0xfffffe4, 0xfffffe5, 0xfffffe6, 0xfffffe7,
        0xfffffe8, 0xffffea, 0x3ffffffc, 0xfffffe9, 0xfffffea, 0x3ffffffd, 0xfffffeb, 0xfffffec,
        0xfffffed, 0xfffffee, 0xfffffef, 0xffffff0, 0xffffff1, 0xffffff2, 0x3ffffffe, 0xffffff3,
        0xffffff4, 0xffffff5, 0xffffff6, 0xffffff7, 0xffffff8, 0xffffff9, 0xffffffa, 0xffffffb,
        0x14, 0x3f8, 0x3f9, 0xffa, 0x1ff9, 0x15, 0xf8, 0x7fa,
        0x3fa, 0x3fb, 0xf9, 0x7fb, 0xfa, 0x16, 0x17, 0x18,
        0x0, 0x1, 0x2, 0x19, 0x1a, 0x1b, 0x1c, 0x1d,
        0x1e, 0x1f, 0x5c, 0xfb, 0x7ffc, 0x20, 0xffb, 0x3fc,
        0x1ffa, 0x21, 0x5d, 0x5e, 0x5f, 0x60, 0x61, 0x62,
        0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6a,
        0x6b, 0x6c, 0x6d, 0x6e, 0x6f, 0x70, 0x71, 0x72,
        0xfc, 0x73, 0xfd, 0x1ffb, 0x7fff0, 0x1ffc, 0x3ffc, 0x22,
        0x7ffd, 0x3, 0x23, 0x4, 0x24, 0x5, 0x25, 0x26,
        0x27, 0x6, 0x74, 0x75, 0x28, 0x29, 0x2a, 0x7,
        0x2b, 0x76, 0x2c, 0x8, 0x9, 0x2d, 0x77, 0x78,
        0x79, 0x7a, 0x7b, 0x7ffe, 0x7fc, 0x3ffd, 0x1ffd, 0xffffffc,
        0xfffe6, 0x3fffd2, 0xfffe7, 0xfffe8, 0x3fffd3, 0x3fffd4, 0x3fffd5, 0x7fffd9,
        0x3fffd6, 0x7fffda, 0x7fffdb, 0x7fffdc, 0x7fffdd, 0x7fffde, 0xffffeb, 0x7fffdf,
        0xffffec, 0xffffed, 0x3fffd7, 0x7fffe0, 0xfffe9, 0x3fffd8, 0x3fffd9, 0x7fffe1,
        0x7fffe2, 0x7fffe3, 0x7fffe4, 0x1fffdc, 0x3fffda, 0x7fffe5, 0x3fffdb, 0x7fffe6,
        0x7fffe7, 0xffffea, 0x3fffdc, 0x7fffe8, 0x7fffe9, 0x1fffdd, 0x7fffea, 0x3fffdd,
        0x7fffeb, 0xffffeb, 0x3fffde, 0x7fffec, 0x7fffed, 0x7fffee, 0x7fffef, 0x7ffff0,
        0x3fffdf, 0x3fffe0, 0x3fffe1, 0x7ffff1, 0x1fffde, 0x3fffe2, 0x7ffff2, 0x7ffff3,
        0x3fffe3, 0x3fffe4, 0x7ffff4, 0x7ffff5, 0x3fffe5, 0x7ffff6, 0x7ffff7, 0x7ffff8,
        0x3fffe6, 0x7ffff9, 0x3fffe7, 0x7ffffa, 0x3fffe8, 0x7ffffb, 0x7ffffc, 0x7ffffd,
        0x7ffffe, 0x7fffff, 0x3fffe9, 0x3fffea, 0x3fffeb, 0x7fffff0, 0x3fffec, 0x3fffed,
        0x3fffee, 0x7fffff1, 0x3fffef, 0x7fffff2, 0x7fffff3, 0x7fffff4, 0x7fffff5, 0x3ffff0,
        0x7fffff6, 0x7fffff7, 0x7fffff8, 0x7fffff9, 0x7fffffa, 0x7fffffb, 0x3ffff1, 0x3ffff2,
        0x7fffffc, 0x7fffffd, 0x7fffffe, 0x3ffff3, 0x7ffffff, 0x3ffff4, 0x3ffff5, 0x3ffff6,
        0x3ffff7, 0x3ffff8, 0x7fffffe0, 0x7fffffe1, 0x7fffffe2, 0x7fffffe3, 0x7fffffe4, 0x3ffff9,
        0x3ffffa, 0x3ffffb, 0x3ffffc, 0x3ffffd, 0x3ffffe, 0x3fffff, 0x7fffffe5, 0x7fffffe6,
        0x7fffffe7, 0x7fffffe8, 0x7fffffe9, 0x7fffffea, 0x7fffffeb, 0x7fffffec, 0x7fffffed, 0x7fffffee,
        0x3fffffff
    )

    private val LENGTHS = intArrayOf(
        13, 23, 28, 28, 28, 28, 28, 28,
        28, 24, 30, 28, 28, 30, 28, 28,
        28, 28, 28, 28, 28, 28, 30, 28,
        28, 28, 28, 28, 28, 28, 28, 28,
        6, 10, 10, 12, 13, 6, 8, 11,
        10, 10, 8, 11, 8, 6, 6, 6,
        5, 5, 5, 6, 6, 6, 6, 6,
        6, 6, 7, 8, 15, 6, 12, 10,
        13, 6, 7, 7, 7, 7, 7, 7,
        7, 7, 7, 7, 7, 7, 7, 7,
        7, 7, 7, 7, 7, 7, 7, 7,
        8, 7, 8, 13, 19, 13, 14, 6,
        15, 5, 6, 5, 6, 5, 6, 6,
        6, 5, 7, 7, 6, 6, 6, 5,
        6, 7, 6, 5, 5, 6, 7, 7,
        7, 7, 7, 15, 11, 14, 13, 28,
        20, 22, 20, 20, 22, 22, 22, 23,
        22, 23, 23, 23, 23, 23, 24, 23,
        24, 24, 22, 23, 20, 22, 22, 23,
        23, 23, 23, 21, 22, 23, 22, 23,
        23, 24, 22, 23, 23, 21, 23, 22,
        23, 24, 22, 23, 23, 23, 23, 23,
        22, 22, 22, 23, 21, 22, 23, 23,
        22, 22, 23, 23, 22, 23, 23, 23,
        22, 23, 22, 23, 22, 23, 23, 23,
        23, 23, 22, 22, 22, 27, 22, 22,
        22, 27, 22, 27, 27, 27, 27, 22,
        27, 27, 27, 27, 27, 27, 22, 22,
        27, 27, 27, 22, 27, 22, 22, 22,
        22, 22, 30, 30, 30, 30, 30, 22,
        22, 22, 22, 22, 22, 22, 30, 30,
        30, 30, 30, 30, 30, 30, 30, 30,
        30
    )
}
