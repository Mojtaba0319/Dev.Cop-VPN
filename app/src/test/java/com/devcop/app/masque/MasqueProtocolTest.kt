package com.devcop.app.masque

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.security.cert.CertificateException

class MasqueProtocolTest {

    @Test
    fun quicVarintRoundTripAllWidths() {
        val values = listOf(0L, 1L, 63L, 64L, 15293L, 16383L, 16384L, 494878333L, 1073741823L, 1073741824L, 151288809941952652L)
        for (v in values) {
            val encoded = QuicVarint.encode(v)
            val parsed = QuicVarint.parse(encoded, 0, encoded.size)
            assertNotNull("Failed parsing $v", parsed)
            assertEquals(v, parsed!!.value)
            assertEquals(encoded.size, parsed.bytesRead)
            assertEquals(v, QuicVarint.read(ByteArrayInputStream(encoded)))
        }
    }

    @Test
    fun derCertGeneratorProducesValidSelfSignedX509AndPinning() {
        val kp1 = DerCertGenerator.generateEcP256KeyPair()
        val kp2 = DerCertGenerator.generateEcP256KeyPair()
        val cert = DerCertGenerator.generateSelfSignedX509(kp1)

        cert.verify(kp1.public)
        assertArrayEquals(kp1.public.encoded, cert.publicKey.encoded)

        val decodedPriv = DerCertGenerator.decodePrivateKey(DerCertGenerator.encodePrivateKeyBase64(kp1.private))
        val decodedPub = DerCertGenerator.decodePublicKey(DerCertGenerator.encodePublicKeyBase64(kp1.public))
        assertArrayEquals(kp1.private.encoded, decodedPriv.encoded)
        assertArrayEquals(kp1.public.encoded, decodedPub.encoded)

        // Pinning succeeds with matching key
        val pinningTm = DerCertGenerator.createPinningTrustManager(kp1.public)
        pinningTm.checkServerTrusted(arrayOf(cert), "EC")

        // Pinning fails with mismatched key
        val badTm = DerCertGenerator.createPinningTrustManager(kp2.public)
        var failed = false
        try {
            badTm.checkServerTrusted(arrayOf(cert), "EC")
        } catch (_: CertificateException) {
            failed = true
        }
        assertTrue("Pinning trust manager must reject mismatched public key", failed)
    }

    @Test
    fun ipv4ValidatorDecrementsTtlAndUpdatesChecksum() {
        val pkt = ByteArray(20)
        pkt[0] = 0x45.toByte() // IPv4, IHL=5 (20 bytes)
        pkt[3] = 20.toByte()
        pkt[8] = 64.toByte()   // TTL=64
        pkt[9] = 17.toByte()   // UDP
        pkt[12] = 172.toByte(); pkt[13] = 16; pkt[14] = 0; pkt[15] = 2
        pkt[16] = 1; pkt[17] = 1; pkt[18] = 1; pkt[19] = 1
        val initialSum = IpPacketValidator.computeIpv4Checksum(pkt, 20)
        pkt[10] = (initialSum ushr 8).toByte()
        pkt[11] = (initialSum and 0xFF).toByte()

        assertTrue(IpPacketValidator.prepareOutgoingPacket(pkt, 20))
        assertEquals(63, pkt[8].toInt() and 0xFF)
        assertEquals(0, IpPacketValidator.computeIpv4Checksum(pkt, 20))

        // TTL <= 1 should be dropped
        pkt[8] = 1
        assertFalse(IpPacketValidator.prepareOutgoingPacket(pkt, 20))
    }

    @Test
    fun ipv4ValidatorSupportsOffsetPrefixAndCapsuleSliceStripsContextZero() {
        val prefix = byteArrayOf(0x01, 0x00) // QSID=1, ContextId=0
        val pkt = ByteArray(20)
        pkt[0] = 0x45.toByte()
        pkt[3] = 20.toByte()
        pkt[8] = 64.toByte()
        pkt[9] = 17.toByte()
        pkt[12] = 172.toByte(); pkt[13] = 16; pkt[14] = 0; pkt[15] = 2
        pkt[16] = 1; pkt[17] = 1; pkt[18] = 1; pkt[19] = 1
        val initialSum = IpPacketValidator.computeIpv4Checksum(pkt, 20)
        pkt[10] = (initialSum ushr 8).toByte()
        pkt[11] = (initialSum and 0xFF).toByte()

        val framed = ByteArray(prefix.size + pkt.size)
        System.arraycopy(prefix, 0, framed, 0, prefix.size)
        System.arraycopy(pkt, 0, framed, prefix.size, pkt.size)

        assertTrue(IpPacketValidator.prepareOutgoingPacket(framed, prefix.size, pkt.size))
        assertEquals(63, framed[prefix.size + 8].toInt() and 0xFF)
        assertEquals(0, IpPacketValidator.computeIpv4Checksum(framed, 20, prefix.size))

        // stripDatagramContextSlice should strip context 0x00 starting at offset 1 (1 + 20 bytes)
        val extracted = HpackSupport.stripDatagramContextSlice(framed, 1, 1 + pkt.size)
        assertNotNull(extracted)
        assertEquals(pkt.size, extracted!!.size)
        assertEquals(63, extracted[8].toInt() and 0xFF)
    }
}
