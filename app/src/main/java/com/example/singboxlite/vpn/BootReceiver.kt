package com.example.singboxlite.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.example.singboxlite.config.SecureStorage

/** Brings the tunnel (or the Wi-Fi watcher) back after a reboot or an app update, if the user asked for it. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext
        val pending = goAsync()
        Thread {
            try {
                handle(app, action)
            } finally {
                pending.finish()
            }
        }.start()
    }

    private fun handle(context: Context, action: String) {
        val auto = runCatching { SecureStorage.getAutoConnect(context) }.getOrNull() ?: return
        if (auto.isOff || !SecureStorage.hasSavedLinks(context)) return
        // Without the one-time system consent the service could not open the tunnel anyway.
        if (VpnService.prepare(context) != null) return

        val start = when {
            action == Intent.ACTION_BOOT_COMPLETED && auto.onBoot -> BoxVpnService.autoStartIntent(context)
            auto.onUntrustedWifi -> BoxVpnService.watchIntent(context)
            else -> return
        }
        runCatching { context.startForegroundService(start) }
    }
}
