package com.example.singboxlite.config

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build

enum class PerAppMode(val label: String) {
    ALL("All Apps"),
    INCLUDE("Proxy Selected"),
    EXCLUDE("Bypass Selected");

    companion object {
        fun fromName(name: String?): PerAppMode =
            entries.firstOrNull { it.name == name } ?: ALL
    }
}

data class InstalledAppInfo(
    val label: String,
    val packageName: String,
    val isSystemApp: Boolean
)

object PerAppPrefs {
    private const val PREFS_NAME = "singbox_prefs"
    private const val KEY_MODE = "per_app_mode"
    private const val KEY_PACKAGES = "per_app_packages"

    fun getMode(context: Context): PerAppMode {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return PerAppMode.fromName(prefs.getString(KEY_MODE, PerAppMode.ALL.name))
    }

    fun getSelectedPackages(context: Context): Set<String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getStringSet(KEY_PACKAGES, emptySet())?.toSet() ?: emptySet()
    }

    fun saveSettings(context: Context, mode: PerAppMode, packages: Set<String>) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, mode.name)
            .putStringSet(KEY_PACKAGES, packages.toSet())
            .commit()
    }

    fun summaryText(mode: PerAppMode, selectedCount: Int): String = when (mode) {
        PerAppMode.ALL -> "All Apps"
        PerAppMode.INCLUDE -> "Proxy Only ($selectedCount)"
        PerAppMode.EXCLUDE -> "Bypass ($selectedCount)"
    }

    fun loadInstalledApps(context: Context): List<InstalledAppInfo> {
        val pm = context.packageManager
        val selfPkg = context.packageName
        val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getInstalledApplications(0)
        }

        return apps
            .filter { it.packageName != selfPkg }
            .map { appInfo ->
                val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val label = runCatching { pm.getApplicationLabel(appInfo).toString() }
                    .getOrDefault(appInfo.packageName)
                InstalledAppInfo(
                    label = label,
                    packageName = appInfo.packageName,
                    isSystemApp = isSystem
                )
            }
            .sortedWith(compareBy({ it.label.lowercase() }, { it.packageName }))
    }
}
