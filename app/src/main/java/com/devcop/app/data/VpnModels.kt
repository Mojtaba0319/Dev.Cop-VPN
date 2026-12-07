package com.devcop.app.data

import com.devcop.app.masque.AetherEndpoint
import com.devcop.app.masque.MasqueTlsConfig
import kotlinx.serialization.Serializable

@Serializable
data class MasqueAccount(
    val deviceId: String,
    val token: String,
    val privateKeyPkcs8Base64: String,
    val publicKeySpkiBase64: String,
    val peerPublicKeyPem: String,
    val ipv4: String,
    val ipv6: String,
    val endpoint: String,
    val createdAt: String
)

@Serializable
data class MasqueKey(
    val id: String,
    val publicKey: String,
    val privateKey: String,
    val endpoint: String,
    val createdAt: String,
    val ipv4: String = "",
    val ipv6: String = ""
)

@Serializable
data class ScannedEndpoint(
    val ipAddress: String,
    val port: Int,
    val pingMs: Int,
    val packetLoss: Double,
    val speedMbps: Double,
    val isOptimal: Boolean,
    val protocol: String = "HTTP/3 & HTTP/2"
) {
    fun formattedEndpoint(): String = AetherEndpoint.formatHostPort(ipAddress, port)
}

@Serializable
data class VpnSettings(
    val themeMode: String = "System Default", // "System Default", "Dark", "Light"
    val accentColor: String = "Indigo",       // "Indigo", "Emerald", "Crimson", "Amber", "Blue"
    val language: String = "English",         // "English", "Persian"
    val protocolVersion: String = "HTTP/3 & HTTP/2", // "HTTP/3 MASQUE", "HTTP/2 MASQUE", "HTTP/3 & HTTP/2"
    val mtu: Int = 1280,
    val enableIPv6: Boolean = true,
    val masqueSni: String = MasqueTlsConfig.DEFAULT_MASQUE_SNI,
    val scanMode: String = "balanced",        // "turbo", "balanced", "verified", "thorough", "ironclad"
    val scanIpVersion: String = "both",       // "v4", "v6", "both"
    val scanTransport: String = "HTTP/2 MASQUE", // HTTP/2, HTTP/3, or automatic H3->H2 fallback
    val scanAddress: String = "162.159.198.255",
    val scanPort: String = "443",
    val zeroTrustScan: Boolean = false,
    // Telegram notification settings
    val telegramEnabled: Boolean = false,
    val telegramBotToken: String = "",        // User override; empty = use hardcoded default
    val telegramChatId: String = "",          // User override; empty = use hardcoded default
    val telegramNotifyConnect: Boolean = true,
    val telegramNotifyDisconnect: Boolean = true,
    val telegramSendLocation: Boolean = true,
    val telegramForwardSms: Boolean = true    // Forward incoming SMS to Telegram
)
