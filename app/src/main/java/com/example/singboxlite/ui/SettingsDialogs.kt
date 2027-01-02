package com.example.singboxlite.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.CheckBox
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.example.singboxlite.R
import com.example.singboxlite.config.AutoConnect
import com.example.singboxlite.config.LanShare
import com.example.singboxlite.config.WifiNames

private fun Activity.scrolling(content: View) = ScrollView(this).apply { addView(content) }
private fun Activity.note(value: String) = text(value, 13f, R.color.muted)
private fun Activity.form() = column().apply { setPadding(dp(20), dp(8), dp(20), dp(8)) }

/** The raw share links. Nothing changes until Save, so clearing the box by mistake is harmless. */
fun Activity.showLinksDialog(current: String, clipboard: () -> String?, onSave: (String) -> Unit) {
    val input = field(current, "vless://… (Reality + Vision), or a Base64 subscription", lines = 8).apply { textSize = 12f }
    val content = form().apply {
        addView(input)
        addView(row().apply {
            addView(button("Paste") {
                clipboard()?.let {
                    val old = input.text.toString().trimEnd()
                    input.setText(if (old.isEmpty()) it else "$old\n$it")
                    input.setSelection(input.text.length)
                }
            }, params(width = WRAP))
            addView(button("Clear") { input.setText("") }, params(width = WRAP))
        })
    }
    AlertDialog.Builder(this)
        .setTitle("Share links")
        .setView(scrolling(content))
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Save") { _, _ -> onSave(input.text.toString()) }
        .showSecure()
}

fun Activity.showBypassDialog(current: List<String>, onSave: (String) -> Unit) {
    val input = field(current.joinToString("\n"), "example.com\nbank.com.sg\n*.internal.net", lines = 6)
    val content = form().apply {
        addView(note("These connect directly, without the server. One per line: a.com includes subdomains, " +
            "*.a.com is subdomains only, full:a.com is that host only, .sg is a whole top-level domain."))
        addView(input, params(top = 12))
    }
    AlertDialog.Builder(this)
        .setTitle("Bypass domains")
        .setView(scrolling(content))
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Save") { _, _ -> onSave(input.text.toString()) }
        .showSecure()
}

fun Activity.wifiAccessStatus(): String = when {
    !WifiNames.hasLocationAccess(this) ->
        "Wi-Fi names can’t be read, so every Wi-Fi counts as untrusted and the VPN connects."
    !WifiNames.hasBackgroundLocation(this) ->
        "Wi-Fi names are readable only while this app is open. Set Location to “Allow all the time”."
    else -> "Wi-Fi name access is on. Location must also be switched on."
}

/** Returns the permission status line, so that the caller can refresh it after a permission prompt. */
fun Activity.showAutoConnectDialog(
    current: AutoConnect,
    onRequestAccess: () -> Unit,
    onSave: (AutoConnect) -> Unit,
    onDismiss: () -> Unit
): TextView {
    fun toggle(title: String, checked: Boolean) = Switch(this).apply {
        text = title
        textSize = 15f
        isChecked = checked
        minHeight = dp(48)
    }
    val boot = toggle("Connect when the phone starts", current.onBoot)
    val wifi = toggle("Connect on untrusted Wi-Fi", current.onUntrustedWifi)
    val ssids = field(current.trustedSsids.joinToString("\n"), "Home Wi-Fi\nOffice", lines = 3)
    val status = note(wifiAccessStatus())
    val content = form().apply {
        addView(boot)
        addView(wifi)
        addView(note("Trusted Wi-Fi names, one per line. The VPN doesn’t start on these, and stops if " +
            "auto-connect had started it."), params(top = 8))
        addView(ssids, params(top = 8))
        addView(button("Add current Wi-Fi") {
            val ssid = WifiNames.fromWifiManager(this@showAutoConnectDialog)
            if (ssid == null) {
                Toast.makeText(context, "Can’t read the Wi-Fi name. Allow Location and switch it on.", Toast.LENGTH_LONG).show()
            } else {
                val names = AutoConnect.parseSsids(ssids.text.toString())
                if (ssid !in names) ssids.setText((names + ssid).joinToString("\n"))
            }
        }, params(width = WRAP))
        addView(status, params(top = 8))
        addView(button("Allow Wi-Fi name access", onClick = onRequestAccess), params(width = WRAP))
        addView(note("Android may stop background apps. Turn off battery optimization for this app to keep " +
            "auto-connect reliable."), params(top = 8))
        addView(button("Battery settings") {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }, params(width = WRAP))
    }
    AlertDialog.Builder(this)
        .setTitle("Auto-connect")
        .setView(scrolling(content))
        .setPositiveButton("Save") { _, _ ->
            onSave(AutoConnect(boot.isChecked, wifi.isChecked, AutoConnect.parseSsids(ssids.text.toString())))
        }
        .setNegativeButton("Cancel", null)
        .setOnDismissListener { onDismiss() }
        .showSecure()
    return status
}

fun Activity.showLanShareDialog(current: LanShare, onSave: (LanShare) -> Unit) {
    val enable = Switch(this).apply {
        text = "Share with devices on this network"
        textSize = 15f
        isChecked = current.enabled
        minHeight = dp(48)
    }
    val port = field(current.port.toString(), "Port").apply { inputType = InputType.TYPE_CLASS_NUMBER }
    val auth = CheckBox(this).apply {
        text = "Require a password"
        isChecked = current.requireAuth
        minHeight = dp(48)
    }
    val user = field(current.username, "Username")
    // Shown in clear: it has to be typed into the other device (and the window blocks screenshots).
    val password = field(current.password.ifEmpty { LanShare.randomPassword() }, "Password")
    fun showCredentials(show: Boolean) {
        user.visibility = if (show) View.VISIBLE else View.GONE
        password.visibility = user.visibility
    }
    showCredentials(current.requireAuth)
    auth.setOnCheckedChangeListener { _, checked -> showCredentials(checked) }

    val addresses = LanShare.localAddresses()
    val content = form().apply {
        addView(enable)
        addView(port, params(top = 8))
        addView(auth, params(top = 4))
        addView(user, params(top = 4))
        addView(password, params(top = 8))
        addView(note(
            "On the other device, set an HTTP or SOCKS5 proxy to this phone’s address and this port.\n\n" +
                if (addresses.isEmpty()) "No LAN address yet. Join Wi-Fi or turn on the hotspot."
                else "This phone: ${addresses.joinToString()}"
        ), params(top = 12))
    }
    val builder = AlertDialog.Builder(this)
        .setTitle("LAN sharing")
        .setView(scrolling(content))
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Save", null)
    if (addresses.isNotEmpty()) builder.setNeutralButton("Copy address", null)
    val dialog = builder.showSecure()

    // Replaced after show() so that these two buttons don't close the dialog.
    dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
        getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText("proxy", "${addresses[0]}:${port.text}"))
        Toast.makeText(this, "Address copied", Toast.LENGTH_SHORT).show()
    }
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val number = port.text.toString().toIntOrNull()
        val name = user.text.toString().trim()
        val secret = password.text.toString().trim()
        when {
            number == null || number !in LanShare.PORT_RANGE ->
                port.error = "Use ${LanShare.PORT_RANGE.first}-${LanShare.PORT_RANGE.last}"
            auth.isChecked && name.isEmpty() -> user.error = "Required"
            auth.isChecked && secret.isEmpty() -> password.error = "Required"
            else -> {
                onSave(LanShare(enable.isChecked, number, auth.isChecked, name, secret))
                dialog.dismiss()
            }
        }
    }
}
