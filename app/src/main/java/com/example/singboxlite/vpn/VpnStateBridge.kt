package com.example.singboxlite.vpn

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.File
import java.io.FileOutputStream

object VpnStateBridge {
    const val ACTION_VPN_STATE_CHANGED = "com.example.singboxlite.ACTION_VPN_STATE_CHANGED"
    const val EXTRA_RUNNING = "EXTRA_RUNNING"

    private const val STATE_FILE_NAME = "vpn_running.state"
    private const val LOG_FILE_NAME = "singbox.log"
    private const val MAX_LOG_BYTES = 48 * 1024L

    private val secretUriRegex = Regex(
        """(vless|hy2|hysteria2|tuic|trojan|ss|anytls)://[^\s"']+""",
        RegexOption.IGNORE_CASE
    )
    private val uuidRegex = Regex(
        """[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"""
    )

    fun sanitizeLog(raw: String): String =
        raw.replace(secretUriRegex, "[REDACTED_URI]")
            .replace(uuidRegex, "[REDACTED_UUID]")

    fun logFile(context: Context): File = File(context.filesDir, LOG_FILE_NAME)

    fun setRunning(context: Context, running: Boolean) {
        runCatching {
            File(context.filesDir, STATE_FILE_NAME).writeText(if (running) "1" else "0")
        }
        runCatching {
            val intent = Intent(ACTION_VPN_STATE_CHANGED).apply {
                setPackage(context.packageName)
                putExtra(EXTRA_RUNNING, running)
            }
            context.sendBroadcast(intent)
        }
    }

    fun isRunning(context: Context): Boolean {
        val stateFlag = runCatching {
            File(context.filesDir, STATE_FILE_NAME).readText().trim() == "1"
        }.getOrDefault(false)
        if (!stateFlag) return false

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return stateFlag
        @Suppress("DEPRECATION")
        val hasVpnTransport = cm.allNetworks.any { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
        return hasVpnTransport || stateFlag
    }

    @Synchronized
    fun appendSanitizedLog(context: Context, rawLine: String) {
        val clean = sanitizeLog(rawLine).trimEnd()
        if (clean.isEmpty()) return
        runCatching {
            val file = logFile(context)
            if (file.exists() && file.length() > MAX_LOG_BYTES) {
                val tail = file.readLines().takeLast(60).joinToString("\n") + "\n"
                file.writeText(tail)
            }
            FileOutputStream(file, true).use { fos ->
                fos.write((clean + "\n").toByteArray(Charsets.UTF_8))
            }
        }
    }

    @Synchronized
    fun clearLogs(context: Context) {
        runCatching {
            val file = logFile(context)
            if (file.exists()) file.writeText("")
        }
    }

    fun readRecentLogs(context: Context, maxLines: Int = 120): List<String> {
        val file = logFile(context)
        if (!file.exists()) return emptyList()
        return runCatching {
            file.readLines()
                .filter { it.isNotBlank() }
                .takeLast(maxLines)
                .map { sanitizeLog(it) }
        }.getOrDefault(emptyList())
    }
}
