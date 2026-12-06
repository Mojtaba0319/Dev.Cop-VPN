package com.devcop.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.devcop.app.MainActivity
import com.devcop.app.R
import com.devcop.app.data.MasqueAccount
import com.devcop.app.data.MasqueStorage
import com.devcop.app.data.VpnSettings
import com.devcop.app.masque.AetherEndpoint
import com.devcop.app.masque.DerCertGenerator
import com.devcop.app.masque.MasqueHttp2Tunnel
import com.devcop.app.masque.MasqueHttp3Tunnel
import com.devcop.app.masque.MasqueRegistrar
import com.devcop.app.masque.MasqueTlsConfig
import com.devcop.app.masque.MasqueTunnel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.KeyPair
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class VpnForegroundService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var connectJob: Job? = null
    private var pingJob: Job? = null

    @Volatile
    private var activeTunnel: MasqueTunnel? = null

    @Volatile
    private var tunInterface: ParcelFileDescriptor? = null

    private var tunReaderThread: Thread? = null
    private val isTearingDown = AtomicBoolean(false)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                disconnectAndStop()
                return START_NOT_STICKY
            }
            ACTION_CONNECT -> {
                val endpointOverride = intent.getStringExtra(EXTRA_ENDPOINT)
                val protocolOverride = intent.getStringExtra(EXTRA_PROTOCOL)
                startForegroundWithNotification(getString(R.string.app_name), "Connecting via MASQUE...")
                startTunnelSession(endpointOverride, protocolOverride)
                return START_STICKY
            }
            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    private fun startTunnelSession(endpointOverride: String?, protocolOverride: String?) {
        connectJob?.cancel()
        pingJob?.cancel()
        cleanupTunnelResources()
        isTearingDown.set(false)

        connectJob = serviceScope.launch {
            try {
                val storage = MasqueStorage(applicationContext)
                val settings = storage.loadSettings()
                val protocol = protocolOverride ?: settings.protocolVersion

                var account = storage.loadAccount()
                val scannedEndpoints = storage.loadEndpoints()
                val scannedBest = scannedEndpoints.firstOrNull()?.formattedEndpoint()
                val explicitEndpoint = endpointOverride ?: scannedBest

                VpnStateHolder.setConnecting(
                    explicitEndpoint ?: account?.endpoint ?: DEFAULT_ENDPOINT,
                    protocol
                )

                if (account == null) {
                    val regResult = MasqueRegistrar.register(explicitEndpoint)
                    account = regResult.getOrElse { err ->
                        throw IOException("MASQUE registration failed: ${err.message}", err)
                    }
                    storage.saveAccount(account)
                }

                val targetEndpoint = explicitEndpoint ?: account.endpoint.ifBlank { DEFAULT_ENDPOINT }
                val parsedEndpoint = parseEndpoint(targetEndpoint)
                val endpointIp = parsedEndpoint.host
                val endpointPort = parsedEndpoint.port
                val resolvedSni = MasqueTlsConfig.masqueSniOrDefault(settings.masqueSni)
                val privateKey = DerCertGenerator.decodePrivateKey(account.privateKeyPkcs8Base64)
                val publicKey = DerCertGenerator.decodePublicKey(account.publicKeySpkiBase64)
                val keyPair = KeyPair(publicKey, privateKey)
                val clientCert = DerCertGenerator.generateSelfSignedX509(keyPair)
                val peerPubKey = runCatching {
                    DerCertGenerator.parsePemPublicKey(account.peerPublicKeyPem)
                }.getOrNull()

                val tunOutRef = java.util.concurrent.atomic.AtomicReference<FileOutputStream?>(null)
                val tunWriteLock = Any()

                val onPacketFromTunnel: (ByteArray) -> Unit = { packet ->
                    val out = tunOutRef.get()
                    if (out != null && isValidIpPacket(packet)) {
                        try {
                            synchronized(tunWriteLock) {
                                out.write(packet)
                            }
                            VpnStateHolder.addRxBytes(packet.size.toLong())
                        } catch (_: Throwable) {
                            // TUN closing
                        }
                    }
                }

                val onTunnelDisconnected: (Throwable?) -> Unit = { err ->
                    if (!isTearingDown.get()) {
                        Log.w(TAG, "MASQUE tunnel disconnected: ${err?.message}")
                        if (err != null) {
                            VpnStateHolder.setError(err.message ?: "Tunnel disconnected")
                        }
                        disconnectAndStop(keepError = err != null)
                    }
                }

                val matchedScannedProtocol = scannedEndpoints
                    .firstOrNull { it.formattedEndpoint() == parsedEndpoint.toString() }
                    ?.protocol

                val tunnel = connectBestTunnel(
                    protocol = protocol,
                    endpointIp = endpointIp,
                    endpointPort = endpointPort,
                    sni = resolvedSni,
                    clientCert = clientCert,
                    privateKey = privateKey,
                    peerPubKey = peerPubKey,
                    onPacketReceived = onPacketFromTunnel,
                    onDisconnected = onTunnelDisconnected,
                    scannedEndpointProtocol = matchedScannedProtocol
                )
                activeTunnel = tunnel

                val pfd = establishTun(account, settings)
                    ?: throw IOException("Failed to establish Android TUN interface")
                tunInterface = pfd
                tunOutRef.set(FileOutputStream(pfd.fileDescriptor))

                val formattedEndpoint = parsedEndpoint.toString()
                val initialPing = tunnel.measurePingMs() ?: 0
                VpnStateHolder.setConnected(
                    protocol = tunnel.protocolName,
                    endpoint = formattedEndpoint,
                    initialPingMs = initialPing
                )
                updateNotification(
                    title = getString(R.string.app_name),
                    content = "${tunnel.protocolName} • $formattedEndpoint"
                )

                // Start TUN -> Tunnel packet pump
                startTunReader(pfd, tunnel, settings.mtu)

                // Only poll byte counters & tunnel RTT while UI is visible and screen is interactive.
                // When backgrounded or screen-off, suspend cleanly so CPU and mobile radio can sleep.
                val powerManager = getSystemService(PowerManager::class.java)
                pingJob = serviceScope.launch {
                    VpnStateHolder.isUiVisible.collectLatest { uiVisible ->
                        if (!uiVisible) return@collectLatest
                        var elapsedSincePingMs = PING_INTERVAL_MS
                        while (isActive && !isTearingDown.get()) {
                            if (powerManager?.isInteractive != false) {
                                VpnStateHolder.flushBytes()
                                if (elapsedSincePingMs >= PING_INTERVAL_MS) {
                                    elapsedSincePingMs = 0L
                                    val ping = runCatching { tunnel.measurePingMs() }.getOrNull()
                                    if (ping != null && ping > 0) {
                                        VpnStateHolder.updatePing(ping)
                                    }
                                }
                                delay(METRICS_INTERVAL_MS)
                                elapsedSincePingMs += METRICS_INTERVAL_MS
                            } else {
                                delay(SCREEN_OFF_POLL_MS)
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to start MASQUE VPN", t)
                VpnStateHolder.setError(t.message ?: "MASQUE connection failed")
                disconnectAndStop(keepError = true)
            }
        }
    }

    private suspend fun connectBestTunnel(
        protocol: String,
        endpointIp: String,
        endpointPort: Int,
        sni: String,
        clientCert: java.security.cert.X509Certificate,
        privateKey: java.security.PrivateKey,
        peerPubKey: java.security.PublicKey?,
        onPacketReceived: (ByteArray) -> Unit,
        onDisconnected: (Throwable?) -> Unit,
        scannedEndpointProtocol: String? = null
    ): MasqueTunnel {
        if (protocol == "HTTP/2 MASQUE") {
            return try {
                val h2 = MasqueHttp2Tunnel(
                    endpointIp = endpointIp,
                    endpointPort = endpointPort,
                    clientCertificate = clientCert,
                    clientPrivateKey = privateKey,
                    peerPublicKey = peerPubKey,
                    sni = sni,
                    protectSocket = { sock -> protect(sock) }
                )
                h2.connect(onPacketReceived, onDisconnected)
                h2
            } catch (err: Throwable) {
                if (scannedEndpointProtocol != null && scannedEndpointProtocol.contains("HTTP/3") && !scannedEndpointProtocol.contains("HTTP/2")) {
                    throw IOException("HTTP/2 MASQUE failed on HTTP/3-verified endpoint. Switch Tunnel Protocol to HTTP/3 MASQUE or Auto.", err)
                }
                throw err
            }
        }

        if (protocol == "HTTP/3 MASQUE") {
            return try {
                val h3 = MasqueHttp3Tunnel(
                    endpointIp = endpointIp,
                    endpointPort = endpointPort,
                    clientCertificate = clientCert,
                    clientPrivateKey = privateKey,
                    peerPublicKey = peerPubKey,
                    sni = sni,
                    protectDatagramSocket = { sock -> protect(sock) }
                )
                h3.connect(onPacketReceived, onDisconnected)
                h3
            } catch (err: Throwable) {
                if (scannedEndpointProtocol != null && scannedEndpointProtocol.contains("HTTP/2") && !scannedEndpointProtocol.contains("HTTP/3")) {
                    throw IOException("HTTP/3 MASQUE failed on HTTP/2-verified endpoint. Switch Tunnel Protocol to HTTP/2 MASQUE or Auto.", err)
                }
                throw err
            }
        }

        // Auto mode ("HTTP/3 & HTTP/2"): try HTTP/3 QUIC first, fall back to HTTP/2 TCP+TLS
        return try {
            val h3 = MasqueHttp3Tunnel(
                endpointIp = endpointIp,
                endpointPort = endpointPort,
                clientCertificate = clientCert,
                clientPrivateKey = privateKey,
                peerPublicKey = peerPubKey,
                sni = sni,
                protectDatagramSocket = { sock -> protect(sock) }
            )
            h3.connect(onPacketReceived, onDisconnected)
            h3
        } catch (h3Error: Throwable) {
            Log.w(TAG, "HTTP/3 MASQUE failed (${h3Error.message}), falling back to HTTP/2 MASQUE")
            val h2 = MasqueHttp2Tunnel(
                endpointIp = endpointIp,
                endpointPort = endpointPort,
                clientCertificate = clientCert,
                clientPrivateKey = privateKey,
                peerPublicKey = peerPubKey,
                sni = sni,
                protectSocket = { sock -> protect(sock) }
            )
            h2.connect(onPacketReceived, onDisconnected)
            h2
        }
    }

    private fun startTunReader(pfd: ParcelFileDescriptor, tunnel: MasqueTunnel, mtu: Int) {
        tunReaderThread = thread(start = true, isDaemon = true, name = "devcop-tun-reader") {
            val buf = ByteArray(maxOf(mtu + 128, 4096))
            val input = FileInputStream(pfd.fileDescriptor)
            try {
                while (!isTearingDown.get()) {
                    val read = input.read(buf)
                    if (read < 0) break
                    if (read > 0) {
                        tunnel.sendPacket(buf, read)
                        VpnStateHolder.addTxBytes(read.toLong())
                    }
                }
            } catch (_: Throwable) {
                // Expected when TUN fd is closed on disconnect
            }
        }
    }

    private fun establishTun(account: MasqueAccount, settings: VpnSettings): ParcelFileDescriptor? {
        if (settings.enableIPv6 && account.ipv6.isNotBlank()) {
            try {
                val builder = buildBaseTunBuilder(account, settings).apply {
                    addAddress(account.ipv6, 128)
                    addRoute("::", 0)
                    addDnsServer("2606:4700:4700::1111")
                }
                val pfd = builder.establish()
                if (pfd != null) return pfd
            } catch (t: Throwable) {
                Log.w(TAG, "IPv6 TUN setup failed, falling back to IPv4 only: ${t.message}")
            }
        }
        return buildBaseTunBuilder(account, settings).establish()
    }

    private fun buildBaseTunBuilder(account: MasqueAccount, settings: VpnSettings): Builder {
        return Builder().apply {
            setSession("Dev.Cop VPN")
            setMtu(settings.mtu)
            addAddress(account.ipv4.ifBlank { "172.16.0.2" }, 32)
            addRoute("0.0.0.0", 0)
            addDnsServer("1.1.1.1")
            addDnsServer("1.0.0.1")
            runCatching { addDisallowedApplication(packageName) }
        }
    }

    private fun isValidIpPacket(packet: ByteArray): Boolean {
        if (packet.isEmpty()) return false
        val version = (packet[0].toInt() ushr 4) and 0x0F
        return (version == 4 && packet.size >= 20) || (version == 6 && packet.size >= 40)
    }

    private fun parseEndpoint(endpoint: String): AetherEndpoint {
        AetherEndpoint.parse(endpoint)?.let { return it }
        AetherEndpoint.of(endpoint, "443")?.let { return it }
        throw IllegalArgumentException("Invalid MASQUE endpoint '$endpoint': expected canonical IPv4:port or [IPv6]:port")
    }

    private fun disconnectAndStop(keepError: Boolean = false) {
        if (!isTearingDown.compareAndSet(false, true)) return
        connectJob?.cancel()
        pingJob?.cancel()
        cleanupTunnelResources()
        if (!keepError) {
            VpnStateHolder.setDisconnected()
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupTunnelResources() {
        runCatching { activeTunnel?.close() }
        activeTunnel = null
        runCatching { tunInterface?.close() }
        tunInterface = null
        runCatching { tunReaderThread?.interrupt() }
        tunReaderThread = null
    }

    private fun startForegroundWithNotification(title: String, content: String) {
        ensureNotificationChannel()
        val notification = buildNotification(title, content)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(title: String, content: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(title, content))
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val existing = nm.getNotificationChannel(CHANNEL_ID)
        if (existing == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Dev.Cop VPN Tunnel",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active MASQUE VPN connection status"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, content: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val disconnectIntent = Intent(this, VpnForegroundService::class.java).apply {
            action = ACTION_DISCONNECT
        }
        val disconnectPending = PendingIntent.getService(
            this,
            1,
            disconnectIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openPending)
            .setOngoing(true)
            .addAction(0, getString(R.string.disconnect), disconnectPending)
            .build()
    }

    override fun onRevoke() {
        disconnectAndStop()
        super.onRevoke()
    }

    override fun onDestroy() {
        isTearingDown.set(true)
        connectJob?.cancel()
        pingJob?.cancel()
        cleanupTunnelResources()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "DevCopVpnService"
        private const val CHANNEL_ID = "devcop_vpn_channel"
        private const val NOTIFICATION_ID = 1001
        private const val DEFAULT_ENDPOINT = "162.159.198.2:443"
        private const val METRICS_INTERVAL_MS = 1_000L
        private const val PING_INTERVAL_MS = 20_000L
        private const val SCREEN_OFF_POLL_MS = 5_000L

        const val ACTION_CONNECT = "com.devcop.app.action.CONNECT"
        const val ACTION_DISCONNECT = "com.devcop.app.action.DISCONNECT"
        const val EXTRA_ENDPOINT = "extra_endpoint"
        const val EXTRA_PROTOCOL = "extra_protocol"

        fun startConnect(context: Context, endpoint: String?, protocol: String?) {
            val intent = Intent(context, VpnForegroundService::class.java).apply {
                action = ACTION_CONNECT
                if (!endpoint.isNullOrBlank()) putExtra(EXTRA_ENDPOINT, endpoint)
                if (!protocol.isNullOrBlank()) putExtra(EXTRA_PROTOCOL, protocol)
            }
            context.startForegroundService(intent)
        }

        fun stopDisconnect(context: Context) {
            val intent = Intent(context, VpnForegroundService::class.java).apply {
                action = ACTION_DISCONNECT
            }
            context.startService(intent)
        }
    }
}
