package com.example.singboxlite.vpn

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

object VpnStateBridge {
    const val ACTION_VPN_STATE_CHANGED = "com.example.singboxlite.ACTION_VPN_STATE_CHANGED"
    const val EXTRA_RUNNING = "EXTRA_RUNNING"

    private const val STATE_FILE_NAME = "vpn_running.state"
    private const val LOG_FILE_NAME = "singbox.log"
    private const val LOG_LOCK_NAME = "singbox_log.lock"
    private const val MAX_LOG_BYTES = 12 * 1024L
    private const val TAIL_READ_BYTES = 6 * 1024L

    private val secretUriRegex = Regex(
        """(vless|hy2|hysteria2|tuic|trojan|ss|anytls)://[^\s"']+""",
        RegexOption.IGNORE_CASE
    )
    private val uuidRegex = Regex(
        """[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"""
    )
    private val secretParamRegex = Regex(
        """(?i)\b(pbk|sid|password|obfs-password|token|secret)=[^&\s"']+"""
    )
    private val authHeaderRegex = Regex(
        """(?i)(authorization:\s*)[^\r\n]+"""
    )

    fun sanitizeLog(raw: String): String =
        raw.replace(secretUriRegex, "[REDACTED_URI]")
            .replace(uuidRegex, "[REDACTED_UUID]")
            .replace(secretParamRegex, "$1=[REDACTED]")
            .replace(authHeaderRegex, "$1[REDACTED]")

    fun logFile(context: Context): File = File(context.filesDir, LOG_FILE_NAME)
    private fun logLockFile(context: Context): File = File(context.filesDir, LOG_LOCK_NAME)

    private val logMutex = Any()

    // FileChannel.lock() guards against the other process only; a second thread in the same process
    // would get OverlappingFileLockException, so serialise threads first.
    private inline fun <T> withLogLock(context: Context, crossinline block: () -> T): T = synchronized(logMutex) {
        context.filesDir.mkdirs()
        RandomAccessFile(logLockFile(context), "rw").use { raf ->
            raf.channel.lock().use {
                block()
            }
        }
    }

    fun setRunning(context: Context, running: Boolean) {
        runCatching {
            File(context.filesDir, STATE_FILE_NAME).writeText(if (running) "1" else "0")
        }
        runCatching {
            context.sendBroadcast(
                Intent(ACTION_VPN_STATE_CHANGED).apply {
                    setPackage(context.packageName)
                    putExtra(EXTRA_RUNNING, running)
                }
            )
        }
    }

    /** When the tunnel came up (the state file is rewritten only then); 0 if unknown. */
    fun runningSince(context: Context): Long =
        runCatching { File(context.filesDir, STATE_FILE_NAME).lastModified() }.getOrDefault(0L)

    /** When the tunnel came up (the state file is rewritten only then); 0 if unknown. */
    fun runningSince(context: Context): Long =
        runCatching { File(context.filesDir, STATE_FILE_NAME).lastModified() }.getOrDefault(0L)

    /** The raw flag: still "1" after a crash, unlike [isRunning], which also needs a live VPN network. */
    fun wasRunning(context: Context): Boolean = runCatching {
        File(context.filesDir, STATE_FILE_NAME).readText().trim() == "1"
    }.getOrDefault(false)

    fun isRunning(context: Context): Boolean {
        val stateFlag = wasRunning(context)
        if (!stateFlag) return false

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        @Suppress("DEPRECATION")
        return cm.allNetworks.any { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }

    private fun readTailWindow(file: File, maxBytes: Long): String {
        val len = file.length()
        if (len <= 0L) return ""
        val start = (len - maxBytes).coerceAtLeast(0L)
        val count = (len - start).toInt()
        val buf = ByteArray(count)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            raf.readFully(buf)
        }
        val text = String(buf, Charsets.UTF_8)
        return if (start > 0L) text.substringAfter('\n', text) else text
    }

    fun appendSanitizedLog(context: Context, rawLine: String) {
        val clean = sanitizeLog(rawLine).trimEnd()
        if (clean.isEmpty()) return
        runCatching {
            withLogLock(context) {
                val file = logFile(context)
                if (file.exists() && file.length() > MAX_LOG_BYTES) {
                    val tail = readTailWindow(file, TAIL_READ_BYTES)
                    file.writeText(if (tail.endsWith("\n") || tail.isEmpty()) tail else "$tail\n")
                }
                FileOutputStream(file, true).use { fos ->
                    fos.write((clean + "\n").toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    fun clearLogs(context: Context) {
        runCatching {
            withLogLock(context) {
                val file = logFile(context)
                if (file.exists()) file.writeText("")
            }
        }
    }

    fun readRecentLogs(context: Context, maxLines: Int = 100): List<String> {
        val file = logFile(context)
        if (!file.exists()) return emptyList()
        return runCatching {
            withLogLock(context) {
                readTailWindow(file, TAIL_READ_BYTES)
                    .lineSequence()
                    .filter { it.isNotBlank() }
                    .toList()
                    .takeLast(maxLines) // already redacted by appendSanitizedLog()
            }
        }.getOrDefault(emptyList())
    }
}
