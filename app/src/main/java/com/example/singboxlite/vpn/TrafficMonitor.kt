package com.example.singboxlite.vpn

import android.content.Context
import android.content.Intent
import android.text.format.Formatter
import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.CommandClientHandler
import io.nekohasekai.libbox.CommandClientOptions
import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LogIterator
import io.nekohasekai.libbox.OutboundGroupItemIterator
import io.nekohasekai.libbox.OutboundGroupIterator
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.StringIterator

/** Speeds in bytes per second, totals in bytes since Connect. */
data class Traffic(val up: Long, val down: Long, val upTotal: Long, val downTotal: Long) {
    fun speedText(context: Context): String =
        "↓ ${Formatter.formatShortFileSize(context, down)}/s   ↑ ${Formatter.formatShortFileSize(context, up)}/s"

    fun totalText(context: Context): String =
        "${Formatter.formatShortFileSize(context, downTotal)} down, " +
            "${Formatter.formatShortFileSize(context, upTotal)} up"

    fun broadcast(context: Context) {
        context.sendBroadcast(
            Intent(ACTION).setPackage(context.packageName)
                .putExtra("data", longArrayOf(up, down, upTotal, downTotal))
        )
    }

    companion object {
        const val ACTION = "com.example.singboxlite.ACTION_TRAFFIC"

        fun from(intent: Intent?): Traffic? =
            intent?.getLongArrayExtra("data")?.takeIf { it.size == 4 }?.let { Traffic(it[0], it[1], it[2], it[3]) }
    }
}

/**
 * Listens to the core's status stream. It runs in the :bg process, and only while the screen is on.
 * The core counts from zero after every reload, so earlier counts are carried over here.
 */
class TrafficMonitor(private val onSample: (Traffic) -> Unit) {
    private var client: CommandClient? = null
    private var session = 0
    private var upBefore = 0L
    private var downBefore = 0L
    private var upCore = 0L
    private var downCore = 0L

    fun start() {
        val id = synchronized(this) {
            if (client != null) return
            ++session
        }
        val options = CommandClientOptions().apply {
            addCommand(Libbox.CommandStatus)
            statusInterval = INTERVAL_SECONDS * 1_000_000_000L
        }
        runCatching {
            val created = Libbox.newCommandClient(Handler(id), options)
            created.connect()
            val stale = synchronized(this) {
                if (session == id) client = created
                session != id
            }
            if (stale) created.disconnect() // stopped while connecting
        }
    }

    fun stop() {
        val old = synchronized(this) {
            session++ // drop anything the old stream still delivers
            client.also { client = null }
        }
        runCatching { old?.disconnect() }
    }

    /** Call while stopped, before the core is reloaded. */
    @Synchronized
    fun carryOver() {
        upBefore += upCore
        downBefore += downCore
        upCore = 0L
        downCore = 0L
    }

    @Synchronized
    fun reset() {
        upBefore = 0L
        downBefore = 0L
        upCore = 0L
        downCore = 0L
    }

    @Synchronized
    private fun accept(id: Int, message: StatusMessage) {
        if (id != session || !message.trafficAvailable) return
        upCore = message.uplinkTotal
        downCore = message.downlinkTotal
        onSample(
            Traffic(
                up = message.uplink.coerceAtLeast(0L) / INTERVAL_SECONDS,
                down = message.downlink.coerceAtLeast(0L) / INTERVAL_SECONDS,
                upTotal = upBefore + upCore,
                downTotal = downBefore + downCore
            )
        )
    }

    private inner class Handler(private val id: Int) : CommandClientHandler {
        override fun connected() {}
        override fun disconnected(message: String?) {}
        override fun setDefaultLogLevel(level: Int) {}
        override fun clearLogs() {}
        override fun writeLogs(messageList: LogIterator?) {}
        override fun writeStatus(message: StatusMessage?) {
            message?.let { accept(id, it) }
        }
        override fun writeGroups(message: OutboundGroupIterator?) {}
        override fun initializeClashMode(modeList: StringIterator?, currentMode: String?) {}
        override fun updateClashMode(newMode: String?) {}
        override fun writeConnectionEvents(events: ConnectionEvents?) {}
        override fun writeOutbounds(message: OutboundGroupItemIterator?) {}
    }

    private companion object {
        const val INTERVAL_SECONDS = 4L
    }
}
