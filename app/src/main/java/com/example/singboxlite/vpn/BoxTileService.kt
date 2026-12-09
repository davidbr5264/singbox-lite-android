package com.example.singboxlite.vpn

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.example.singboxlite.MainActivity
import com.example.singboxlite.config.ConfigGenerator

class BoxTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTileState()
    }

    override fun onClick() {
        super.onClick()
        if (BoxVpnService.isRunning.value) {
            startService(
                Intent(this, BoxVpnService::class.java).apply {
                    action = BoxVpnService.ACTION_STOP
                }
            )
            updateTile(Tile.STATE_INACTIVE, "Disconnected")
            return
        }

        val prefs = getSharedPreferences("singbox_prefs", Context.MODE_PRIVATE)
        val savedLinks = prefs.getString("last_links", "")?.trim().orEmpty()
        val prepareIntent = VpnService.prepare(this)

        if (savedLinks.isEmpty() || prepareIntent != null) {
            openMainActivity()
            return
        }

        val configResult = runCatching { ConfigGenerator.buildConfigFromInput(savedLinks) }
        configResult.onSuccess { configJson ->
            val startIntent = Intent(this, BoxVpnService::class.java).apply {
                action = BoxVpnService.ACTION_START
                putExtra(BoxVpnService.EXTRA_CONFIG, configJson)
            }
            startForegroundService(startIntent)
            updateTile(Tile.STATE_ACTIVE, "Connected")
        }.onFailure {
            openMainActivity()
        }
    }

    private fun syncTileState() {
        val running = BoxVpnService.isRunning.value
        val prefs = getSharedPreferences("singbox_prefs", Context.MODE_PRIVATE)
        val hasSavedLinks = !prefs.getString("last_links", "").isNullOrBlank()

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
