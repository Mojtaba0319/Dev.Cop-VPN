package com.devcop.app.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.devcop.app.data.MasqueAccount
import com.devcop.app.data.MasqueKey
import com.devcop.app.data.MasqueStorage
import com.devcop.app.data.ScannedEndpoint
import com.devcop.app.data.VpnSettings
import com.devcop.app.masque.AetherEndpoint
import com.devcop.app.masque.IpScan
import com.devcop.app.masque.MasqueEndpointScanner
import com.devcop.app.masque.MasqueRegistrar
import com.devcop.app.masque.ProtocolConflict
import com.devcop.app.masque.ProtocolConflictResolver
import com.devcop.app.masque.ScanMode
import com.devcop.app.service.VpnConnectionState
import com.devcop.app.service.VpnForegroundService
import com.devcop.app.service.VpnStateHolder
import com.devcop.app.telegram.TelegramManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class TrafficStats(
    val downloadMB: Double,
    val uploadMB: Double
)

class VpnViewModel(application: Application) : AndroidViewModel(application) {

    private val storage = MasqueStorage(application.applicationContext)

    val connectionState: StateFlow<VpnConnectionState> = VpnStateHolder.runtime
        .map { it.state }
        .stateIn(viewModelScope, SharingStarted.Eagerly, VpnStateHolder.runtime.value.state)

    val isConnected: StateFlow<Boolean> = VpnStateHolder.runtime
        .map { it.state == VpnConnectionState.CONNECTED }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val isConnecting: StateFlow<Boolean> = VpnStateHolder.runtime
        .map { it.state == VpnConnectionState.CONNECTING }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val trafficStats: StateFlow<TrafficStats> = VpnStateHolder.runtime
        .map { rt ->
            TrafficStats(
                downloadMB = rt.rxBytes / (1024.0 * 1024.0),
                uploadMB = rt.txBytes / (1024.0 * 1024.0)
            )
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, TrafficStats(0.0, 0.0))

    val currentPing: StateFlow<Int> = VpnStateHolder.runtime
        .map { it.pingMs }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    val activeProtocolUsed: StateFlow<String> = VpnStateHolder.runtime
        .map { it.activeProtocol }
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    private val _connectionTime = MutableStateFlow("00:00:00")
    val connectionTime: StateFlow<String> = _connectionTime.asStateFlow()

    private val _statusError = MutableStateFlow<String?>(null)
    val statusError: StateFlow<String?> = _statusError.asStateFlow()

    private val _currentKey = MutableStateFlow(loadKeyFromStorage())
    val currentKey: StateFlow<MasqueKey> = _currentKey.asStateFlow()

    private val _isGeneratingKey = MutableStateFlow(false)
    val isGeneratingKey: StateFlow<Boolean> = _isGeneratingKey.asStateFlow()

    private val _keyGenError = MutableStateFlow<String?>(null)
    val keyGenError: StateFlow<String?> = _keyGenError.asStateFlow()

    private val _scannedEndpoints = MutableStateFlow(storage.loadEndpoints())
    val scannedEndpoints: StateFlow<List<ScannedEndpoint>> = _scannedEndpoints.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _scanProgress = MutableStateFlow<MasqueEndpointScanner.ScanProgress?>(null)
    val scanProgress: StateFlow<MasqueEndpointScanner.ScanProgress?> = _scanProgress.asStateFlow()

    private val _scanError = MutableStateFlow<String?>(null)
    val scanError: StateFlow<String?> = _scanError.asStateFlow()

    private val _scanLog = MutableStateFlow<List<String>>(emptyList())
    val scanLog: StateFlow<List<String>> = _scanLog.asStateFlow()
    private var scanJob: Job? = null

    private val _settings = MutableStateFlow(storage.loadSettings())
    val settings: StateFlow<VpnSettings> = _settings.asStateFlow()

    val protocolConflict: StateFlow<ProtocolConflict?> = combine(
        _settings,
        _currentKey,
        _scannedEndpoints
    ) { currentSettings, key, endpoints ->
        val selectedEp = endpoints.firstOrNull { it.formattedEndpoint() == key.endpoint }
        ProtocolConflictResolver.detect(currentSettings.protocolVersion, selectedEp)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    init {
        viewModelScope.launch {
            VpnStateHolder.runtime.collect { rt ->
                if (rt.state == VpnConnectionState.ERROR && !rt.errorMessage.isNullOrBlank()) {
                    _statusError.value = rt.errorMessage
                } else if (rt.state == VpnConnectionState.CONNECTING || rt.state == VpnConnectionState.CONNECTED) {
                    _statusError.value = null
                }
                if (rt.state == VpnConnectionState.CONNECTED) {
                    // Refresh displayed key in case service auto-enrolled an account on first connect
                    _currentKey.value = loadKeyFromStorage()
                }
            }
        }

        // Run the visible duration clock only during an active connection; collectLatest
        // cancels the timer immediately when the VPN disconnects.
        viewModelScope.launch {
            VpnStateHolder.runtime
                .map { runtime ->
                    runtime.connectedSinceMs.takeIf { runtime.state == VpnConnectionState.CONNECTED } ?: 0L
                }
                .distinctUntilChanged()
                .collectLatest { connectedSinceMs ->
                    if (connectedSinceMs <= 0L) {
                        _connectionTime.value = "00:00:00"
                    } else {
                        while (true) {
                            val elapsedSec = ((System.currentTimeMillis() - connectedSinceMs) / 1000L)
                                .coerceAtLeast(0L)
                            val hrs = elapsedSec / 3600L
                            val mins = (elapsedSec % 3600L) / 60L
                            val secs = elapsedSec % 60L
                            _connectionTime.value = String.format("%02d:%02d:%02d", hrs, mins, secs)
                            delay(1000L)
                        }
                    }
                }
        }
    }

    private fun loadKeyFromStorage(): MasqueKey {
        val acct = storage.loadAccount()
        return if (acct != null) {
            acct.toMasqueKey()
        } else {
            MasqueKey(
                id = "",
                publicKey = "",
                privateKey = "",
                endpoint = storage.loadEndpoints().firstOrNull()?.formattedEndpoint() ?: "162.159.198.2:443",
                createdAt = ""
            )
        }
    }

    private fun MasqueAccount.toMasqueKey(): MasqueKey = MasqueKey(
        id = deviceId,
        publicKey = publicKeySpkiBase64,
        privateKey = "ECDSA P-256 (PKCS#8 • ${privateKeyPkcs8Base64.take(12)}...)",
        endpoint = endpoint,
        createdAt = createdAt,
        ipv4 = ipv4,
        ipv6 = ipv6
    )

    fun startVpnConnection(protocolOverride: String? = null) {
        _statusError.value = null
        val endpoint = _currentKey.value.endpoint.ifBlank { "162.159.198.2:443" }
        VpnForegroundService.startConnect(
            context = getApplication(),
            endpoint = endpoint,
            protocol = protocolOverride ?: _settings.value.protocolVersion
        )
    }

    fun stopVpnConnection() {
        VpnForegroundService.stopDisconnect(getApplication())
    }

    fun setStatusError(message: String) {
        _statusError.value = message
    }

    fun clearStatusError() {
        _statusError.value = null
    }

    fun generateNewKey() {
        if (_isGeneratingKey.value) return
        viewModelScope.launch {
            _isGeneratingKey.value = true
            _keyGenError.value = null
            val scannedBest = _scannedEndpoints.value.firstOrNull()?.formattedEndpoint()
            val result = MasqueRegistrar.register(defaultEndpoint = scannedBest)
            result.onSuccess { account ->
                storage.saveAccount(account)
                _currentKey.value = account.toMasqueKey()
            }.onFailure { err ->
                _keyGenError.value = err.message ?: "Failed to register MASQUE keys"
            }
            _isGeneratingKey.value = false
        }
    }

    fun startScanning() {
        if (_isScanning.value) return
        scanJob = viewModelScope.launch {
            _isScanning.value = true
            _scanError.value = null
            _scanProgress.value = null
            _scanLog.value = emptyList()
            val currentSettings = _settings.value
            val preferredPeer = AetherEndpoint.of(currentSettings.scanAddress, currentSettings.scanPort)?.toString()
            appendScanLog("Starting Aether MASQUE scan: ${currentSettings.scanMode}, ${currentSettings.scanIpVersion}, ${currentSettings.scanTransport}, ${preferredPeer ?: "no preferred peer"}")
            try {
                val results = MasqueEndpointScanner.scan(
                    protocolVersion = currentSettings.scanTransport,
                    scanMode = ScanMode.parse(currentSettings.scanMode),
                    ipScan = IpScan.parse(currentSettings.scanIpVersion),
                    sni = currentSettings.masqueSni,
                    team = currentSettings.zeroTrustScan,
                    account = storage.loadAccount(),
                    preferredPeer = preferredPeer,
                    onProgress = { progress ->
                        _scanProgress.value = progress
                        if (progress.probed % 32 == 0) {
                            appendScanLog("[*] probed ${progress.probed}/${progress.total}; found=${progress.found}")
                        }
                    },
                    onCandidateResult = { peer, result ->
                        result?.let { appendScanLog("[+] candidate ok $peer rtt=${it.pingMs}ms") }
                    }
                )
                if (results.isEmpty()) {
                    _scanError.value = "No verified MASQUE endpoints found. Check network connectivity or scan mode."
                    appendScanLog("[-] scan completed: no verified endpoints")
                } else {
                    _scannedEndpoints.value = results
                    storage.saveEndpoints(results)
                    val best = results.first()
                    selectEndpoint(best)
                    appendScanLog("[+] selected best endpoint ${best.formattedEndpoint()} (${best.pingMs}ms)")
                }
            } catch (cancelled: CancellationException) {
                appendScanLog("[!] scan cancelled")
                throw cancelled
            } catch (t: Throwable) {
                _scanError.value = t.message ?: "Endpoint scan failed"
                appendScanLog("[-] scan failed: ${t.message ?: "Endpoint scan failed"}")
            } finally {
                _isScanning.value = false
                scanJob = null
            }
        }
    }

    fun cancelScanning() {
        scanJob?.cancel()
    }

    private val scanLogLock = Any()
    private fun appendScanLog(line: String) {
        synchronized(scanLogLock) { _scanLog.value = (_scanLog.value + line).takeLast(250) }
    }

    fun selectEndpoint(endpoint: ScannedEndpoint) {
        val formatted = AetherEndpoint.of(endpoint.ipAddress, endpoint.port.toString())?.toString()
            ?: endpoint.formattedEndpoint()
        _currentKey.value = _currentKey.value.copy(endpoint = formatted)
        storage.loadAccount()?.let { acct ->
            storage.saveAccount(acct.copy(endpoint = formatted))
        }
    }

    fun updateSettings(newSettings: VpnSettings) {
        _settings.value = newSettings
        storage.saveSettings(newSettings)
    }

    fun sendTestTelegramMessage(onResult: (Boolean, String?) -> Unit) {
        viewModelScope.launch {
            try {
                val currentSettings = _settings.value
                val telegramManager = TelegramManager(getApplication())
                
                if (!telegramManager.isConfigured(currentSettings)) {
                    onResult(false, "Telegram not configured")
                    return@launch
                }
                
                val testMessage = "🧪 Test message from Zarare VPN VIP\nTime: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())}"
                val result = telegramManager.sendTestMessage(currentSettings, testMessage)
                
                if (result.isSuccess) {
                    onResult(true, null)
                } else {
                    onResult(false, result.exceptionOrNull()?.message ?: "Unknown error")
                }
            } catch (e: Exception) {
                onResult(false, e.message ?: "Failed to send test message")
            }
        }
    }
}
