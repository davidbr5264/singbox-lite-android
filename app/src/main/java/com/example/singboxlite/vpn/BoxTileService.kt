package com.example.singboxlite.vpn

import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.example.singboxlite.MainActivity
import com.example.singboxlite.config.ConfigGenerator
import com.example.singboxlite.config.PerAppPrefs
import com.example.singboxlite.config.SecureStorage

class BoxTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileState()
    }

    override fun onClick() {
        super.onClick()
        if (VpnStateBridge.isRunning(this)) {
            startService(
                Intent(this, BoxVpnService::class.java).apply {
                    action = BoxVpnService.ACTION_STOP
                }
            )
            updateTile(Tile.STATE_INACTIVE, "Disconnected")
            return
        }

        val savedLinks = SecureStorage.loadLinks(this)
        val prepareIntent = VpnService.prepare(this)

        if (savedLinks.isEmpty() || prepareIntent != null) {
            openMainActivity()
            return
        }

        val strictTls = SecureStorage.isStrictTlsVerify(this)
        val selectedNode = SecureStorage.getSelectedNodeTag(this)
        val perAppMode = PerAppPrefs.getMode(this)
        val perAppPackages = ArrayList(PerAppPrefs.getSelectedPackages(this))
        val logPath = VpnStateBridge.logFile(this).absolutePath

        val configResult = runCatching {
            ConfigGenerator.buildConfigFromInput(
                rawInput = savedLinks,
                strictTlsVerify = strictTls,
                logOutputPath = logPath,
                selectedNodeTag = selectedNode
            )
        }
        configResult.onSuccess { configJson ->
            val startIntent = Intent(this, BoxVpnService::class.java).apply {
                action = BoxVpnService.ACTION_START
                putExtra(BoxVpnService.EXTRA_CONFIG, configJson)
                putExtra(BoxVpnService.EXTRA_LINKS, savedLinks)
                putExtra(BoxVpnService.EXTRA_STRICT_TLS, strictTls)
                putExtra(BoxVpnService.EXTRA_SELECTED_NODE, selectedNode)
                putExtra(BoxVpnService.EXTRA_PER_APP_MODE, perAppMode.name)
                putStringArrayListExtra(BoxVpnService.EXTRA_PER_APP_PACKAGES, perAppPackages)
            }
            startForegroundService(startIntent)
            updateTile(Tile.STATE_ACTIVE, "Connected")
        }.onFailure {
            openMainActivity()
        }
    }

    private fun syncTileState() {
        val running = VpnStateBridge.isRunning(this)
        val hasSavedLinks = SecureStorage.hasSavedLinks(this)

        when {
            running -> updateTile(Tile.STATE_ACTIVE, "Connected")
            hasSavedLinks -> updateTile(Tile.STATE_INACTIVE, "Disconnected")
            else -> updateTile(Tile.STATE_UNAVAILABLE, "No link saved")
        }
    }

    private fun updateTile(state: Int, subtitleText: String) {
        val tile = qsTile ?: return
        tile.state = state
        tile.label = "sing-box VPN"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = subtitleText
        }
        tile.updateTile()
    }

    private fun openMainActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
