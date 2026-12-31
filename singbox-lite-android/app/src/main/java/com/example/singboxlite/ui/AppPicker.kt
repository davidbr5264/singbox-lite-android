package com.example.singboxlite.ui

import android.app.Activity
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import com.example.singboxlite.R
import com.example.singboxlite.config.InstalledAppInfo
import com.example.singboxlite.config.PerAppMode

/**
 * Chooses which apps use the VPN. [loadApps] delivers the app list on the main thread, now or later.
 * Returns the screen and a function to call when it is left, which saves only if something changed.
 */
fun Activity.buildAppPicker(
    mode: PerAppMode,
    selected: Set<String>,
    loadApps: ((List<InstalledAppInfo>) -> Unit) -> Unit,
    onDone: () -> Unit,
    onSave: (PerAppMode, Set<String>) -> Unit
): Pair<View, () -> Unit> {
    var draftMode = mode
    val draft = selected.toMutableSet()
    var query = ""
    var showSystem = false
    var allApps: List<InstalledAppInfo>? = null
    var shown: List<InstalledAppInfo> = emptyList()

    val description = text(size = 13f, color = R.color.muted)
    val filters = column()
    val loading = text("Loading installed apps…", color = R.color.muted)
    val clear = button("") {}

    fun updateCount() {
        clear.text = "Clear (${draft.size})"
    }

    class Row(val label: TextView, val pkg: TextView, val box: CheckBox)

    val adapter = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: row().apply {
                val label = text(size = 16f)
                val pkg = text(size = 12f, color = R.color.muted)
                val box = CheckBox(context).apply { isClickable = false; isFocusable = false }
                addView(column().apply { addView(label); addView(pkg) }, params(width = 0, weight = 1f))
                addView(box)
                setPadding(0, dp(8), 0, dp(8))
                tag = Row(label, pkg, box)
            }
            val app = shown[position]
            val holder = view.tag as Row
            holder.label.text = app.label
            holder.pkg.text = app.packageName
            holder.box.isChecked = app.packageName in draft
            view.contentDescription = "${app.label}, ${if (holder.box.isChecked) "checked" else "not checked"}"
            return view
        }
    }

    fun render() {
        description.text = when (draftMode) {
            PerAppMode.ALL -> "Every app on this phone uses the VPN."
            PerAppMode.INCLUDE -> "Only the apps you check use the VPN."
            PerAppMode.EXCLUDE -> "The apps you check connect directly. Everything else uses the VPN."
        }
        filters.visibility = if (draftMode == PerAppMode.ALL) View.GONE else View.VISIBLE
        updateCount()
        loading.visibility = if (allApps == null) View.VISIBLE else View.GONE
        if (draftMode == PerAppMode.ALL) return
        val q = query.trim().lowercase()
        shown = allApps.orEmpty()
            .filter { (showSystem || !it.isSystemApp || it.packageName in draft) && (q.isEmpty() || q in it.searchKey) }
            .sortedWith(compareByDescending<InstalledAppInfo> { it.packageName in draft }.thenBy { it.searchKey })
        adapter.notifyDataSetChanged()
    }

    val modes = RadioGroup(this)
    PerAppMode.entries.forEach { m ->
        modes.addView(RadioButton(this).apply {
            id = View.generateViewId()
            text = m.label
            tag = m
            isChecked = m == draftMode
        })
    }
    modes.setOnCheckedChangeListener { group, id ->
        draftMode = group.findViewById<RadioButton>(id)?.tag as? PerAppMode ?: PerAppMode.ALL
        render()
    }

    val search = field("", "Search apps")
    search.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            query = s?.toString().orEmpty()
            render()
        }
    })
    val system = CheckBox(this).apply {
        text = "System apps"
        setOnCheckedChangeListener { _, checked -> showSystem = checked; render() }
    }
    clear.setOnClickListener { draft.clear(); render() }

    filters.addView(search)
    filters.addView(row().apply {
        addView(system, params(width = 0, weight = 1f))
        addView(button("Select shown") { draft.addAll(shown.map { it.packageName }); render() }, params(width = WRAP))
        addView(clear, params(width = WRAP))
    })
    filters.addView(loading)
    filters.addView(ListView(this).apply {
        this.adapter = adapter
        divider = null
        setOnItemClickListener { _, _, position, _ ->
            val name = shown[position].packageName
            if (!draft.remove(name)) draft.add(name)
            updateCount()
            adapter.notifyDataSetChanged()
        }
    }, params(height = 0, weight = 1f))

    val screen = column().apply {
        setPadding(dp(24), dp(12), dp(24), 0)
        addView(header("Per-app proxy", "Done", onDone))
        addView(modes)
        addView(description, params(top = 4))
        addView(filters, params(height = 0, top = 8, weight = 1f))
    }

    render()
    loadApps { apps ->
        allApps = apps
        if (screen.isAttachedToWindow) render()
    }
    return screen to { if (draftMode != mode || draft != selected) onSave(draftMode, draft.toSet()) }
}
