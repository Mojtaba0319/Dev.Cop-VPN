package com.devcop.app.masque

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import tech.kwik.core.DatagramSocketFactory
import tech.kwik.core.QuicClientConnection
import tech.kwik.core.QuicStream
import tech.kwik.core.log.NullLogger
import tech.kwik.qpack.Decoder
import tech.kwik.qpack.Encoder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.PrivateKey
import java.security.PublicKey
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.AbstractMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * RFC 9484 CONNECT-IP over HTTP/3 & QUIC Datagrams (RFC 9297 / 9221) powered by Kwik & QPACK.
 */
class MasqueHttp3Tunnel(
    private val endpointIp: String,
    private val endpointPort: Int,
    private val clientCertificate: X509Certificate,
    private val clientPrivateKey: PrivateKey,
    private val peerPublicKey: PublicKey?,
    private val sni: String = MasqueTlsConfig.DEFAULT_MASQUE_SNI,
    private val connectTimeoutMs: Long = 7_000L,
    private val sharedCallbackExecutor: ExecutorService? = null,
    private val sharedDatagramExecutor: ExecutorService? = null,
    private val protectDatagramSocket: (DatagramSocket) -> Boolean
) : MasqueTunnel {

    override val protocolName: String = "HTTP/3 MASQUE"

    private var quicConnection: QuicClientConnection? = null
    private var controlStream: QuicStream? = null
    private var qpackEncStream: QuicStream? = null
    private var qpackDecStream: QuicStream? = null
    private var connectStream: QuicStream? = null
    private var ownedCallbackExecutor: ExecutorService? = null
    private var ownedDatagramExecutor: ExecutorService? = null
    private val closed = AtomicBoolean(false)

    @Volatile
    private var expectedQuarterStreamId: Long = -1L

    @Volatile
    private var datagramPrefix: ByteArray = ByteArray(0)

    override suspend fun connect(
        onPacketReceived: (ByteArray) -> Unit,
        onDisconnected: (Throwable?) -> Unit
    ) {
        val serverSettingsReady = CompletableDeferred<Unit>()
        val resolvedSni = MasqueTlsConfig.masqueSniOrDefault(sni)

        try {
            withContext(Dispatchers.IO) {
                val socketFactory = object : DatagramSocketFactory {
                    override fun createSocket(destination: InetAddress): DatagramSocket =
                        DatagramSocket().also { protectDatagramSocket(it) }

                    override fun createSocket(destination: InetAddress, localPort: Int?): DatagramSocket {
                        val sock = if (localPort == null) {
                            DatagramSocket()
                        } else {
                            DatagramSocket(InetSocketAddress(localPort))
                        }
                        protectDatagramSocket(sock)
                        return sock
                    }
                }

                val builder = QuicClientConnection.newBuilder()
                    .host(resolvedSni)
                    .proxy(endpointIp)
                    .port(endpointPort)
                    .applicationProtocol("h3")
                    .connectionIdLength(20)
                    .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                    .maxIdleTimeout(Duration.ofSeconds(120))
                    .clientCertificate(clientCertificate)
                    .clientCertificateKey(clientPrivateKey)
                    .customTrustManager(DerCertGenerator.createPinningTrustManager(peerPublicKey, resolvedSni))
                    .noServerHostnameVerification()
                    .socketFactory(socketFactory)
                    .enableDatagramExtension()
                    .maxOpenPeerInitiatedUnidirectionalStreams(3)
                    .maxOpenPeerInitiatedBidirectionalStreams(0)
                    .logger(NullLogger())

                MasqueTlsConfig.applyChromeH3Profile(builder)
                val conn = builder.build()

                quicConnection = conn

                val cbExecutor = sharedCallbackExecutor
                    ?: Executors.newSingleThreadExecutor().also { ownedCallbackExecutor = it }
                val dgExecutor = sharedDatagramExecutor
                    ?: Executors.newSingleThreadExecutor().also { ownedDatagramExecutor = it }

                conn.setPeerInitiatedStreamCallback { stream ->
                    cbExecutor.execute {
                        handleServerUniStream(stream, serverSettingsReady)
                    }
                }

                conn.setDatagramHandler({ datagram ->
                    if (closed.get()) return@setDatagramHandler
                    val qsid = QuicVarint.parse(datagram, 0, datagram.size) ?: return@setDatagramHandler
                    if (qsid.value != expectedQuarterStreamId) return@setDatagramHandler
                    val ctxId = QuicVarint.parse(datagram, qsid.bytesRead, datagram.size) ?: return@setDatagramHandler
                    if (ctxId.value != 0L) return@setDatagramHandler
                    val hdrLen = qsid.bytesRead + ctxId.bytesRead
                    if (hdrLen < datagram.size) {
                        onPacketReceived(datagram.copyOfRange(hdrLen, datagram.size))
                    }
                }, dgExecutor)

                conn.connect()

                if (!conn.isDatagramExtensionEnabled) {
                    throw IOException("MASQUE peer did not negotiate QUIC Datagram extension")
                }

                // 1. Open HTTP/3 Control stream (type 0x00) and send SETTINGS
                val ctrl = conn.createStream(false).also { controlStream = it }
                val ctrlOut = ctrl.outputStream
                ctrlOut.write(0x00) // STREAM_TYPE_CONTROL_STREAM
                ctrlOut.write(buildSettingsFrame())
                ctrlOut.flush()

                // 2. Open QPACK encoder (0x02) and decoder (0x03) streams
                qpackEncStream = conn.createStream(false).also {
                    it.outputStream.write(0x02)
                    it.outputStream.flush()
                }
                qpackDecStream = conn.createStream(false).also {
                    it.outputStream.write(0x03)
                    it.outputStream.flush()
                }
            }

            // Wait briefly for server HTTP/3 SETTINGS frame
            withTimeoutOrNull(3_000L) {
                serverSettingsReady.await()
            }

            withContext(Dispatchers.IO) {
                val conn = quicConnection ?: throw IOException("QUIC connection not initialized")
                val reqStream = conn.createStream(true).also { connectStream = it }
                val qsid = reqStream.streamId.toLong() / 4L
                expectedQuarterStreamId = qsid
                val qsidBytes = QuicVarint.encode(qsid)
                datagramPrefix = ByteArray(qsidBytes.size + 1).apply {
                    System.arraycopy(qsidBytes, 0, this, 0, qsidBytes.size)
                    this[qsidBytes.size] = 0x00 // Context ID 0
                }

                val encoder = Encoder.newBuilder().build()
                val headers = listOf(
                    AbstractMap.SimpleEntry(":method", "CONNECT"),
                    AbstractMap.SimpleEntry(":protocol", "cf-connect-ip"),
                    AbstractMap.SimpleEntry(":scheme", "https"),
                    AbstractMap.SimpleEntry(":authority", "cloudflareaccess.com"),
                    AbstractMap.SimpleEntry(":path", "/"),
                    AbstractMap.SimpleEntry("capsule-protocol", "?1"),
                    AbstractMap.SimpleEntry("user-agent", "")
                )
                val compressed = encoder.compressHeaders(headers)
                compressed.flip()
                val headerPayload = ByteArray(compressed.remaining())
                compressed.get(headerPayload)

                val frameOut = ByteArrayOutputStream()
                frameOut.write(0x01) // FRAME_TYPE_HEADERS
                QuicVarint.write(frameOut, headerPayload.size.toLong())
                frameOut.write(headerPayload)

                reqStream.outputStream.write(frameOut.toByteArray())
                reqStream.outputStream.flush()

                // Read HTTP/3 response HEADERS frame
                val statusCode = withTimeout(connectTimeoutMs.coerceAtLeast(3_000L)) {
                    readConnectResponseStatus(reqStream.inputStream)
                }
                if (statusCode !in 200..299) {
                    throw IOException("MASQUE HTTP/3 CONNECT rejected with status $statusCode")
                }

                // Keep monitoring request stream for capsules / closure
                thread(start = true, isDaemon = true, name = "masque-h3-stream-watch") {
                    var err: Throwable? = null
                    try {
                        val buf = ByteArray(4096)
                        val input = reqStream.inputStream
                        while (!closed.get()) {
                            val n = input.read(buf)
                            if (n < 0) break
                        }
                    } catch (t: Throwable) {
                        err = t
                    } finally {
                        if (!closed.getAndSet(true)) {
                            closeInternal()
                            onDisconnected(err)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private fun handleServerUniStream(
        stream: QuicStream,
        serverSettingsReady: CompletableDeferred<Unit>
    ) {
        try {
            val input = stream.inputStream
            val streamType = QuicVarint.read(input)
            if (streamType == 0x00L) {
                while (!closed.get()) {
                    val frameType = QuicVarint.read(input)
                    val frameLen = QuicVarint.read(input)
                    skipExactly(input, frameLen)
                    if (frameType == 0x04L) {
                        serverSettingsReady.complete(Unit)
                    }
                }
            } else {
                val buf = ByteArray(1024)
                while (!closed.get() && input.read(buf) >= 0) {
                    // Drain QPACK / push streams
                }
            }
        } catch (_: Throwable) {
            // Stream closed or connection shutting down
        }
    }

    private fun readConnectResponseStatus(input: InputStream): Int {
        val decoder = Decoder.newBuilder().build()
        while (!closed.get()) {
            val frameType = QuicVarint.read(input)
            val frameLen = QuicVarint.read(input)
            if (frameLen > 256 * 1024) {
                throw IOException("HTTP/3 response frame too large: $frameLen")
            }
            val payload = ByteArray(frameLen.toInt())
            readExactly(input, payload)
            if (frameType == 0x01L) {
                val decoded = decoder.decodeStream(ByteArrayInputStream(payload))
                val statusStr = decoded.firstOrNull { it.key == ":status" }?.value
                return statusStr?.toIntOrNull() ?: 0
            }
        }
        throw EOFException("Closed before receiving HTTP/3 response headers")
    }

    private fun buildSettingsFrame(): ByteArray {
        val params = ByteArrayOutputStream()
        val settings = listOf(
            0x01L to 0L,        // QPACK_MAX_TABLE_CAPACITY
            0x07L to 0L,        // QPACK_BLOCKED_STREAMS
            0x08L to 1L,        // SETTINGS_ENABLE_CONNECT_PROTOCOL
            0x33L to 1L,        // SETTINGS_H3_DATAGRAM
            0x276L to 1L,       // Cloudflare quiche legacy H3 datagram setting
            0xFFD277L to 1L     // Draft-08 H3 datagram setting
        )
        for ((id, value) in settings) {
            QuicVarint.write(params, id)
            QuicVarint.write(params, value)
        }
        val paramBytes = params.toByteArray()
        val frame = ByteArrayOutputStream()
        QuicVarint.write(frame, 0x04L) // SETTINGS frame type
        QuicVarint.write(frame, paramBytes.size.toLong())
        frame.write(paramBytes)
        return frame.toByteArray()
    }

    override fun sendPacket(packet: ByteArray, length: Int) {
        if (closed.get() || length <= 0 || length > packet.size) return
        val conn = quicConnection ?: return
        val prefix = datagramPrefix
        if (prefix.isEmpty()) return

        val totalSize = prefix.size + length
        val maxSize = conn.maxDatagramDataSize()
        if (maxSize > 0 && totalSize > maxSize) return

        val out = ByteArray(totalSize)
        System.arraycopy(prefix, 0, out, 0, prefix.size)
        System.arraycopy(packet, 0, out, prefix.size, length)
        if (!IpPacketValidator.prepareOutgoingPacket(out, prefix.size, length)) return

        runCatching {
            conn.sendDatagram(out)
        }
    }

    override suspend fun measurePingMs(): Int? {
        val stats = quicConnection?.stats ?: return null
        val rtt = stats.latestRtt().takeIf { it > 0 } ?: stats.smoothedRtt()
        return rtt.takeIf { it > 0 }
    }

    override fun close() {
        if (closed.getAndSet(true)) return
        closeInternal()
    }

    private fun closeInternal() {
        runCatching { connectStream?.outputStream?.close() }
        runCatching { controlStream?.outputStream?.close() }
        runCatching { qpackEncStream?.outputStream?.close() }
        runCatching { qpackDecStream?.outputStream?.close() }
        runCatching { quicConnection?.close() }
        runCatching { ownedCallbackExecutor?.shutdownNow() }
        ownedCallbackExecutor = null
        runCatching { ownedDatagramExecutor?.shutdownNow() }
        ownedDatagramExecutor = null
    }

    private fun readExactly(input: InputStream, dest: ByteArray) {
        var offset = 0
        while (offset < dest.size) {
            val n = input.read(dest, offset, dest.size - offset)
            if (n < 0) throw EOFException("Unexpected EOF reading HTTP/3 frame")
            offset += n
        }
    }

    private fun skipExactly(input: InputStream, count: Long) {
        var rem = count
        val buf = ByteArray(1024)
        while (rem > 0) {
            val toRead = minOf(rem, buf.size.toLong()).toInt()
            val n = input.read(buf, 0, toRead)
            if (n < 0) throw EOFException("Unexpected EOF skipping HTTP/3 frame")
            rem -= n
        }
    }
}
