package com.example.singboxlite.vpn

import android.content.Context
import android.content.Intent
import io.nekohasekai.libbox.CommandClientHandler
import io.nekohasekai.libbox.CommandClientOptions
import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LogIterator
import io.nekohasekai.libbox.OutboundGroupIterator
import io.nekohasekai.libbox.OutboundGroupItemIterator
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.StringIterator
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * "Real" delay: the core itself fetches the test URL through each node, so unlike a TCP connect it
 * covers the whole path (and works for UDP protocols). Runs in the :bg process against its own command
 * server; the answer goes to the UI through a small file plus a broadcast.
 */
object RealLatency {
    const val ACTION_LATENCY_READY = "com.example.singboxlite.ACTION_LATENCY_READY"
    private const val FILE_NAME = "latency.json"

    /** Outbound tag (a node's tag, or "proxy" when a single node is pinned) to delay in ms; -1 = failed. */
    data class Result(val delays: Map<String, Int>, val error: String? = null, val timeMs: Long = System.currentTimeMillis())

    private data class Item(val tag: String, val type: String, val timeSec: Long)

    private class Handler(
        private val latest: AtomicReference<Map<String, Pair<Item, Int>>>,
        private val pushes: AtomicInteger
    ) : CommandClientHandler {
        override fun connected() {}
        override fun disconnected(message: String?) {}
        override fun setDefaultLogLevel(level: Int) {}
        override fun clearLogs() {}
        override fun writeLogs(messageList: LogIterator?) {}
        override fun writeStatus(message: StatusMessage?) {}
        override fun writeGroups(message: OutboundGroupIterator?) {}
        override fun initializeClashMode(modeList: StringIterator?, currentMode: String?) {}
        override fun updateClashMode(newMode: String?) {}
        override fun writeConnectionEvents(events: ConnectionEvents?) {}

        override fun writeOutbounds(message: OutboundGroupItemIterator?) {
            val map = HashMap<String, Pair<Item, Int>>()
            if (message != null) {
                while (message.hasNext()) {
                    val o = message.next()
                    val item = Item(o.getTag(), o.getType(), o.getURLTestTime())
                    map[item.tag] = item to o.getURLTestDelay()
                }
            }
            latest.set(map)
            pushes.incrementAndGet()
        }
    }

    private val NON_NODE_TYPES = setOf("selector", "urltest", "direct", "block", "dns")

    /** Blocking; call off the main thread while the core is running. */
    fun measure(): Result {
        val latest = AtomicReference<Map<String, Pair<Item, Int>>>(emptyMap())
        val pushes = AtomicInteger(0)
        val options = CommandClientOptions().apply { addCommand(Libbox.CommandOutbounds) }
        val client = Libbox.newCommandClient(Handler(latest, pushes), options)
        try {
            client.connect()

            var waited = 0
            while (latest.get().isEmpty() && waited < 4000) {
                Thread.sleep(100)
                waited += 100
            }
            val first = latest.get()
            if (first.isEmpty()) return Result(emptyMap(), "The core did not answer.")

            val nodes = first.values.map { it.first }.filter { it.type !in NON_NODE_TYPES }
            if (nodes.isEmpty()) return Result(emptyMap(), "No nodes to test.")
            // With several nodes the config has a urltest group that tests all of them at once;
            // with one pinned node the node itself is the only outbound ("proxy").
            val target = first.values.map { it.first }.firstOrNull { it.type == "urltest" }?.tag ?: nodes.first().tag

            val startSec = System.currentTimeMillis() / 1000
            val pushesBefore = pushes.get()
            client.urlTest(target)

            val expected = nodes.map { it.tag }
            val deadline = System.currentTimeMillis() + (8_000L + expected.size * 600L).coerceAtMost(75_000L)
            var graceStart = 0L
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(200)
                val snapshot = latest.get()
                val done = expected.count { (snapshot[it]?.first?.timeSec ?: 0L) >= startSec }
                if (done == expected.size) break
                // The core stores every result at once when its batch ends; failed nodes never update.
                if (done > 0 && pushes.get() > pushesBefore) {
                    if (graceStart == 0L) graceStart = System.currentTimeMillis()
                    else if (System.currentTimeMillis() - graceStart >= 1_000L) break
                }
            }

            val snapshot = latest.get()
            val delays = HashMap<String, Int>()
            for (tag in expected) {
                val entry = snapshot[tag]
                val fresh = entry != null && entry.first.timeSec >= startSec && entry.second > 0
                delays[tag] = if (fresh) entry!!.second else -1
            }
            return Result(delays)
        } finally {
            runCatching { client.disconnect() }
        }
    }

    // ---- Hand-over to the UI process ---------------------------------------------------------------

    private fun file(context: Context) = File(context.filesDir, FILE_NAME)

    fun publish(context: Context, result: Result) {
        runCatching {
            val delays = JSONObject()
            result.delays.forEach { (tag, ms) -> delays.put(tag, ms) }
            val json = JSONObject().put("time", result.timeMs).put("delays", delays)
            result.error?.let { json.put("error", it) }
            val target = file(context)
            val tmp = File(context.filesDir, "$FILE_NAME.tmp")
            tmp.writeText(json.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(json.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
        runCatching {
            context.sendBroadcast(Intent(ACTION_LATENCY_READY).setPackage(context.packageName))
        }
    }

    fun read(context: Context): Result? = runCatching {
        val f = file(context)
        if (!f.isFile) return null
        val json = JSONObject(f.readText(Charsets.UTF_8))
        val delays = HashMap<String, Int>()
        json.optJSONObject("delays")?.let { obj ->
            obj.keys().forEach { key -> delays[key] = obj.optInt(key, -1) }
        }
        Result(delays, json.optString("error", "").takeIf { it.isNotEmpty() }, json.optLong("time", 0L))
    }.getOrNull()

    fun clear(context: Context) {
        runCatching { file(context).delete() }
    }
}
