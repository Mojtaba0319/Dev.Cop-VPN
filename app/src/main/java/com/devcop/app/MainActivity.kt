package com.devcop.app

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.surfaceColorAtElevation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.devcop.app.service.VpnStateHolder
import com.devcop.app.ui.components.VpnScreen
import com.devcop.app.ui.screens.AboutScreen
import com.devcop.app.ui.screens.EndpointScannerScreen
import com.devcop.app.ui.screens.KeyGeneratorScreen
import com.devcop.app.ui.screens.MainVpnScreen
import com.devcop.app.ui.screens.SettingsScreen
import com.devcop.app.ui.theme.DevCopTheme
import com.devcop.app.ui.theme.getStrings
import com.devcop.app.ui.viewmodel.VpnViewModel
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val viewModel: VpnViewModel = viewModel()
            val settings by viewModel.settings.collectAsState()

            val layoutDirection = if (settings.language == "Persian") LayoutDirection.Rtl else LayoutDirection.Ltr
            val isDark = when (settings.themeMode) {
                "Dark" -> true
                "Light" -> false
                else -> isSystemInDarkTheme()
            }

            LaunchedEffect(isDark) {
                enableEdgeToEdge(
                    statusBarStyle = if (isDark) {
                        SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                    },
                    navigationBarStyle = if (isDark) {
                        SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                    }
                )
            }

            CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
                DevCopTheme(
                    themeMode = settings.themeMode,
                    accentColor = settings.accentColor
                ) {
                    DevCopApp(viewModel = viewModel)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        VpnStateHolder.setUiVisible(true)
    }

    override fun onStop() {
        VpnStateHolder.setUiVisible(false)
        super.onStop()
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DevCopApp(viewModel: VpnViewModel = viewModel()) {
    val context = LocalContext.current
    val pagerState = rememberPagerState(pageCount = { 5 })
    val coroutineScope = rememberCoroutineScope()

    val isConnected by viewModel.isConnected.collectAsStateWithLifecycle()
    val isConnecting by viewModel.isConnecting.collectAsStateWithLifecycle()
    val activeProtocolUsed by viewModel.activeProtocolUsed.collectAsStateWithLifecycle()
    val statusError by viewModel.statusError.collectAsStateWithLifecycle()
    val currentKey by viewModel.currentKey.collectAsStateWithLifecycle()
    val isGeneratingKey by viewModel.isGeneratingKey.collectAsStateWithLifecycle()
    val keyGenError by viewModel.keyGenError.collectAsStateWithLifecycle()
    val scannedEndpoints by viewModel.scannedEndpoints.collectAsStateWithLifecycle()
    val isScanning by viewModel.isScanning.collectAsStateWithLifecycle()
    val scanProgress by viewModel.scanProgress.collectAsStateWithLifecycle()
    val scanError by viewModel.scanError.collectAsStateWithLifecycle()
    val scanLog by viewModel.scanLog.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val protocolConflict by viewModel.protocolConflict.collectAsStateWithLifecycle()

    val strings = getStrings(settings.language)

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            viewModel.startVpnConnection()
        } else {
            viewModel.setStatusError(strings.vpnPermissionDenied)
        }
    }

    val proceedWithVpnConsent: () -> Unit = {
        val prepareIntent = VpnService.prepare(context)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            viewModel.startVpnConnection()
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        // Proceed to VPN tunnel consent regardless of notification choice
        proceedWithVpnConsent()
    }

    val onToggleVpn: () -> Unit = {
        if (isConnected || isConnecting) {
            viewModel.stopVpnConnection()
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                proceedWithVpnConsent()
            }
        }
    }

    val items = listOf(
        Pair(VpnScreen.Home, strings.home),
        Pair(VpnScreen.Generator, strings.keyGen),
        Pair(VpnScreen.Scanner, strings.endpoints),
        Pair(VpnScreen.Settings, strings.settings),
        Pair(VpnScreen.About, strings.about)
    )

    Scaffold(
        bottomBar = {
            Surface(
                shape = androidx.compose.foundation.shape.RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                color = MaterialTheme.colorScheme.surfaceColorAtElevation(3.dp),
                tonalElevation = 3.dp,
                shadowElevation = 8.dp,
                border = androidx.compose.foundation.BorderStroke(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)
                )
            ) {
                NavigationBar(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    containerColor = Color.Transparent,
                    tonalElevation = 0.dp
                ) {
                    items.forEachIndexed { index, (screen, title) ->
                        val selected = pagerState.currentPage == index
                        NavigationBarItem(
                            icon = { Icon(screen.icon, contentDescription = title) },
                            label = {
                                Text(
                                    text = title,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    softWrap = false,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                )
                            },
                            selected = selected,
                            onClick = {
                                coroutineScope.launch {
                                    pagerState.animateScrollToPage(index)
                                }
                            },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = MaterialTheme.colorScheme.onPrimary,
                                selectedTextColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                indicatorColor = MaterialTheme.colorScheme.primary,
                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                            ),
                            modifier = Modifier
                                .padding(horizontal = 2.dp)
                                .testTag("nav_${screen.route}")
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) { page ->
            when (page) {
                0 -> MainVpnScreen(
                    isConnected = isConnected,
                    isConnecting = isConnecting,
                    isPageVisible = pagerState.currentPage == 0,
                    connectionTimeFlow = viewModel.connectionTime,
                    trafficStatsFlow = viewModel.trafficStats,
                    currentPingFlow = viewModel.currentPing,
                    protocolVersion = settings.protocolVersion,
                    activeProtocolUsed = activeProtocolUsed,
                    activeEndpoint = currentKey.endpoint,
                    statusError = statusError,
                    language = settings.language,
                    protocolConflict = protocolConflict,
                    onToggleConnection = onToggleVpn,
                    onProtocolChange = { newProto ->
                        viewModel.updateSettings(settings.copy(protocolVersion = newProto))
                    },
                    onSwitchProtocolAndConnect = { resolvedProto ->
                        viewModel.updateSettings(settings.copy(protocolVersion = resolvedProto))
                        onToggleVpn()
                    },
                    onDismissError = { viewModel.clearStatusError() }
                )
                1 -> KeyGeneratorScreen(
                    currentKey = currentKey,
                    isGenerating = isGeneratingKey,
                    errorMessage = keyGenError,
                    language = settings.language,
                    onGenerateKey = { viewModel.generateNewKey() }
                )
                2 -> EndpointScannerScreen(
                    endpoints = scannedEndpoints,
                    selectedEndpoint = currentKey.endpoint,
                    isScanning = isScanning,
                    scanProgress = scanProgress,
                    scanMode = settings.scanMode,
                    scanIpVersion = settings.scanIpVersion,
                    scanTransport = settings.scanTransport,
                    scanAddress = settings.scanAddress,
                    scanPort = settings.scanPort,
                    masqueSni = settings.masqueSni,
                    scanLog = scanLog,
                    errorMessage = scanError,
                    language = settings.language,
                    tunnelProtocol = settings.protocolVersion,
                    onSwitchTunnelProtocol = { resolvedProto ->
                        viewModel.updateSettings(settings.copy(protocolVersion = resolvedProto))
                    },
                    onStartScan = { viewModel.startScanning() },
                    onCancelScan = { viewModel.cancelScanning() },
                    onSelectEndpoint = { ep -> viewModel.selectEndpoint(ep) }
                )
                3 -> SettingsScreen(
                    settings = settings,
                    onUpdateSettings = { newSettings -> viewModel.updateSettings(newSettings) }
                )
                4 -> AboutScreen(language = settings.language)
            }
        }
    }
}
