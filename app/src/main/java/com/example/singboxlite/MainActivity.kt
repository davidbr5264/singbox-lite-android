package com.example.singboxlite

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.singboxlite.config.ConfigGenerator
import com.example.singboxlite.config.InstalledAppInfo
import com.example.singboxlite.config.NodeSummary
import com.example.singboxlite.config.PerAppMode
import com.example.singboxlite.config.PerAppPrefs
import com.example.singboxlite.config.SecureStorage
import com.example.singboxlite.vpn.BoxTileService
import com.example.singboxlite.vpn.BoxVpnService
import com.example.singboxlite.vpn.VpnStateBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Block screenshots, screen recording, and Recents app-switcher previews
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    SingBoxScreen()
                }
            }
        }
    }
}

private suspend fun measureTcpPingMs(host: String, port: Int, timeoutMs: Int = 3000): Int =
    withContext(Dispatchers.IO) {
        runCatching {
            val start = SystemClock.elapsedRealtime()
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            (SystemClock.elapsedRealtime() - start).toInt().coerceAtLeast(1)
        }.getOrDefault(-1)
    }

@Composable
fun SingBoxScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var shareInput by remember { mutableStateOf(SecureStorage.loadLinks(context)) }
    var strictTlsVerify by remember { mutableStateOf(SecureStorage.isStrictTlsVerify(context)) }
    var selectedNodeTag by remember { mutableStateOf(SecureStorage.getSelectedNodeTag(context)) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var statusBanner by remember { mutableStateOf<String?>("Security: DoH TLS 1.3 + AES-256 Keystore + Anti-Leak Active") }

    var perAppMode by remember { mutableStateOf(PerAppPrefs.getMode(context)) }
    var selectedPackages by remember { mutableStateOf(PerAppPrefs.getSelectedPackages(context)) }
    var showPerAppDialog by remember { mutableStateOf(false) }

    var isRunning by remember { mutableStateOf(VpnStateBridge.isRunning(context)) }
    var logs by remember { mutableStateOf(VpnStateBridge.readRecentLogs(context)) }
    var isForeground by remember { mutableStateOf(true) }

    val parsedNodes = remember(shareInput) {
        runCatching { ConfigGenerator.extractNodeSummaries(shareInput) }.getOrDefault(emptyList())
    }
    var latencyMap by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var isPingingAll by remember { mutableStateOf(false) }

    LaunchedEffect(parsedNodes) {
        val validTags = parsedNodes.map { it.tag }.toSet()
        if (selectedNodeTag != null && !validTags.contains(selectedNodeTag)) {
            selectedNodeTag = null
            SecureStorage.setSelectedNodeTag(context, null)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            isForeground = event.targetState.isAtLeast(Lifecycle.State.STARTED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                isRunning = intent?.getBooleanExtra(VpnStateBridge.EXTRA_RUNNING, false)
                    ?: VpnStateBridge.isRunning(context)
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(VpnStateBridge.ACTION_VPN_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    LaunchedEffect(isForeground) {
        while (isForeground) {
            isRunning = VpnStateBridge.isRunning(context)
            logs = VpnStateBridge.readRecentLogs(context)
            delay(750)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun launchVpnService(configJson: String) {
        SecureStorage.saveLinks(context, shareInput)
        SecureStorage.setSelectedNodeTag(context, selectedNodeTag)
        val intent = Intent(context, BoxVpnService::class.java).apply {
            action = BoxVpnService.ACTION_START
            putExtra(BoxVpnService.EXTRA_CONFIG, configJson)
            putExtra(BoxVpnService.EXTRA_LINKS, shareInput)
            putExtra(BoxVpnService.EXTRA_STRICT_TLS, strictTlsVerify)
            putExtra(BoxVpnService.EXTRA_SELECTED_NODE, selectedNodeTag)
            putExtra(BoxVpnService.EXTRA_PER_APP_MODE, perAppMode.name)
            putStringArrayListExtra(BoxVpnService.EXTRA_PER_APP_PACKAGES, ArrayList(selectedPackages))
        }
        context.startForegroundService(intent)
    }

    fun selectNode(tag: String?) {
        selectedNodeTag = tag
        SecureStorage.setSelectedNodeTag(context, tag)
        val label = tag ?: "Auto (Fastest)"
        if (isRunning && shareInput.isNotBlank()) {
            SecureStorage.saveLinks(context, shareInput)
            context.startService(
                Intent(context, BoxVpnService::class.java).apply {
                    action = BoxVpnService.ACTION_RELOAD
                    putExtra(BoxVpnService.EXTRA_LINKS, shareInput)
                    putExtra(BoxVpnService.EXTRA_STRICT_TLS, strictTlsVerify)
                    putExtra(BoxVpnService.EXTRA_SELECTED_NODE, tag)
                }
            )
            statusBanner = "Hot-switched active node -> $label"
        } else {
            statusBanner = "Selected outbound: $label"
        }
    }

    fun pingAllNodes() {
        if (parsedNodes.isEmpty() || isPingingAll) return
        scope.launch {
            isPingingAll = true
            val results = coroutineScope {
                parsedNodes.map { node ->
                    async {
                        node.tag to measureTcpPingMs(node.server, node.port)
                    }
                }.awaitAll()
            }
            latencyMap = latencyMap + results.toMap()
            isPingingAll = false
        }
    }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            runCatching {
                ConfigGenerator.buildConfigFromInput(
                    rawInput = shareInput,
                    strictTlsVerify = strictTlsVerify,
                    selectedNodeTag = selectedNodeTag
                )
            }
                .onSuccess { launchVpnService(it) }
                .onFailure { errorMessage = it.message }
        }
    }

    if (showPerAppDialog) {
        PerAppRoutingDialog(
            initialMode = perAppMode,
            initialSelected = selectedPackages,
            onDismiss = { showPerAppDialog = false },
            onSave = { newMode, newSelected ->
                perAppMode = newMode
                selectedPackages = newSelected
                PerAppPrefs.saveSettings(context, newMode, newSelected)
                showPerAppDialog = false

                if (isRunning && shareInput.isNotBlank()) {
                    runCatching {
                        ConfigGenerator.buildConfigFromInput(
                            rawInput = shareInput,
                            strictTlsVerify = strictTlsVerify,
                            selectedNodeTag = selectedNodeTag
                        )
                    }
                        .onSuccess { configJson ->
                            scope.launch {
                                context.startService(
                                    Intent(context, BoxVpnService::class.java).apply {
                                        action = BoxVpnService.ACTION_STOP
                                    }
                                )
                                delay(400)
                                launchVpnService(configJson)
                                statusBanner = "Per-app routing updated and tunnel restarted."
                            }
                        }
                } else {
                    statusBanner = "Per-app routing saved (${PerAppPrefs.summaryText(newMode, newSelected.size)})."
                }
            }
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Text("sing-box Lite", style = MaterialTheme.typography.headlineSmall)
        }

        item {
            OutlinedTextField(
                value = shareInput,
                onValueChange = { shareInput = it; errorMessage = null },
                label = { Text("Share link(s) or Base64 subscription") },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(112.dp)
            )
        }

        if (errorMessage != null) {
            item {
                Text(
                    text = errorMessage!!,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        if (statusBanner != null) {
            item {
                Text(
                    text = statusBanner!!,
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Enforce Strict TLS Cert Verification",
                    style = MaterialTheme.typography.bodySmall
                )
                Switch(
                    checked = strictTlsVerify,
                    onCheckedChange = { checked ->
                        strictTlsVerify = checked
                        SecureStorage.setStrictTlsVerify(context, checked)
                        statusBanner = if (checked) {
                            "Strict TLS verification enabled (blocks self-signed MITM)."
                        } else {
                            "Strict TLS verification relaxed (honors link insecure=1)."
                        }
                    }
                )
            }
        }

        item {
            Button(
                onClick = {
                    if (isRunning) {
                        context.startService(Intent(context, BoxVpnService::class.java).apply {
                            action = BoxVpnService.ACTION_STOP
                        })
                    } else {
                        runCatching {
                            ConfigGenerator.buildConfigFromInput(
                                rawInput = shareInput,
                                strictTlsVerify = strictTlsVerify,
                                selectedNodeTag = selectedNodeTag
                            )
                        }
                            .onSuccess { configJson ->
                                val prepareIntent = VpnService.prepare(context)
                                if (prepareIntent != null) {
                                    vpnPermissionLauncher.launch(prepareIntent)
                                } else {
                                    launchVpnService(configJson)
                                }
                            }
                            .onFailure { errorMessage = it.message }
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (isRunning) "Disconnect" else "Connect")
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { showPerAppDialog = true },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = "Apps: ${PerAppPrefs.summaryText(perAppMode, selectedPackages.size)}",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                OutlinedButton(
                    onClick = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            val statusBarManager = context.getSystemService(StatusBarManager::class.java)
                            statusBarManager?.requestAddTileService(
                                ComponentName(context, BoxTileService::class.java),
                                "sing-box VPN",
                                Icon.createWithResource(context, R.drawable.ic_vpn_tile),
                                context.mainExecutor
                            ) { resultCode ->
                                statusBanner = when (resultCode) {
                                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                                        "Added 'sing-box VPN' to Quick Settings."
                                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                                        "'sing-box VPN' is already in Quick Settings."
                                    else ->
                                        "Pull down status bar, tap Edit (pencil), and drag 'sing-box VPN' into Quick Settings."
                                }
                            }
                        } else {
                            statusBanner =
                                "Pull down status bar twice, tap Edit (pencil), and drag 'sing-box VPN' into Quick Settings."
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = "Status Bar Tile",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
                        }.onFailure {
                            statusBanner = "Open Android Settings > Network & Internet > VPN to enable Always-on & Block without VPN."
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = "Kill-Switch Settings",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                OutlinedButton(
                    onClick = {
                        SecureStorage.wipeLinks(context)
                        shareInput = ""
                        selectedNodeTag = null
                        latencyMap = emptyMap()
                        errorMessage = null
                        VpnStateBridge.clearLogs(context)
                        logs = emptyList()
                        statusBanner = "Encrypted credentials and logs wiped from device."
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = "Wipe Secrets",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        if (parsedNodes.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Nodes (${parsedNodes.size})",
                        style = MaterialTheme.typography.titleMedium
                    )
                    TextButton(
                        onClick = { pingAllNodes() },
                        enabled = !isPingingAll
                    ) {
                        Text(if (isPingingAll) "Pinging..." else "Ping All")
                    }
                }
            }

            if (parsedNodes.size > 1) {
                item(key = "node_auto") {
                    val isAutoSelected = selectedNodeTag == null
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectNode(null) },
                        shape = MaterialTheme.shapes.medium,
                        tonalElevation = if (isAutoSelected) 4.dp else 1.dp,
                        border = BorderStroke(
                            width = if (isAutoSelected) 1.5.dp else 1.dp,
                            color = if (isAutoSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Auto (Lowest Latency)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "urltest probes every 3m and picks fastest node",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (isAutoSelected) {
                                Text(
                                    text = "ACTIVE",
                                    color = MaterialTheme.colorScheme.primary,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }

            items(parsedNodes, key = { it.tag }) { node ->
                val isSelected = if (parsedNodes.size == 1) true else selectedNodeTag == node.tag
                val pingMs = latencyMap[node.tag]
                NodeCardItem(
                    node = node,
                    isSelected = isSelected,
                    pingMs = pingMs,
                    onSelect = {
                        if (parsedNodes.size > 1) {
                            selectNode(node.tag)
                        }
                    },
                    onPing = {
                        scope.launch {
                            val ms = measureTcpPingMs(node.server, node.port)
                            latencyMap = latencyMap + (node.tag to ms)
                        }
                    }
                )
            }
        }

        item {
            Text(
                text = "Core Logs (Redacted)",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(top = 6.dp)
            )
        }

        items(logs) { line ->
            Text(
                text = line,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                modifier = Modifier.padding(vertical = 1.dp)
            )
        }
    }
}

@Composable
private fun NodeCardItem(
    node: NodeSummary,
    isSelected: Boolean,
    pingMs: Int?,
    onSelect: () -> Unit,
    onPing: () -> Unit
) {
    val pingText = when {
        pingMs == null -> "Ping"
        pingMs < 0 -> "Timeout"
        else -> "${pingMs} ms"
    }
    val pingColor = when {
        pingMs == null -> MaterialTheme.colorScheme.primary
        pingMs < 0 -> MaterialTheme.colorScheme.error
        pingMs < 150 -> Color(0xFF4CAF50)
        pingMs < 350 -> Color(0xFFFFB300)
        else -> MaterialTheme.colorScheme.error
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onSelect() },
        shape = MaterialTheme.shapes.medium,
        tonalElevation = if (isSelected) 4.dp else 1.dp,
        border = BorderStroke(
            width = if (isSelected) 1.5.dp else 1.dp,
            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.secondaryContainer
            ) {
                Text(
                    text = node.protocol,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = node.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${node.server}:${node.port}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            TextButton(
                onClick = onPing,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(
                    text = pingText,
                    color = pingColor,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@Composable
fun PerAppRoutingDialog(
    initialMode: PerAppMode,
    initialSelected: Set<String>,
    onDismiss: () -> Unit,
    onSave: (PerAppMode, Set<String>) -> Unit
) {
    val context = LocalContext.current
    var mode by remember { mutableStateOf(initialMode) }
    var selected by remember { mutableStateOf(initialSelected) }
    var searchQuery by remember { mutableStateOf("") }
    var showSystemApps by remember { mutableStateOf(false) }
    var installedApps by remember { mutableStateOf<List<InstalledAppInfo>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        installedApps = withContext(Dispatchers.IO) {
            PerAppPrefs.loadInstalledApps(context)
        }
        isLoading = false
    }

    val filteredApps = remember(installedApps, searchQuery, showSystemApps, selected) {
        val q = searchQuery.trim().lowercase()
        installedApps
            .filter { app ->
                (showSystemApps || !app.isSystemApp || selected.contains(app.packageName)) &&
                    (q.isEmpty() || app.label.lowercase().contains(q) || app.packageName.lowercase().contains(q))
            }
            .sortedWith(
                compareByDescending<InstalledAppInfo> { selected.contains(app.packageName) }
                    .thenBy { it.label.lowercase() }
            )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .fillMaxHeight(0.86f),
            shape = MaterialTheme.shapes.large,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp)
            ) {
                Text("Per-App Proxy Routing", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    PerAppMode.entries.forEach { option ->
                        FilterChip(
                            selected = mode == option,
                            onClick = { mode = option },
                            label = {
                                Text(
                                    text = option.label,
                                    fontSize = 12.sp,
                                    maxLines = 1
                                )
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                Spacer(Modifier.height(8.dp))

                Text(
                    text = when (mode) {
                        PerAppMode.ALL -> "All device traffic routes through sing-box."
                        PerAppMode.INCLUDE -> "Only checked apps use sing-box; all other apps connect directly."
                        PerAppMode.EXCLUDE -> "Checked apps bypass sing-box directly; all other apps use sing-box."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (mode != PerAppMode.ALL) {
                    Spacer(Modifier.height(10.dp))

                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        label = { Text("Search app name or package") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = showSystemApps,
                                onCheckedChange = { showSystemApps = it }
                            )
                            Text("System apps", style = MaterialTheme.typography.bodySmall)
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = {
                                selected = selected + filteredApps.map { it.packageName }
                            }) {
                                Text("Select Shown")
                            }
                            TextButton(onClick = { selected = emptySet() }) {
                                Text("Clear (${selected.size})")
                            }
                        }
                    }

                    if (isLoading) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator()
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        ) {
                            items(filteredApps, key = { it.packageName }) { app ->
                                val checked = selected.contains(app.packageName)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            selected = if (checked) {
                                                selected - app.packageName
                                            } else {
                                                selected + app.packageName
                                            }
                                        }
                                        .padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = { isChecked ->
                                            selected = if (isChecked) {
                                                selected + app.packageName
                                            } else {
                                                selected - app.packageName
                                            }
                                        }
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = app.label,
                                            style = MaterialTheme.typography.bodyMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = app.packageName,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Spacer(Modifier.weight(1f))
                }

                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("Cancel")
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { onSave(mode, selected) }) {
                        Text("Save")
                    }
                }
            }
        }
    }
}
