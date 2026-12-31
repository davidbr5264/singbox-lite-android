package com.example.singboxlite.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.example.singboxlite.R
import com.example.singboxlite.config.NodeSummary

/**
 * The server list. Rows are recycled, so a subscription with hundreds of nodes costs a screenful of
 * views, and a test result redraws only what is visible.
 */
class ServerAdapter(
    private val context: Context,
    private val latency: (NodeSummary) -> Pair<Int?, Int?>, // TCP ping, real delay; -1 = failed
    private val onSelect: (String?) -> Unit,
    private val onPing: (NodeSummary) -> Unit
) : BaseAdapter() {

    private var rows: List<NodeSummary?> = emptyList() // null is the "Auto" row
    private var selected: String? = null
    private var total = 0
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val regular = Typeface.create("sans-serif", Typeface.NORMAL)

    fun submit(nodes: List<NodeSummary>, selectedTag: String?, query: String) {
        total = nodes.size
        selected = selectedTag
        val q = query.trim()
        val shown: List<NodeSummary?> =
            if (q.isEmpty()) nodes
            else nodes.filter {
                it.displayName.contains(q, true) || it.server.contains(q, true) || it.protocol.contains(q, true)
            }
        rows = if (nodes.size > 1 && q.isEmpty()) listOf<NodeSummary?>(null) + shown else shown
        notifyDataSetChanged()
    }

    override fun getCount() = rows.size
    override fun getItem(position: Int): NodeSummary? = rows[position]
    override fun getItemId(position: Int) = position.toLong()

    private class Holder(val dot: View, val name: TextView, val detail: TextView, val delay: Button)

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: newRow()
        val h = view.tag as Holder
        val node = rows[position]
        val active = total == 1 || node?.tag == selected

        view.isSelected = active
        view.setOnClickListener { if (total > 1) onSelect(node?.tag) }
        (h.dot.background as GradientDrawable).setColor(context.getColor(if (active) R.color.primary else R.color.line))
        h.name.text = node?.displayName ?: "Auto"
        h.name.typeface = if (active) medium else regular

        if (node == null) {
            h.detail.text = "Picks the fastest of $total servers"
            h.delay.visibility = View.GONE
            return view
        }
        h.detail.text = "${node.protocol}  ${node.server}:${node.port}"
        h.delay.visibility = View.VISIBLE
        h.delay.setOnClickListener { onPing(node) }

        // A real delay (through the tunnel) says more than a TCP ping, so it wins when there is one.
        val (ping, real) = latency(node)
        val ms = real ?: ping
        h.delay.text = when {
            ms == null -> if (node.usesUdp) "UDP" else "Ping"
            ms < 0 -> "Failed"
            real != null -> "$ms ms real"
            else -> "$ms ms"
        }
        val (good, fair) = if (real != null) 400 to 900 else 150 to 350
        h.delay.setTextColor(
            context.getColor(
                when {
                    ms == null -> if (node.usesUdp) R.color.muted else R.color.primary
                    ms < 0 -> R.color.error
                    ms < good -> R.color.live
                    ms < fair -> R.color.warn
                    else -> R.color.error
                }
            )
        )
        return view
    }

    private fun newRow(): View = with(context) {
        val dot = View(this).apply { background = rounded(R.color.line, 5) }
        val name = text(size = 15f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        val detail = text(size = 12f, color = R.color.muted).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        val delay = button("") {}.apply { textSize = 13f }
        row().apply {
            minimumHeight = dp(64)
            background = touchable(null)
            setPadding(dp(14), dp(6), dp(4), dp(6))
            addView(dot, LinearLayout.LayoutParams(dp(10), dp(10)))
            addView(column().apply {
                setPadding(dp(12), 0, dp(8), 0)
                addView(name)
                addView(detail)
            }, params(width = 0, weight = 1f))
            addView(delay, params(width = WRAP))
            tag = Holder(dot, name, detail, delay)
        }
    }
}
