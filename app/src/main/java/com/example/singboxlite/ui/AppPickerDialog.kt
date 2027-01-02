package com.example.singboxlite.ui

import android.app.Activity
import android.app.AlertDialog
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.ListView
import android.widget.RadioButton
import android.widget.RadioGroup
import com.example.singboxlite.R
import com.example.singboxlite.config.InstalledAppInfo
import com.example.singboxlite.config.PerAppMode

/** Chooses which apps use the VPN. [loadApps] delivers the app list on the main thread, now or later. */
fun Activity.showAppPicker(
    mode: PerAppMode,
    selected: Set<String>,
    loadApps: ((List<InstalledAppInfo>) -> Unit) -> Unit,
    onSave: (PerAppMode, Set<String>) -> Unit
) {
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

    val adapter = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val box = convertView as? CheckBox ?: CheckBox(this@showAppPicker).apply {
                textSize = 14f
                setTextColor(getColor(R.color.ink))
                setPadding(dp(8), dp(8), 0, dp(8))
            }
            val app = shown[position]
            box.setOnCheckedChangeListener(null) // a reused row still holds the previous app's listener
            box.text = "${app.label}\n${app.packageName}"
            box.isChecked = app.packageName in draft
            box.setOnCheckedChangeListener { _, checked ->
                if (checked) draft.add(app.packageName) else draft.remove(app.packageName)
                updateCount()
            }
            return box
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
    }, params(height = minOf(dp(320), resources.displayMetrics.heightPixels * 2 / 5)))

    val content = column().apply {
        setPadding(dp(20), dp(8), dp(20), 0)
        addView(modes)
        addView(description, params(top = 4))
        addView(filters, params(top = 8))
    }

    render()
    val dialog = AlertDialog.Builder(this)
        .setTitle("Apps that use the VPN")
        .setView(content)
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Save") { _, _ -> onSave(draftMode, draft.toSet()) }
        .showSecure()
    loadApps { apps ->
        allApps = apps
        if (dialog.isShowing) render()
    }
}
