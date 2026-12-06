package com.devcop.app.masque

import android.annotation.SuppressLint
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

object DerCertGenerator {

    private const val CLIENT_ALIAS = "masque-client"

    fun generateEcP256KeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        return generator.generateKeyPair()
    }

    fun encodePrivateKeyBase64(privateKey: PrivateKey): String =
        java.util.Base64.getEncoder().encodeToString(privateKey.encoded)

    fun encodePublicKeyBase64(publicKey: PublicKey): String =
        java.util.Base64.getEncoder().encodeToString(publicKey.encoded)

    fun decodePrivateKey(pkcs8Base64: String): PrivateKey {
        val bytes = java.util.Base64.getDecoder().decode(pkcs8Base64)
        return KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(bytes))
    }

    fun decodePublicKey(spkiBase64: String): PublicKey {
        val bytes = java.util.Base64.getDecoder().decode(spkiBase64)
        return KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(bytes))
    }

    fun parsePemPublicKey(pem: String): PublicKey {
        val clean = pem
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace("\\s+".toRegex(), "")
        return decodePublicKey(clean)
    }

    /**
     * Generates a self-signed X.509 v3 certificate signed with SHA256withECDSA
     * carrying the provided ECDSA NIST P-256 keypair, matching usque's cert enrollment.
     */
    fun generateSelfSignedX509(keyPair: KeyPair, commonName: String = "DevCop MASQUE"): X509Certificate {
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 3_600_000L)
        val notAfter = Date(now + 86_400_000L * 30L)

        // OID 1.2.840.10045.4.3.2 (ecdsa-with-SHA256), no parameters per RFC 5758
        val sigAlgId = derSequence(
            derOid(byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02))
        )

        // Name: CN = commonName (OID 2.5.4.3)
        val name = derSequence(
            derSet(
                derSequence(
                    derOid(byteArrayOf(0x55, 0x04, 0x03)),
                    derUtf8String(commonName)
                )
            )
        )

        val validity = derSequence(
            derUtcTime(notBefore),
            derUtcTime(notAfter)
        )

        val versionExplicit = derTag(0xA0, derInteger(byteArrayOf(0x02)))
        val serial = derInteger(byteArrayOf(0x01))
        val spki = keyPair.public.encoded

        val tbsCertificate = derSequence(
            versionExplicit,
            serial,
            sigAlgId,
            name,
            validity,
            name,
            spki
        )

        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair.private)
        signer.update(tbsCertificate)
        val sigBytes = signer.sign()

        val bitStringPayload = ByteArray(1 + sigBytes.size)
        bitStringPayload[0] = 0x00 // unused bits
        System.arraycopy(sigBytes, 0, bitStringPayload, 1, sigBytes.size)

        val fullCertDer = derSequence(
            tbsCertificate,
            sigAlgId,
            derTag(0x03, bitStringPayload)
        )

        val factory = CertificateFactory.getInstance("X.509")
        return factory.generateCertificate(ByteArrayInputStream(fullCertDer)) as X509Certificate
    }

    fun createClientKeyManager(
        certificate: X509Certificate,
        privateKey: PrivateKey
    ): X509ExtendedKeyManager {
        val chain = arrayOf(certificate)
        return object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
                arrayOf(CLIENT_ALIAS)

            override fun chooseClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out Principal>?,
                socket: Socket?
            ): String = CLIENT_ALIAS

            override fun chooseEngineClientAlias(
                keyType: Array<out String>?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?
            ): String = CLIENT_ALIAS

            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

            override fun chooseServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                socket: Socket?
            ): String? = null

            override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
                if (alias == CLIENT_ALIAS) chain else null

            override fun getPrivateKey(alias: String?): PrivateKey? =
                if (alias == CLIENT_ALIAS) privateKey else null
        }
    }

    fun sha256Spki(certificate: X509Certificate): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded)

    private val cachedSystemTrustManager: X509TrustManager? by lazy {
        runCatching {
            val tmf = javax.net.ssl.TrustManagerFactory.getInstance(
                javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()
            )
            tmf.init(null as java.security.KeyStore?)
            tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
        }.getOrNull()
    }

    @SuppressLint("CustomX509TrustManager")
    fun createPinningTrustManager(
        expectedPeerPublicKey: PublicKey?,
        expectedSni: String = MasqueTlsConfig.DEFAULT_MASQUE_SNI
    ): X509TrustManager {
        val systemTrustManager = cachedSystemTrustManager

        val resolvedSni = MasqueTlsConfig.masqueSniOrDefault(expectedSni)

        return object : X509TrustManager {
            @SuppressLint("TrustAllX509TrustManager")
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Server presented empty certificate chain")
                }

                // 1. Accept exact pinned peer public key returned by Cloudflare /reg
                if (expectedPeerPublicKey != null) {
                    val expectedEncoded = expectedPeerPublicKey.encoded
                    val matchesPin = chain.any { it.publicKey.encoded.contentEquals(expectedEncoded) }
                    if (matchesPin) {
                        return
                    }
                }

                // 2. Accept any cert matching Aether's pinned Cloudflare MASQUE SPKI SHA-256 hashes
                val matchesSpkiPin = chain.any { cert ->
                    val spkiHash = sha256Spki(cert)
                    MasqueTlsConfig.MASQUE_SPKI_PINS_SHA256.any { pin -> pin.contentEquals(spkiHash) }
                }
                if (matchesSpkiPin) {
                    return
                }

                // 3. Otherwise require valid system CA chain AND recognized Cloudflare / active SNI SAN
                if (systemTrustManager == null) {
                    throw CertificateException("Server certificate public key does not match pinned MASQUE peer key")
                }

                systemTrustManager.checkServerTrusted(chain, authType)

                val leaf = chain[0]
                leaf.checkValidity()
                val dnsNames = leaf.subjectAlternativeNames
                    ?.mapNotNull { entry ->
                        if (entry.size >= 2 && (entry[0] as? Int) == 2) {
                            (entry[1] as? String)?.lowercase(Locale.US)
                        } else null
                    }
                    .orEmpty()

                val isAllowedSan = dnsNames.any { san ->
                    matchesDnsSan(san, resolvedSni) ||
                        matchesDnsSan(san, "www.cloudflare.com") ||
                        matchesDnsSan(san, "cloudflare.com") ||
                        matchesDnsSan(san, "consumer-masque.cloudflareclient.com") ||
                        matchesDnsSan(san, "masque.cloudflareclient.com") ||
                        matchesDnsSan(san, "cloudflareaccess.com")
                }

                if (!isAllowedSan) {
                    throw CertificateException(
                        "Server certificate SAN $dnsNames is not valid for $resolvedSni or Cloudflare MASQUE"
                    )
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> =
                systemTrustManager?.acceptedIssuers ?: emptyArray()
        }
    }

    private fun matchesDnsSan(pattern: String, hostname: String): Boolean {
        val p = pattern.lowercase(Locale.US)
        val h = hostname.lowercase(Locale.US)
        if (p == h) return true
        if (p.startsWith("*.")) {
            val suffix = p.removePrefix("*") // ".domain.tld"
            if (h.endsWith(suffix) && h.length > suffix.length) {
                val prefix = h.removeSuffix(suffix)
                return '.' !in prefix
            }
        }
        return false
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        val len = content.size
        when {
            len < 128 -> out.write(len)
            len < 256 -> {
                out.write(0x81)
                out.write(len)
            }
            len < 65536 -> {
                out.write(0x82)
                out.write(len ushr 8)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write((len ushr 16) and 0xFF)
                out.write((len ushr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun derSequence(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (item in items) out.write(item)
        return derTag(0x30, out.toByteArray())
    }

    private fun derSet(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        for (item in items) out.write(item)
        return derTag(0x31, out.toByteArray())
    }

    private fun derOid(encodedOidBytes: ByteArray): ByteArray = derTag(0x06, encodedOidBytes)

    private fun derInteger(bytes: ByteArray): ByteArray = derTag(0x02, bytes)

    private fun derUtf8String(text: String): ByteArray =
        derTag(0x0C, text.toByteArray(StandardCharsets.UTF_8))

    private fun derUtcTime(date: Date): ByteArray {
        val sdf = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTag(0x17, sdf.format(date).toByteArray(StandardCharsets.US_ASCII))
    }
}
