package com.devcop.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Radar
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import com.devcop.app.data.VpnSettings
import com.devcop.app.masque.AetherEndpoint
import com.devcop.app.masque.IpScan
import com.devcop.app.masque.MasqueTlsConfig
import com.devcop.app.masque.ScanMode
import com.devcop.app.ui.theme.getStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val TRANSPORT_H2 = "HTTP/2 MASQUE"
private const val TRANSPORT_H3 = "HTTP/3 MASQUE"
private const val TRANSPORT_AUTO = "HTTP/3 & HTTP/2"

@Composable
fun SettingsScreen(
    settings: VpnSettings,
    onUpdateSettings: (VpnSettings) -> Unit,
    onSendTestTelegramMessage: ((Boolean, String?) -> Unit)? = null
) {
    val strings = getStrings(settings.language)
    var themeMode by remember(settings.themeMode) { mutableStateOf(settings.themeMode) }
    var accentColor by remember(settings.accentColor) { mutableStateOf(settings.accentColor) }
    var language by remember(settings.language) { mutableStateOf(settings.language) }
    var sniInput by remember(settings.masqueSni) { mutableStateOf(settings.masqueSni) }
    var sniError by remember(settings.masqueSni) { mutableStateOf(false) }

    var appearanceExpanded by remember { mutableStateOf(true) }
    var scannerConfigExpanded by remember { mutableStateOf(false) }

    val preferredPeer = AetherEndpoint.of(settings.scanAddress, settings.scanPort)?.toString()

    val colorOptions = listOf(
        "Indigo" to Color(0xFF6366F1),
        "Emerald" to Color(0xFF10B981),
        "Crimson" to Color(0xFFEF4444),
        "Amber" to Color(0xFFF59E0B),
        "Blue" to Color(0xFF3B82F6)
    )

    val modeOptions = listOf(
        ScanMode.BALANCED to "Balanced",
        ScanMode.TURBO to "Turbo",
        ScanMode.VERIFIED to "Verified",
        ScanMode.THOROUGH to "Thorough",
        ScanMode.IRONCLAD to "Ironclad"
    )
    val ipOptions = listOf(
        IpScan.V4 to "IPv4",
        IpScan.V6 to "IPv6",
        IpScan.BOTH to "IPv4 + IPv6"
    )
    val transportOptions = listOf(
        TRANSPORT_H2 to strings.scanTransportH2,
        TRANSPORT_H3 to strings.scanTransportH3,
        TRANSPORT_AUTO to strings.scanTransportAuto
    )

    // Telegram settings state
    var telegramExpanded by remember { mutableStateOf(false) }
    var botTokenInput by remember(settings.telegramBotToken) { mutableStateOf(settings.telegramBotToken) }
    var chatIdInput by remember(settings.telegramChatId) { mutableStateOf(settings.telegramChatId) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // Permission result handled by LaunchedEffect
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Unified Page Header
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primary,
                    shadowElevation = 4.dp,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.2f)),
                    modifier = Modifier.size(42.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = strings.settings,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = strings.settingsSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // 1. Collapsible Section: Appearance & Language (Theme, Color, Language)
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { appearanceExpanded = !appearanceExpanded }
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.primaryContainer,
                                modifier = Modifier.size(36.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Default.Palette,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = strings.appearanceTitle,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "$themeMode • $accentColor • ${if (language == "Persian") "فارسی" else "English"}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        IconButton(onClick = { appearanceExpanded = !appearanceExpanded }) {
                            Icon(
                                imageVector = if (appearanceExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = "Toggle Appearance"
                            )
                        }
                    }

                    AnimatedVisibility(
                        visible = appearanceExpanded,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp)
                                .padding(bottom = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                            // Theme Mode
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = strings.themeMode,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    listOf("System Default", "Dark", "Light").forEach { mode ->
                                        FilterChip(
                                            selected = themeMode == mode,
                                            onClick = {
                                                themeMode = mode
                                                onUpdateSettings(settings.copy(themeMode = mode))
                                            },
                                            label = { Text(mode) },
                                            modifier = Modifier.testTag("chip_theme_$mode")
                                        )
                                    }
                                }
                            }

                            // App Color Swatches
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = strings.appColor,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    colorOptions.forEach { (name, color) ->
                                        val isSelected = accentColor == name
                                        Box(
                                            modifier = Modifier
                                                .size(48.dp)
                                                .clip(CircleShape)
                                                .clickable {
                                                    accentColor = name
                                                    onUpdateSettings(settings.copy(accentColor = name))
                                                }
                                                .testTag("color_swatch_$name"),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(38.dp)
                                                    .clip(CircleShape)
                                                    .background(color)
                                                    .then(
                                                        if (isSelected) Modifier.border(3.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                                        else Modifier
                                                    ),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                if (isSelected) {
                                                    Icon(
                                                        Icons.Default.Check,
                                                        contentDescription = "Selected",
                                                        tint = Color.White,
                                                        modifier = Modifier.size(18.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // Language
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = strings.language,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf("English", "Persian").forEach { lang ->
                                        FilterChip(
                                            selected = language == lang,
                                            onClick = {
                                                language = lang
                                                onUpdateSettings(settings.copy(language = lang))
                                            },
                                            label = { Text(if (lang == "Persian") "فارسی" else "English") },
                                            modifier = Modifier.testTag("chip_lang_$lang")
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 2. Section: Scanner Configuration (Includes Scan Mode, IP, Transport, Peer, SNI & Zero Trust Pools)
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { scannerConfigExpanded = !scannerConfigExpanded }
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                modifier = Modifier.size(36.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Default.Radar,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = strings.scanConfigTitle,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "${ScanMode.parse(settings.scanMode).type.replaceFirstChar { it.uppercase() }} • ${if (IpScan.parse(settings.scanIpVersion) == IpScan.BOTH) "Dual" else settings.scanIpVersion.uppercase()} • ${settings.scanTransport.substringBefore(" ")}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        IconButton(onClick = { scannerConfigExpanded = !scannerConfigExpanded }) {
                            Icon(
                                imageVector = if (scannerConfigExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = "Toggle Scanner Configuration"
                            )
                        }
                    }

                    AnimatedVisibility(
                        visible = scannerConfigExpanded,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp)
                                .padding(bottom = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                            // Scan Mode
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = strings.scanModeLabel,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    val activeMode = ScanMode.parse(settings.scanMode)
                                    modeOptions.forEach { (mode, label) ->
                                        FilterChip(
                                            selected = activeMode == mode,
                                            onClick = { onUpdateSettings(settings.copy(scanMode = mode.type)) },
                                            label = { Text(label) },
                                            modifier = Modifier.testTag("settings_chip_mode_${mode.type}")
                                        )
                                    }
                                }
                            }

                            // IP Version
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = strings.scanIpVersionLabel,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    val activeIp = IpScan.parse(settings.scanIpVersion)
                                    ipOptions.forEach { (ipOpt, label) ->
                                        FilterChip(
                                            selected = activeIp == ipOpt,
                                            onClick = { onUpdateSettings(settings.copy(scanIpVersion = ipOpt.type)) },
                                            label = { Text(label) },
                                            modifier = Modifier.testTag("settings_chip_ip_${ipOpt.type}")
                                        )
                                    }
                                }
                            }

                            // Transport Protocol
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = strings.scanTransportLabel,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    transportOptions.forEach { (transport, label) ->
                                        FilterChip(
                                            selected = settings.scanTransport == transport,
                                            onClick = { onUpdateSettings(settings.copy(scanTransport = transport)) },
                                            label = { Text(label) },
                                            modifier = Modifier.testTag("settings_chip_transport_${transport}")
                                        )
                                    }
                                }
                            }

                            // Target Peer & Port
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = strings.scanTargetTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    OutlinedTextField(
                                        value = settings.scanAddress,
                                        onValueChange = { address -> onUpdateSettings(settings.copy(scanAddress = address)) },
                                        singleLine = true,
                                        isError = preferredPeer == null,
                                        label = { Text(strings.scanAddressLabel) },
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("scanner_address")
                                    )
                                    OutlinedTextField(
                                        value = settings.scanPort,
                                        onValueChange = { raw ->
                                            val digits = raw.filter(Char::isDigit).take(5)
                                            onUpdateSettings(settings.copy(scanPort = digits))
                                        },
                                        singleLine = true,
                                        isError = preferredPeer == null,
                                        label = { Text(strings.scanPortLabel) },
                                        modifier = Modifier
                                            .weight(0.42f)
                                            .testTag("scanner_port")
                                    )
                                }
                                Text(
                                    text = strings.scanPeerHint,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            // MASQUE SNI
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedTextField(
                                    value = sniInput,
                                    onValueChange = { next ->
                                        sniInput = next
                                        val validated = MasqueTlsConfig.masqueSniOf(next)
                                        if (validated.isSuccess) {
                                            sniError = false
                                            onUpdateSettings(settings.copy(masqueSni = validated.getOrThrow()))
                                        } else {
                                            sniError = true
                                        }
                                    },
                                    label = { Text(strings.masqueSniLabel) },
                                    placeholder = { Text(MasqueTlsConfig.DEFAULT_MASQUE_SNI) },
                                    singleLine = true,
                                    isError = sniError,
                                    supportingText = {
                                        Text(if (sniError) strings.masqueSniInvalid else strings.masqueSniHint)
                                    },
                                    trailingIcon = {
                                        if (sniInput != MasqueTlsConfig.DEFAULT_MASQUE_SNI) {
                                            TextButton(
                                                onClick = {
                                                    sniInput = MasqueTlsConfig.DEFAULT_MASQUE_SNI
                                                    sniError = false
                                                    onUpdateSettings(settings.copy(masqueSni = MasqueTlsConfig.DEFAULT_MASQUE_SNI))
                                                },
                                                modifier = Modifier.testTag("btn_reset_masque_sni")
                                            ) {
                                                Text(strings.resetDefault)
                                            }
                                        }
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("input_masque_sni")
                                )
                            }

                            // Zero Trust Pools Switch (Moved directly inside Scanner Configuration)
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(end = 12.dp)
                                ) {
                                    Text(
                                        text = strings.zeroTrustScanLabel,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = strings.zeroTrustScanHint,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Switch(
                                    checked = settings.zeroTrustScan,
                                    onCheckedChange = { checked ->
                                        onUpdateSettings(settings.copy(zeroTrustScan = checked))
                                    },
                                    modifier = Modifier.testTag("switch_zero_trust_scan")
                                )
                            }
                        }
                    }
                }
            }
        }

        // 3. Section: Telegram Notifications
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { telegramExpanded = !telegramExpanded }
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                modifier = Modifier.size(36.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Default.Settings,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = strings.telegramSectionTitle,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = strings.telegramSectionSubtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    IconButton(onClick = { telegramExpanded = !telegramExpanded }) {
                        Icon(
                            imageVector = if (telegramExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = "Toggle Telegram"
                        )
                    }
                }

                AnimatedVisibility(
                    visible = telegramExpanded,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))

                        // Master Enable Switch
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = strings.telegramEnabledLabel,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = strings.telegramEnabledSubtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = settings.telegramEnabled,
                                onCheckedChange = { checked ->
                                    onUpdateSettings(settings.copy(telegramEnabled = checked))
                                },
                                modifier = Modifier.testTag("switch_telegram_enabled")
                            )
                        }

                        // Bot Token Input
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = botTokenInput,
                                onValueChange = { next ->
                                    botTokenInput = next
                                    onUpdateSettings(settings.copy(telegramBotToken = next))
                                },
                                label = { Text(strings.telegramBotTokenLabel) },
                                placeholder = { Text(strings.telegramBotTokenHint) },
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("input_telegram_bot_token")
                            )
                        }

                        // Chat ID Input
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = chatIdInput,
                                onValueChange = { next ->
                                    chatIdInput = next
                                    onUpdateSettings(settings.copy(telegramChatId = next))
                                },
                                label = { Text(strings.telegramChatIdLabel) },
                                placeholder = { Text(strings.telegramChatIdHint) },
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("input_telegram_chat_id")
                            )
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))

                        // Notify on Connect
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = strings.telegramNotifyConnectLabel,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = strings.telegramNotifyConnectSubtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = settings.telegramNotifyConnect,
                                onCheckedChange = { checked ->
                                    onUpdateSettings(settings.copy(telegramNotifyConnect = checked))
                                },
                                modifier = Modifier.testTag("switch_telegram_notify_connect")
                            )
                        }

                        // Notify on Disconnect
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = strings.telegramNotifyDisconnectLabel,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = strings.telegramNotifyDisconnectSubtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = settings.telegramNotifyDisconnect,
                                onCheckedChange = { checked ->
                                    onUpdateSettings(settings.copy(telegramNotifyDisconnect = checked))
                                },
                                modifier = Modifier.testTag("switch_telegram_notify_disconnect")
                            )
                        }

                        // Send Location on Connect
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = strings.telegramSendLocationLabel,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = strings.telegramSendLocationSubtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = settings.telegramSendLocation,
                                onCheckedChange = { checked ->
                                    onUpdateSettings(settings.copy(telegramSendLocation = checked))
                                },
                                modifier = Modifier.testTag("switch_telegram_send_location")
                            )
                        }

                        // Forward SMS to Telegram
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = strings.telegramForwardSmsLabel,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = strings.telegramForwardSmsSubtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(
                                checked = settings.telegramForwardSms,
                                onCheckedChange = { checked ->
                                    onUpdateSettings(settings.copy(telegramForwardSms = checked))
                                },
                                modifier = Modifier.testTag("switch_telegram_forward_sms")
                            )
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))

                        // Send Test Message Button
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    text = strings.telegramTestButton,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            Button(
                                onClick = { onSendTestTelegramMessage?.invoke(true, null) },
                                modifier = Modifier.testTag("btn_telegram_test")
                            ) {
                                Text(strings.telegramTestButton)
                            }
                        }
                    }
                }
            }
        }
    }
}
