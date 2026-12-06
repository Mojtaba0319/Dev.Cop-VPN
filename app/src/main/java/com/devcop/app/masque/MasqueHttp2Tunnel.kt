package com.devcop.app.masque

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * Pure Kotlin RFC 9484 CONNECT-IP client over HTTP/2 (ALPN "h2").
 * Matches Cloudflare MASQUE HTTP/2 transport headers and capsule framing.
 */
class MasqueHttp2Tunnel(
    private val endpointIp: String,
    private val endpointPort: Int,
    private val clientCertificate: X509Certificate,
    private val clientPrivateKey: PrivateKey,
    private val peerPublicKey: PublicKey?,
    private val sni: String = MasqueTlsConfig.DEFAULT_MASQUE_SNI,
    private val connectTimeoutMs: Long = 8_000L,
    private val protectSocket: (Socket) -> Boolean
) : MasqueTunnel {

    override val protocolName: String = "HTTP/2 MASQUE"

    private var rawSocket: Socket? = null
    private var sslSocket: SSLSocket? = null
    private var output: OutputStream? = null
    private val writeLock = Any()
    private val closed = AtomicBoolean(false)
    private var txPacketScratch = ByteArray(2048)
    private val txHeaderScratch = ByteArray(20)

    @Volatile
    private var pendingPingSentNanos: Long = 0L

    @Volatile
    private var pendingPingDeferred: CompletableDeferred<Int>? = null

    private var readerThread: Thread? = null

    override suspend fun connect(
        onPacketReceived: (ByteArray) -> Unit,
        onDisconnected: (Throwable?) -> Unit
    ) {
        val connectReady = CompletableDeferred<Unit>()
        val resolvedSni = MasqueTlsConfig.masqueSniOrDefault(sni)

        withContext(Dispatchers.IO) {
            val baseSocket = Socket()
            protectSocket(baseSocket)
            baseSocket.tcpNoDelay = true
            baseSocket.soTimeout = connectTimeoutMs.toInt().coerceAtLeast(3_000)
            baseSocket.connect(InetSocketAddress(endpointIp, endpointPort), connectTimeoutMs.toInt().coerceAtLeast(2_000))
            rawSocket = baseSocket

            val sslCtx = SSLContext.getInstance("TLS")
            sslCtx.init(
                arrayOf(DerCertGenerator.createClientKeyManager(clientCertificate, clientPrivateKey)),
                arrayOf(DerCertGenerator.createPinningTrustManager(peerPublicKey, resolvedSni)),
                SecureRandom()
            )

            val tls = sslCtx.socketFactory.createSocket(
                baseSocket,
                resolvedSni,
                endpointPort,
                true
            ) as SSLSocket

            MasqueTlsConfig.applyChromeH2TlsProfile(tls, resolvedSni, arrayOf("h2", "http/1.1"))
            tls.startHandshake()
            val negotiated = tls.applicationProtocol
            if (negotiated != null && negotiated.isNotEmpty() && negotiated != "h2") {
                tls.close()
                throw IOException("Expected ALPN h2, negotiated '$negotiated'")
            }

            sslSocket = tls
            val out = BufferedOutputStream(tls.outputStream, IO_BUFFER_SIZE)
            output = out
            val input = DataInputStream(BufferedInputStream(tls.inputStream, IO_BUFFER_SIZE))

            // Send HTTP/2 client connection preface + Aether flow control settings
            synchronized(writeLock) {
                out.write(H2_PREFACE)
                val settingsPayload = byteArrayOf(
                    0x00, 0x02, 0x00, 0x00, 0x00, 0x00, // SETTINGS_ENABLE_PUSH = 0
                    0x00, 0x04, 0x00, 0x80.toByte(), 0x00, 0x00, // SETTINGS_INITIAL_WINDOW_SIZE = 8MB
                    0x00, 0x05, 0x00, 0x01, 0x00, 0x00  // SETTINGS_MAX_FRAME_SIZE = 65536
                )
                writeFrameLocked(out, FRAME_SETTINGS, 0, 0, settingsPayload)
                // Connection-level WINDOW_UPDATE -> 16MB total window
                writeWindowUpdateLocked(out, 0, (16 * 1024 * 1024) - 65_535)
                // Stream 1: CONNECT cloudflareaccess.com:443 with cf-connect-ip headers
                val headerBlock = encodeConnectHeaders()
                writeFrameLocked(out, FRAME_HEADERS, FLAG_END_HEADERS, 1, headerBlock)
                out.flush()
            }

            readerThread = thread(start = true, isDaemon = true, name = "masque-h2-reader") {
                readLoop(input, out, connectReady, onPacketReceived, onDisconnected)
            }
        }

        withTimeout(connectTimeoutMs.coerceAtLeast(3_000L)) {
            connectReady.await()
        }
        // Clear read timeout once tunnel stream is established so idle periods don't time out
        runCatching { sslSocket?.soTimeout = 0 }
    }

    private fun readLoop(
        input: DataInputStream,
        out: OutputStream,
        connectReady: CompletableDeferred<Unit>,
        onPacketReceived: (ByteArray) -> Unit,
        onDisconnected: (Throwable?) -> Unit
    ) {
        val headerBuf = ByteArray(9)
        var framePayloadScratch = ByteArray(65536)
        var capsuleBuf = ByteArray(65536)
        var capsuleLen = 0
        var unackedConnBytes = 0
        var unackedStreamBytes = 0
        var exitError: Throwable? = null

        try {
            while (!closed.get()) {
                input.readFully(headerBuf)
                val payloadLen = ((headerBuf[0].toInt() and 0xFF) shl 16) or
                    ((headerBuf[1].toInt() and 0xFF) shl 8) or
                    (headerBuf[2].toInt() and 0xFF)
                val frameType = headerBuf[3].toInt() and 0xFF
                val flags = headerBuf[4].toInt() and 0xFF
                val streamId = ((headerBuf[5].toInt() and 0x7F) shl 24) or
                    ((headerBuf[6].toInt() and 0xFF) shl 16) or
                    ((headerBuf[7].toInt() and 0xFF) shl 8) or
                    (headerBuf[8].toInt() and 0xFF)

                if (frameType == FRAME_DATA && streamId == 1) {
                    if (payloadLen > 0) {
                        val targetBuf = if (payloadLen <= framePayloadScratch.size) {
                            framePayloadScratch
                        } else {
                            ByteArray(payloadLen).also { framePayloadScratch = it }
                        }
                        input.readFully(targetBuf, 0, payloadLen)

                        if (capsuleLen + payloadLen > capsuleBuf.size) {
                            val newCap = maxOf(capsuleBuf.size * 2, capsuleLen + payloadLen)
                            capsuleBuf = capsuleBuf.copyOf(newCap)
                        }
                        System.arraycopy(targetBuf, 0, capsuleBuf, capsuleLen, payloadLen)
                        capsuleLen += payloadLen

                        var offset = 0
                        while (offset < capsuleLen) {
                            val cType = QuicVarint.parse(capsuleBuf, offset, capsuleLen) ?: break
                            val cLen = QuicVarint.parse(capsuleBuf, offset + cType.bytesRead, capsuleLen) ?: break
                            val hdrSize = cType.bytesRead + cLen.bytesRead
                            val totalCapsuleSize = hdrSize + cLen.value.toInt()
                            if (offset + totalCapsuleSize > capsuleLen) break

                            if (cType.value == 0L && cLen.value > 0L) {
                                val pktLen = cLen.value.toInt()
                                HpackSupport.stripDatagramContextSlice(capsuleBuf, offset + hdrSize, pktLen)
                                    ?.let(onPacketReceived)
                            }
                            offset += totalCapsuleSize
                        }

                        if (offset > 0) {
                            val remaining = capsuleLen - offset
                            if (remaining > 0) {
                                System.arraycopy(capsuleBuf, offset, capsuleBuf, 0, remaining)
                            }
                            capsuleLen = remaining
                        }

                        unackedConnBytes += payloadLen
                        unackedStreamBytes += payloadLen
                        if (unackedConnBytes >= 512 * 1024 || unackedStreamBytes >= 512 * 1024) {
                            synchronized(writeLock) {
                                if (unackedConnBytes >= 512 * 1024) {
                                    writeWindowUpdateLocked(out, 0, unackedConnBytes)
                                    unackedConnBytes = 0
                                }
                                if (unackedStreamBytes >= 512 * 1024) {
                                    writeWindowUpdateLocked(out, 1, unackedStreamBytes)
                                    unackedStreamBytes = 0
                                }
                                out.flush()
                            }
                        }
                    }
                    if ((flags and FLAG_END_STREAM) != 0) {
                        throw EOFException("Server closed MASQUE HTTP/2 stream")
                    }
                    continue
                }

                val payload = if (payloadLen > 0) {
                    ByteArray(payloadLen).also { input.readFully(it) }
                } else {
                    ByteArray(0)
                }

                when (frameType) {
                    FRAME_SETTINGS -> {
                        if ((flags and FLAG_ACK) == 0) {
                            synchronized(writeLock) {
                                writeFrameLocked(out, FRAME_SETTINGS, FLAG_ACK, 0, ByteArray(0))
                                out.flush()
                            }
                        }
                    }

                    FRAME_PING -> {
                        if ((flags and FLAG_ACK) == 0) {
                            synchronized(writeLock) {
                                writeFrameLocked(out, FRAME_PING, FLAG_ACK, 0, payload)
                                out.flush()
                            }
                        } else {
                            val sent = pendingPingSentNanos
                            if (sent > 0L) {
                                val rttMs = ((System.nanoTime() - sent) / 1_000_000L).toInt().coerceAtLeast(1)
                                pendingPingDeferred?.complete(rttMs)
                            }
                        }
                    }

                    FRAME_HEADERS -> {
                        if (streamId == 1) {
                            val status = HpackSupport.extractH2StatusCode(payload)
                            if (status in 200..299) {
                                connectReady.complete(Unit)
                            } else {
                                val err = IOException("MASQUE HTTP/2 CONNECT rejected with status $status")
                                connectReady.completeExceptionally(err)
                                throw err
                            }
                        }
                    }

                    FRAME_DATA -> {
                        // Non-stream-1 DATA frames are ignored
                    }

                    // Non-stream-1 DATA handling completed above

                    FRAME_RST_STREAM -> {
                        if (streamId == 1) {
                            throw IOException("MASQUE HTTP/2 stream reset by peer")
                        }
                    }

                    FRAME_GOAWAY -> {
                        throw IOException("MASQUE HTTP/2 GOAWAY received")
                    }
                }
            }
        } catch (t: Throwable) {
            exitError = t
            if (!connectReady.isCompleted) {
                connectReady.completeExceptionally(t)
            }
        } finally {
            if (!closed.getAndSet(true)) {
                closeSockets()
                onDisconnected(exitError)
            }
        }
    }

    override fun sendPacket(packet: ByteArray, length: Int) {
        if (closed.get() || length <= 0 || length > packet.size) return
        val out = output ?: return

        synchronized(writeLock) {
            if (closed.get()) return
            if (txPacketScratch.size < length) {
                txPacketScratch = ByteArray(length)
            }
            System.arraycopy(packet, 0, txPacketScratch, 0, length)
            if (!IpPacketValidator.prepareOutgoingPacket(txPacketScratch, 0, length)) return

            val lenVarintSize = QuicVarint.bytesNeeded(length.toLong())
            val framePayloadLen = 1 + lenVarintSize + length

            txHeaderScratch[0] = ((framePayloadLen ushr 16) and 0xFF).toByte()
            txHeaderScratch[1] = ((framePayloadLen ushr 8) and 0xFF).toByte()
            txHeaderScratch[2] = (framePayloadLen and 0xFF).toByte()
            txHeaderScratch[3] = FRAME_DATA.toByte()
            txHeaderScratch[4] = 0
            txHeaderScratch[5] = 0
            txHeaderScratch[6] = 0
            txHeaderScratch[7] = 0
            txHeaderScratch[8] = 1
            txHeaderScratch[9] = 0 // Capsule type 0x00 (DATAGRAM)
            QuicVarint.encodeInto(length.toLong(), txHeaderScratch, 10)

            out.write(txHeaderScratch, 0, 10 + lenVarintSize)
            out.write(txPacketScratch, 0, length)
            out.flush()
        }
    }

    override suspend fun measurePingMs(): Int? {
        if (closed.get()) return null
        val out = output ?: return null
        val deferred = CompletableDeferred<Int>()
        pendingPingDeferred = deferred
        pendingPingSentNanos = System.nanoTime()
        val pingData = ByteArray(8) { (it + 1).toByte() }
        return try {
            synchronized(writeLock) {
                writeFrameLocked(out, FRAME_PING, 0, 0, pingData)
                out.flush()
            }
            withTimeout(3_000L) {
                deferred.await()
            }
        } catch (_: Throwable) {
            null
        }
    }

    override fun close() {
        if (closed.getAndSet(true)) return
        closeSockets()
    }

    private fun closeSockets() {
        runCatching { sslSocket?.close() }
        runCatching { rawSocket?.close() }
    }

    private fun writeFrameLocked(
        out: OutputStream,
        type: Int,
        flags: Int,
        streamId: Int,
        payload: ByteArray
    ) {
        val len = payload.size
        val hdr = byteArrayOf(
            ((len ushr 16) and 0xFF).toByte(),
            ((len ushr 8) and 0xFF).toByte(),
            (len and 0xFF).toByte(),
            (type and 0xFF).toByte(),
            (flags and 0xFF).toByte(),
            ((streamId ushr 24) and 0x7F).toByte(),
            ((streamId ushr 16) and 0xFF).toByte(),
            ((streamId ushr 8) and 0xFF).toByte(),
            (streamId and 0xFF).toByte()
        )
        out.write(hdr)
        if (len > 0) {
            out.write(payload)
        }
    }

    private fun writeWindowUpdateLocked(out: OutputStream, streamId: Int, increment: Int) {
        val inc = increment and 0x7FFFFFFF
        val payload = byteArrayOf(
            ((inc ushr 24) and 0xFF).toByte(),
            ((inc ushr 16) and 0xFF).toByte(),
            ((inc ushr 8) and 0xFF).toByte(),
            (inc and 0xFF).toByte()
        )
        writeFrameLocked(out, FRAME_WINDOW_UPDATE, 0, streamId, payload)
    }

    private fun encodeConnectHeaders(): ByteArray {
        val out = ByteArrayOutputStream()
        writeLiteralHeader(out, ":method", "CONNECT")
        writeLiteralHeader(out, ":authority", "cloudflareaccess.com:443")
        writeLiteralHeader(out, "cf-connect-proto", "cf-connect-ip")
        writeLiteralHeader(out, "pq-enabled", "false")
        writeLiteralHeader(out, "user-agent", "")
        return out.toByteArray()
    }

    private fun writeLiteralHeader(out: ByteArrayOutputStream, name: String, value: String) {
        // HPACK Literal Header Field without Indexing - New Name (0x00)
        out.write(0x00)
        writeHpackString(out, name.toByteArray(StandardCharsets.US_ASCII))
        writeHpackString(out, value.toByteArray(StandardCharsets.US_ASCII))
    }

    private fun writeHpackString(out: ByteArrayOutputStream, bytes: ByteArray) {
        // Plain (non-Huffman) integer encoding with 7-bit prefix
        val len = bytes.size
        if (len < 127) {
            out.write(len)
        } else {
            out.write(127)
            var rem = len - 127
            while (rem >= 128) {
                out.write((rem and 0x7F) or 0x80)
                rem = rem ushr 7
            }
            out.write(rem)
        }
        out.write(bytes)
    }

    companion object {
        const val MASQUE_SNI = MasqueTlsConfig.DEFAULT_MASQUE_SNI
        private val H2_PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)

        private const val IO_BUFFER_SIZE = 32 * 1024
        private const val FRAME_DATA = 0x0
        private const val FRAME_HEADERS = 0x1
        private const val FRAME_RST_STREAM = 0x3
        private const val FRAME_SETTINGS = 0x4
        private const val FRAME_PING = 0x6
        private const val FRAME_GOAWAY = 0x7
        private const val FRAME_WINDOW_UPDATE = 0x8

        private const val FLAG_ACK = 0x1
        private const val FLAG_END_STREAM = 0x1
        private const val FLAG_END_HEADERS = 0x4
    }
}
