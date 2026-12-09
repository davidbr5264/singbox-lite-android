package com.example.singboxlite.vpn

import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.example.singboxlite.MainActivity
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
            startService(BoxVpnService.stopIntent(this))
            updateTile(Tile.STATE_INACTIVE, "Disconnected")
            return
        }

        val savedLinks = SecureStorage.loadLinks(this)
        if (savedLinks.isEmpty() || VpnService.prepare(this) != null) {
            openMainActivity()
            return
        }

        startForegroundService(
            BoxVpnService.startIntent(
                context = this,
                links = savedLinks,
                strictTls = SecureStorage.isStrictTlsVerify(this),
                selectedNode = SecureStorage.getSelectedNodeTag(this),
                perAppMode = PerAppPrefs.getMode(this),
                perAppPackages = PerAppPrefs.getSelectedPackages(this)
            )
        )
        updateTile(Tile.STATE_ACTIVE, "Connected")
    }

    private fun syncTileState() {
        when {
            VpnStateBridge.isRunning(this) -> updateTile(Tile.STATE_ACTIVE, "Connected")
            SecureStorage.hasSavedLinks(this) -> updateTile(Tile.STATE_INACTIVE, "Disconnected")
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
            startActivityAndCollapse(
                PendingIntent.getActivity(
                    this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
