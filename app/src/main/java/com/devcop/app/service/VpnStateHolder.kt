package com.devcop.app.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

enum class VpnConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR
}

data class VpnRuntimeState(
    val state: VpnConnectionState = VpnConnectionState.DISCONNECTED,
    val connectedSinceMs: Long = 0L,
    val rxBytes: Long = 0L,
    val txBytes: Long = 0L,
    val pingMs: Int = 0,
    val activeProtocol: String = "",
    val activeEndpoint: String = "",
    val errorMessage: String? = null
)

object VpnStateHolder {

    private val _runtime = MutableStateFlow(VpnRuntimeState())
    val runtime: StateFlow<VpnRuntimeState> = _runtime.asStateFlow()

    private val _isUiVisible = MutableStateFlow(false)
    val isUiVisible: StateFlow<Boolean> = _isUiVisible.asStateFlow()

    private val rxCounter = AtomicLong(0L)
    private val txCounter = AtomicLong(0L)

    fun setUiVisible(visible: Boolean) {
        _isUiVisible.value = visible
        if (visible) {
            flushBytes()
        }
    }

    fun setConnecting(endpoint: String, protocol: String) {
        rxCounter.set(0L)
        txCounter.set(0L)
        _runtime.value = VpnRuntimeState(
            state = VpnConnectionState.CONNECTING,
            activeEndpoint = endpoint,
            activeProtocol = protocol
        )
    }

    fun setConnected(protocol: String, endpoint: String, initialPingMs: Int = 0) {
        rxCounter.set(0L)
        txCounter.set(0L)
        _runtime.value = VpnRuntimeState(
            state = VpnConnectionState.CONNECTED,
            connectedSinceMs = System.currentTimeMillis(),
            rxBytes = 0L,
            txBytes = 0L,
            pingMs = initialPingMs,
            activeProtocol = protocol,
            activeEndpoint = endpoint
        )
    }

    fun setError(message: String) {
        _runtime.value = VpnRuntimeState(
            state = VpnConnectionState.ERROR,
            errorMessage = message
        )
    }

    fun setDisconnected() {
        rxCounter.set(0L)
        txCounter.set(0L)
        _runtime.value = VpnRuntimeState(state = VpnConnectionState.DISCONNECTED)
    }

    fun addRxBytes(bytes: Long) {
        rxCounter.addAndGet(bytes)
    }

    fun addTxBytes(bytes: Long) {
        txCounter.addAndGet(bytes)
    }

    fun flushBytes() {
        val rx = rxCounter.get()
        val tx = txCounter.get()
        _runtime.update { current ->
            if (current.rxBytes == rx && current.txBytes == tx) current
            else current.copy(rxBytes = rx, txBytes = tx)
        }
    }

    fun updatePing(pingMs: Int) {
        if (pingMs > 0) {
            _runtime.update { it.copy(pingMs = pingMs) }
        }
    }
}
