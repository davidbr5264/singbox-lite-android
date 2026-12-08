package com.example.singboxlite

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.singboxlite.config.ConfigGenerator
import com.example.singboxlite.vpn.BoxVpnService

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    SingBoxScreen()
                }
            }
        }
    }
}

@Composable
fun SingBoxScreen() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("singbox_prefs", Context.MODE_PRIVATE) }
    var shareInput by remember { mutableStateOf(prefs.getString("last_links", "") ?: "") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    val isRunning by BoxVpnService.isRunning.collectAsState()
    val logs by BoxVpnService.logs.collectAsState()

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun launchVpnService(configJson: String) {
        prefs.edit().putString("last_links", shareInput).apply()
        val intent = Intent(context, BoxVpnService::class.java).apply {
            action = BoxVpnService.ACTION_START
            putExtra(BoxVpnService.EXTRA_CONFIG, configJson)
        }
        context.startForegroundService(intent)
    }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            runCatching { ConfigGenerator.buildConfigFromInput(shareInput) }
                .onSuccess { launchVpnService(it) }
                .onFailure { errorMessage = it.message }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .padding(16.dp)
    ) {
        Text("sing-box Lite", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))

        OutlinedTextField(
            value = shareInput,
            onValueChange = { shareInput = it; errorMessage = null },
            label = { Text("Share link(s) or Base64 subscription") },
            modifier = Modifier
                .fillMaxWidth()
                .height(150.dp)
        )

        errorMessage?.let {
            Text(
                text = it,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 6.dp)
            )
        }

        Spacer(Modifier.height(12.dp))

        Button(
            onClick = {
                if (isRunning) {
                    context.startService(Intent(context, BoxVpnService::class.java).apply {
                        action = BoxVpnService.ACTION_STOP
                    })
                } else {
                    runCatching { ConfigGenerator.buildConfigFromInput(shareInput) }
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

        Spacer(Modifier.height(16.dp))
        Text("Core Logs", style = MaterialTheme.typography.titleMedium)

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 8.dp)
        ) {
            items(logs) { line ->
                Text(
                    text = line,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 2.dp)
                )
            }
        }
    }
}
