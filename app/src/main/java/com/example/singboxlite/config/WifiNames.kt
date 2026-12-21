package com.example.singboxlite.config

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build

/**
 * Reading the name of the connected Wi-Fi needs the Location permission (and, from a background
 * service, "Allow all the time"). Without it Android answers "<unknown ssid>", which is mapped to null.
 */
object WifiNames {
    private const val UNKNOWN = "<unknown ssid>"

    fun clean(raw: String?): String? {
        val name = raw?.trim()?.removeSurrounding("\"") ?: return null
        return name.takeIf { it.isNotEmpty() && it != UNKNOWN }
    }

    fun fromCapabilities(caps: NetworkCapabilities?): String? {
        if (caps == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return clean((caps.transportInfo as? WifiInfo)?.ssid)
    }

    @Suppress("DEPRECATION")
    fun fromWifiManager(context: Context): String? = runCatching {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        clean(wifi?.connectionInfo?.ssid)
    }.getOrNull()

    fun hasLocationAccess(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun hasBackgroundLocation(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
}
