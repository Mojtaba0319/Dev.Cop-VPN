package com.devcop.app.masque

import com.devcop.app.data.ScannedEndpoint
import com.devcop.app.service.VpnStateHolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ProtocolConflictResolverTest {

    private fun endpoint(protocol: String) = ScannedEndpoint(
        ipAddress = "162.159.198.2",
        port = 443,
        pingMs = 45,
        packetLoss = 0.0,
        speedMbps = 95.0,
        isOptimal = true,
        protocol = protocol
    )

    @Test
    fun `detects conflict when tunnel is HTTP3 and endpoint is HTTP2`() {
        val conflict = ProtocolConflictResolver.detect(
            tunnelProtocol = "HTTP/3 MASQUE",
            endpoint = endpoint("HTTP/2")
        )
        assertNotNull(conflict)
        assertEquals("HTTP/3 MASQUE", conflict?.selectedTunnelProtocol)
        assertEquals("HTTP/2", conflict?.endpointProtocol)
        assertEquals("HTTP/2 MASQUE", conflict?.recommendedTunnelProtocol)
    }

    @Test
    fun `detects conflict when tunnel is HTTP2 and endpoint is HTTP3`() {
        val conflict = ProtocolConflictResolver.detect(
            tunnelProtocol = "HTTP/2 MASQUE",
            endpoint = endpoint("HTTP/3")
        )
        assertNotNull(conflict)
        assertEquals("HTTP/2 MASQUE", conflict?.selectedTunnelProtocol)
        assertEquals("HTTP/3", conflict?.endpointProtocol)
        assertEquals("HTTP/3 MASQUE", conflict?.recommendedTunnelProtocol)
    }

    @Test
    fun `returns null when tunnel is Auto or matches endpoint protocol`() {
        assertNull(ProtocolConflictResolver.detect("HTTP/3 & HTTP/2", endpoint("HTTP/2")))
        assertNull(ProtocolConflictResolver.detect("HTTP/3 & HTTP/2", endpoint("HTTP/3")))
        assertNull(ProtocolConflictResolver.detect("HTTP/2 MASQUE", endpoint("HTTP/2")))
        assertNull(ProtocolConflictResolver.detect("HTTP/3 MASQUE", endpoint("HTTP/3")))
        assertNull(ProtocolConflictResolver.detect("HTTP/3 MASQUE", endpoint("HTTP/3 & HTTP/2")))
        assertNull(ProtocolConflictResolver.detect("HTTP/3 MASQUE", null))
    }

    @Test
    fun `state holder accumulates per packet and publishes on flushBytes`() {
        VpnStateHolder.setConnected("HTTP/2 MASQUE", "162.159.198.2:443", 42)
        VpnStateHolder.addRxBytes(150L)
        VpnStateHolder.addRxBytes(250L)
        VpnStateHolder.addTxBytes(100L)

        // Not yet flushed to runtime StateFlow until 1s tick flushBytes()
        assertEquals(0L, VpnStateHolder.runtime.value.rxBytes)
        assertEquals(0L, VpnStateHolder.runtime.value.txBytes)

        VpnStateHolder.flushBytes()
        assertEquals(400L, VpnStateHolder.runtime.value.rxBytes)
        assertEquals(100L, VpnStateHolder.runtime.value.txBytes)

        VpnStateHolder.addRxBytes(100L)
        VpnStateHolder.setUiVisible(false)
        assertEquals(400L, VpnStateHolder.runtime.value.rxBytes)
        VpnStateHolder.setUiVisible(true)
        assertEquals(500L, VpnStateHolder.runtime.value.rxBytes)

        VpnStateHolder.setUiVisible(false)
        VpnStateHolder.setDisconnected()
    }
}
