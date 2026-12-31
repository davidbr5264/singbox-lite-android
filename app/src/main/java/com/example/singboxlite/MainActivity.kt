package com.example.singboxlite

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.example.singboxlite.config.AutoConnect
import com.example.singboxlite.config.BypassDomains
import com.example.singboxlite.config.ConfigGenerator
import com.example.singboxlite.config.InstalledAppInfo
import com.example.singboxlite.config.LanShare
import com.example.singboxlite.config.NodeSummary
import com.example.singboxlite.config.PerAppMode
import com.example.singboxlite.config.PerAppPrefs
import com.example.singboxlite.config.Profile
import com.example.singboxlite.config.SecureStorage
import com.example.singboxlite.ui.*
import com.example.singboxlite.vpn.BoxVpnService
import com.example.singboxlite.vpn.RealLatency
import com.example.singboxlite.vpn.Traffic
import com.example.singboxlite.vpn.VpnStateBridge
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : Activity() {

    private companion object {
        const val REQ_VPN_PERMISSION = 1001
        const val REQ_POST_NOTIFICATIONS = 1002
        const val REQ_LOCATION = 1003
        const val REQ_BACKGROUND_LOCATION = 1004
        const val REAL_TEST_TIMEOUT_MS = 90_000L
        const val CONNECT_TIMEOUT_MS = 30_000L
        const val LOG_POLL_MS = 2000L
        const val MESSAGE_MS = 6000L
        const val SEARCH_THRESHOLD = 8
        const val MAX_SHARED_CHARS = 100_000
        val SHARE_LINK = Regex("""(?i)(?<![a-z0-9+.-])(vless|hy2|hysteria2|tuic|trojan|ss|anytls)://\S""")
        const val STATE_SCREEN = "screen"
        const val SCREEN_HOME = 0
        const val SCREEN_SERVERS = 1
        const val SCREEN_LOG = 2
        const val SCREEN_APPS = 3
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    // Up to six parallel pings; idle threads exit instead of living as long as the Activity.
    private val pingExecutor = pool("sb-ping", 6)
    // Parsing and app loading have their own thread, so that a long ping run never delays them.
    private val workExecutor = pool("sb-work", 1)
    private var isResumed = false
    private var cachedInstalledApps: List<InstalledAppInfo>? = null

    private var shareInput = ""
    private var strictTlsVerify = true
    private var selectedNodeTag: String? = null
    private var perAppMode = PerAppMode.ALL
    private var selectedPackages: Set<String> = emptySet()
    private var bypassDomains: List<String> = emptyList()
    private var lanShare = LanShare()
    private var autoConnect = AutoConnect()
    private var profiles: List<Profile> = emptyList()
    private var activeProfileId = ""

    private var isRunning = false
    private var isConnecting = false
    private var connectedSince = 0L
    private var parsedNodes: List<NodeSummary> = emptyList()
    private var skippedLinks = 0
    private var isParsing = false
    // Bumped by every parse; a background result that is no longer the newest one is dropped.
    private val parseGeneration = AtomicInteger(0)
    private val latencyMap = mutableMapOf<String, Int>()
    private val realMap = mutableMapOf<String, Int>()
    // Bumped when the profile changes, so that results of an older ping run are ignored.
    private val pingGeneration = AtomicInteger(0)
    private var pendingPings = 0
    private var isRealTesting = false
    private var realTestStartedAt = 0L
    private var currentScreen = SCREEN_HOME
    @Volatile private var lastLogStamp = -1L
    private var autoPermissionView: TextView? = null

    private lateinit var profileButton: Button
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var trafficView: TextView
    private lateinit var connectButton: Button
    private lateinit var serverValue: TextView
    private lateinit var routeLine: TextView
    private lateinit var messageView: TextView
    private lateinit var frame: FrameLayout
    private lateinit var home: View
    // The other screens exist only while they are shown, so these are valid only for that screen.
    private var screen: View? = null
    private var leaveAppPicker: (() -> Unit)? = null
    private lateinit var serversSummary: TextView
    private lateinit var pingAllBtn: Button
    private lateinit var realTestBtn: Button
    private lateinit var searchInput: EditText
    private lateinit var serverAdapter: ServerAdapter
    private lateinit var serversEmpty: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var logsView: TextView
    private var settingsDialog: AlertDialog? = null
    private lateinit var settingsColumn: LinearLayout

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isResumed || !isRunning) return
            updateStatusDetail()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private val logPollRunnable = object : Runnable {
        override fun run() {
            if (!isResumed || currentScreen != SCREEN_LOG) return
            refreshLogs()
            mainHandler.postDelayed(this, LOG_POLL_MS)
        }
    }

    private val hideMessage = Runnable { messageView.visibility = View.GONE }
    // Several pings finishing close together redraw the list once.
    private var redrawQueued = false
    private val redrawServers = Runnable { renderServers() }

    private val connectTimeout = Runnable {
        if (isConnecting) {
            isConnecting = false
            updateConnectionUi()
        }
    }

    private val realTestTimeout = Runnable {
        if (isRealTesting) {
            isRealTesting = false
            showMessage("The real test timed out.", isError = true)
            renderServers()
        }
    }

    private val vpnStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val running = intent?.getBooleanExtra(VpnStateBridge.EXTRA_RUNNING, false)
                ?: VpnStateBridge.isRunning(this@MainActivity)
            if (!running && isConnecting) showMessage("Couldn’t connect. Open Log for details.", isError = true)
            isConnecting = false
            isRunning = running
            mainHandler.removeCallbacks(connectTimeout)
            if (!running) {
                // Real delays describe the tunnel that just went away.
                realMap.clear()
                isRealTesting = false
                mainHandler.removeCallbacks(realTestTimeout)
            }
            updateConnectionUi()
            renderServers()
            if (currentScreen == SCREEN_LOG) refreshLogs()
        }
    }

    private val latencyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = applyRealResult()
    }

    private val trafficReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val traffic = Traffic.from(intent) ?: return
            if (!isRunning) return
            trafficView.text = "${traffic.speedText(this@MainActivity)}\n${traffic.totalText(this@MainActivity)}"
            trafficView.visibility = View.VISIBLE
        }
    }

    // ---- Lifecycle ---------------------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        loadProfileState()
        isRunning = VpnStateBridge.isRunning(this)

        setContentView(buildRootView())
        showScreen(savedInstanceState?.getInt(STATE_SCREEN) ?: SCREEN_HOME)
        updateProfileButton()
        parseInBackground()
        updateConnectionUi()

        // After a process kill or an update the watcher service may be gone: bring it back on a fresh launch.
        if (savedInstanceState == null && autoConnect.onUntrustedWifi) {
            runCatching { startForegroundService(BoxVpnService.watchIntent(this)) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIFICATIONS)
        }
        // Not again when the screen is restored, or reopened from Recents.
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
            handleSharedLinks(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSharedLinks(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_SCREEN, currentScreen)
    }

    override fun onStart() {
        super.onStart()
        listen(vpnStateReceiver, VpnStateBridge.ACTION_VPN_STATE_CHANGED)
        listen(latencyReceiver, RealLatency.ACTION_LATENCY_READY)
        listen(trafficReceiver, Traffic.ACTION)
    }

    private fun listen(receiver: BroadcastReceiver, action: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, IntentFilter(action), RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, IntentFilter(action))
        }
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        isRunning = VpnStateBridge.isRunning(this)
        if (isRunning) isConnecting = false
        // The notification's "Turn off" button changes this behind the UI's back.
        autoConnect = SecureStorage.getAutoConnect(this)
        autoPermissionView?.text = wifiAccessStatus()
        updateConnectionUi()
        renderSettings()
        if (!isRunning) realMap.clear() // the tunnel may have gone away while this screen was stopped
        renderServers()
        if (isRealTesting) applyRealResult() // the answer may have arrived while the app was in the background
        if (currentScreen == SCREEN_LOG) logPollRunnable.run()
    }

    override fun onPause() {
        isResumed = false
        mainHandler.removeCallbacks(logPollRunnable)
        mainHandler.removeCallbacks(tickRunnable)
        super.onPause()
    }

    override fun onStop() {
        runCatching { unregisterReceiver(vpnStateReceiver) }
        runCatching { unregisterReceiver(latencyReceiver) }
        runCatching { unregisterReceiver(trafficReceiver) }
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level < TRIM_MEMORY_UI_HIDDEN) return
        cachedInstalledApps = null
        // The log is read again on return; no point holding its styled text while hidden.
        if (currentScreen == SCREEN_LOG) {
            logsView.text = ""
            lastLogStamp = -1L
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        settingsDialog?.dismiss()
        pingExecutor.shutdownNow()
        workExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOCATION || requestCode == REQ_BACKGROUND_LOCATION) {
            autoPermissionView?.text = wifiAccessStatus()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN_PERMISSION && resultCode == RESULT_OK) startTunnel()
    }

    private fun pool(name: String, size: Int) =
        ThreadPoolExecutor(size, size, 10L, TimeUnit.SECONDS, LinkedBlockingQueue()) { r ->
            Thread(r, name).apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }

    // ---- Layout ------------------------------------------------------------------------------------

    private fun buildRootView(): View {
        val root = column()
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(i.left, i.top, i.right, i.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }

        frame = FrameLayout(this)
        home = buildHomeScreen()
        frame.addView(home)
        root.addView(frame, params(height = 0, weight = 1f))

        messageView = text(size = 13f).apply {
            setPadding(dp(24), dp(8), dp(24), dp(8))
            gravity = Gravity.CENTER
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        root.addView(messageView)
        return root
    }

    private fun showScreen(index: Int) {
        leaveAppPicker?.let { leave ->
            leaveAppPicker = null
            cachedInstalledApps = null
            leave()
        }
        screen?.let(frame::removeView)
        currentScreen = index
        screen = when (index) {
            SCREEN_SERVERS -> buildServersScreen()
            SCREEN_LOG -> buildLogScreen()
            SCREEN_APPS -> buildAppsScreen()
            else -> null
        }
        home.visibility = if (screen == null) View.VISIBLE else View.GONE
        screen?.let(frame::addView)
        mainHandler.removeCallbacks(logPollRunnable)
        if (index == SCREEN_SERVERS) renderServers()
        if (index == SCREEN_LOG) {
            lastLogStamp = -1L
            logPollRunnable.run()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (currentScreen != SCREEN_HOME) showScreen(SCREEN_HOME)
        else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private fun buildHomeScreen(): View {
        profileButton = button("") { showProfilesDialog() }.apply {
            maxLines = 1
            maxWidth = dp(120)
            ellipsize = TextUtils.TruncateAt.END
        }
        statusTitle = text(size = 16f, medium = true).apply {
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        statusDetail = text(size = 12f, color = R.color.muted).apply {
            gravity = Gravity.CENTER
            fontFeatureSettings = "tnum"
        }
        trafficView = text(size = 12f, color = R.color.muted).apply {
            gravity = Gravity.CENTER
            fontFeatureSettings = "tnum"
            visibility = View.INVISIBLE // keeps its space, so nothing jumps on connect
            minLines = 2
        }
        connectButton = button("Connect") { onConnectButton() }.apply { textSize = 16f }
        routeLine = text(size = 12f, color = R.color.muted)
        serverValue = text(size = 16f).apply {
            minHeight = dp(40)
            gravity = Gravity.CENTER_VERTICAL
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            background = touchable(null)
            isFocusable = true
            setOnClickListener { if (parsedNodes.isEmpty()) editLinks() else showScreen(SCREEN_SERVERS) }
        }
        val card = column(16).apply {
            background = rounded(R.color.card, 12)
            addView(serverValue, params())
            addView(row().apply {
                addView(button("Paste from clipboard") { pasteLinks() }, params(width = WRAP))
                addView(button("Edit") { editLinks() }, params(width = WRAP))
            })
        }
        val content = column(24).apply {
            addView(header("sing-box Lite", "Settings") { showSettingsDialog() }.apply {
                addView(profileButton, 1, params(width = WRAP))
            })
            addView(View(this@MainActivity), params(height = 0, weight = 1f))
            addView(connectButton, LinearLayout.LayoutParams(dp(176), dp(176)).apply { gravity = Gravity.CENTER_HORIZONTAL })
            addView(statusTitle, params(top = 20))
            addView(statusDetail, params(top = 4))
            addView(trafficView, params(top = 8))
            addView(View(this@MainActivity), params(height = 0, weight = 1f))
            addView(routeLine)
            addView(card, params(top = 4))
        }
        return ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        }
    }

    private fun buildAppsScreen(): View {
        val (view, leave) = buildAppPicker(
            perAppMode, selectedPackages, ::loadInstalledApps, { showScreen(SCREEN_HOME) }, ::savePerApp
        )
        leaveAppPicker = leave
        return view
    }

    private fun buildServersScreen(): View {
        serversSummary = text(size = 13f, color = R.color.muted)
        pingAllBtn = button("Ping all", ButtonKind.TEXT) { pingAllNodes() }
        realTestBtn = button("Real test", ButtonKind.TEXT) { runRealTest() }
        searchInput = field("", "Search servers").apply {
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) = renderServers()
            })
        }
        serverAdapter = ServerAdapter(
            this,
            latency = { latencyMap[latencyKey(it)] to realMap[latencyKey(it)] },
            onSelect = ::selectNode,
            onPing = ::pingNode
        )
        val serverList = ListView(this).apply {
            adapter = serverAdapter
            divider = null
            itemsCanFocus = true
            dividerHeight = 0
            clipToPadding = false
            setPadding(0, dp(8), 0, dp(8))
        }
        serversEmpty = text("No servers yet. Paste a share link to add one.", 15f, R.color.muted).apply {
            setPadding(0, dp(24), 0, 0)
        }
        // Four actions share one row, so they give up their side padding.
        val paste = button("Paste", ButtonKind.TEXT) { pasteLinks() }
        val edit = button("Edit links", ButtonKind.TEXT) { editLinks() }
        listOf(paste, edit, pingAllBtn, realTestBtn).forEach {
            it.textSize = 13f
            it.maxLines = 1
            it.setPadding(dp(4), 0, dp(4), 0)
        }
        return column().apply {
            setPadding(dp(24), dp(12), dp(24), 0)
            addView(header("Servers", "Done") { showScreen(SCREEN_HOME) })
            addView(row().apply {
                addView(paste, params(width = 0, weight = 1f))
                addView(edit, spaced())
                addView(pingAllBtn, spaced())
                addView(realTestBtn, spaced())
            })
            addView(serversSummary, params(top = 8))
            addView(searchInput, params(top = 8))
            addView(serversEmpty)
            addView(serverList, params(height = 0, weight = 1f))
        }
    }

    private fun spaced() = params(width = 0, weight = 1f).apply { marginStart = dp(6) }

    private fun buildLogScreen(): View {
        logsView = text(size = 12f, color = R.color.muted).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(16), dp(8), dp(16), dp(16))
        }
        logScroll = ScrollView(this).apply { addView(logsView) }
        return column().apply {
            addView(header("Log", "Done") { showScreen(SCREEN_HOME) }.apply { setPadding(dp(24), dp(12), dp(24), 0) })
            addView(row().apply {
                setPadding(dp(24), 0, dp(16), 0)
                addView(text("Warnings and errors", 13f, R.color.muted), params(width = 0, weight = 1f))
                addView(button("Copy") { copyLog() }, params(width = WRAP))
                addView(button("Clear") { clearLog() }, params(width = WRAP))
            })
            addView(logScroll, params(height = 0, weight = 1f))
        }
    }

    private fun showSettingsDialog() {
        settingsColumn = column().apply { setPadding(dp(8), 0, dp(8), 0) }
        settingsDialog = AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(ScrollView(this).apply { addView(settingsColumn) })
            .setPositiveButton("Done", null)
            .setOnDismissListener { settingsDialog = null }
            .showSecure()
        renderSettings()
    }

    private fun renderSettings() {
        if (settingsDialog == null) return // built when the dialog opens
        settingsColumn.removeAllViews()
        section("Profile: ${activeProfileName()}")
        setting("Per-app proxy", PerAppPrefs.summaryText(perAppMode, selectedPackages.size)) {
            settingsDialog?.dismiss()
            showScreen(SCREEN_APPS)
        }
        setting(
            "Bypass domains",
            if (bypassDomains.isEmpty()) "None" else "${bypassDomains.size} go direct"
        ) { editBypassDomains() }
        setting(
            "Strict security",
            if (strictTlsVerify) "Unencrypted and unverified servers are refused"
            else "Off: unencrypted and unverified servers are allowed",
            checked = strictTlsVerify
        ) { setStrictTls(!strictTlsVerify) }

        section("This phone")
        setting("Auto-connect", autoConnect.summary()) { editAutoConnect() }
        setting("LAN sharing", if (lanShare.enabled) "On, port ${lanShare.port}" else "Off") {
            showLanShareDialog(lanShare, ::saveLanShare)
        }
        setting("System kill switch", "Always-on VPN, in Android settings") {
            runCatching { startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) }
        }
        setting("Log", "Warnings and errors") {
            settingsDialog?.dismiss()
            showScreen(SCREEN_LOG)
        }
        setting("Wipe links and logs", "Removes the links of every profile") { confirmWipe() }
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()
        settingsColumn.addView(text("Version $version", 12f, R.color.muted).apply { setPadding(dp(16), dp(8), 0, 0) })
    }

    private fun section(title: String) {
        settingsColumn.addView(text(title, 14f, R.color.primary, medium = true).apply {
            setPadding(dp(4), dp(20), 0, dp(4))
            markAsHeading(this)
        })
    }

    private fun markAsHeading(view: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) view.isAccessibilityHeading = true
    }

    private fun setting(title: String, summary: String, checked: Boolean? = null, onClick: () -> Unit) {
        val item = row().apply {
            minimumHeight = dp(68)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = touchable(null)
            isFocusable = true
            setOnClickListener { onClick() }
            addView(column().apply {
                addView(text(title, 16f))
                addView(text(summary, 13f, R.color.muted))
            }, params(width = 0, weight = 1f))
            if (checked != null) {
                addView(Switch(this@MainActivity).apply {
                    isChecked = checked
                    isClickable = false
                    isFocusable = false
                    contentDescription = if (checked) "On" else "Off"
                })
            }
        }
        settingsColumn.addView(item, params())
    }

    // ---- Rendering ---------------------------------------------------------------------------------

    private fun showMessage(message: String, isError: Boolean = false) {
        mainHandler.removeCallbacks(hideMessage)
        messageView.text = message
        messageView.setTextColor(getColor(if (isError) R.color.error else R.color.ink))
        messageView.visibility = View.VISIBLE
        // Errors stay until something else happens; confirmations get out of the way.
        if (!isError) mainHandler.postDelayed(hideMessage, MESSAGE_MS)
    }

    private fun updateConnectionUi() {
        if (!isRunning) connectedSince = 0L
        else if (connectedSince == 0L) connectedSince = VpnStateBridge.runningSince(this)

        statusTitle.text = when {
            isRunning -> "Connected"
            isConnecting -> "Connecting…"
            else -> "Not connected"
        }
        if (!isRunning) trafficView.visibility = View.INVISIBLE
        updateStatusDetail()
        updateRoute()
        updateConnectButton()
        mainHandler.removeCallbacks(tickRunnable)
        if (isRunning && isResumed) mainHandler.postDelayed(tickRunnable, 1000L)
    }

    private fun updateStatusDetail() {
        statusDetail.text = when {
            isRunning && connectedSince > 0L -> {
                val s = ((System.currentTimeMillis() - connectedSince) / 1000).coerceAtLeast(0)
                "For %02d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
            }
            isRunning -> "Traffic goes through your server"
            isConnecting -> "Setting up the tunnel"
            parsedNodes.isEmpty() && !isParsing -> "Tap the button to paste a share link"
            else -> ""
        }
    }

    private fun updateRoute() {
        val route = mutableListOf<String>()
        when (perAppMode) {
            PerAppMode.ALL -> {}
            PerAppMode.INCLUDE -> route += "Per-app: only ${selectedPackages.size} chosen apps"
            PerAppMode.EXCLUDE -> route += "Per-app: all except ${selectedPackages.size}"
        }
        if (bypassDomains.isNotEmpty()) route += "${bypassDomains.size} domains go direct"
        if (isRunning && lanShare.enabled) {
            val lan = LanShare.localAddresses().joinToString { "$it:${lanShare.port}" }
            if (lan.isNotEmpty()) route += "Sharing on $lan"
        }
        routeLine.text = route.joinToString("\n")
        routeLine.visibility = if (route.isEmpty()) View.GONE else View.VISIBLE

        val node = if (parsedNodes.size == 1) parsedNodes[0] else parsedNodes.firstOrNull { it.tag == selectedNodeTag }
        serverValue.text = when {
            isParsing && parsedNodes.isEmpty() -> "Loading…"
            parsedNodes.isEmpty() -> "No node"
            node != null -> "${node.protocol} · ${node.displayName}  ›"
            else -> "Auto · fastest of ${parsedNodes.size}  ›"
        }
    }

    private fun updateConnectButton() {
        val active = isRunning || isConnecting
        connectButton.isEnabled = active || parsedNodes.isNotEmpty() || !isParsing
        connectButton.text = if (active) "Disconnect" else "Connect"
        connectButton.setTextColor(getColor(if (isRunning) R.color.on_primary else R.color.on_tint))
        connectButton.background = touchable(rounded(if (isRunning) R.color.primary else R.color.tint, 88), 88)
        if (!active) updateStatusDetail()
    }

    private fun renderServers() {
        mainHandler.removeCallbacks(redrawServers)
        redrawQueued = false
        if (currentScreen != SCREEN_SERVERS) return
        val many = parsedNodes.size > SEARCH_THRESHOLD
        searchInput.visibility = if (many) View.VISIBLE else View.GONE
        serverAdapter.submit(parsedNodes, selectedNodeTag, if (many) searchInput.text.toString() else "")

        val none = parsedNodes.isEmpty()
        serversEmpty.visibility = if (none && !isParsing) View.VISIBLE else View.GONE
        val skipped = if (skippedLinks > 0) ", $skippedLinks links skipped" else ""
        serversSummary.text = when {
            isParsing && none -> "Loading servers…"
            parsedNodes.size == 1 -> "1 server$skipped"
            else -> "${parsedNodes.size} servers$skipped"
        }
        pingAllBtn.isEnabled = !none && pendingPings == 0
        pingAllBtn.text = if (pendingPings > 0) "$pendingPings left" else "Ping all"
        realTestBtn.isEnabled = !none && !isRealTesting
        realTestBtn.text = if (isRealTesting) "Testing…" else "Real test"
    }

    // ---- Links and nodes ---------------------------------------------------------------------------

    private fun parseInBackground() {
        val input = shareInput
        val strict = strictTlsVerify
        val generation = parseGeneration.incrementAndGet()
        isParsing = true
        renderServers()
        updateRoute()
        updateConnectButton()
        workExecutor.execute {
            val result = runCatching { ConfigGenerator.summarize(input, strict) }.getOrDefault(emptyList<NodeSummary>() to 0)
            mainHandler.post {
                if (parseGeneration.get() == generation) applyParsed(result.first, result.second)
            }
        }
    }

    private fun applyParsed(nodes: List<NodeSummary>, skipped: Int) {
        isParsing = false
        parsedNodes = nodes
        skippedLinks = skipped
        val validKeys = nodes.mapTo(HashSet()) { latencyKey(it) }
        latencyMap.keys.retainAll(validKeys)
        realMap.keys.retainAll(validKeys)
        if (selectedNodeTag != null && nodes.none { it.tag == selectedNodeTag }) {
            selectedNodeTag = null
            SecureStorage.setSelectedNodeTag(this, null)
        }
        renderServers()
        updateRoute()
        updateConnectButton()
    }

    private fun saveLinks(text: String) {
        val changed = text.trim() != shareInput
        shareInput = text.trim()
        if (!SecureStorage.saveLinks(this, shareInput)) {
            showMessage("Couldn’t save the links. Try saving them again.", isError = true)
        } else {
            messageView.visibility = View.GONE
            // Otherwise a removed server would carry traffic until the next reconnect.
            if (changed) reloadTunnel()
        }
        parseInBackground()
    }

    private fun editLinks() = showLinksDialog(shareInput, ::clipboardText, ::saveLinks)

    private fun clipboardText(): String? =
        getSystemService(ClipboardManager::class.java)?.primaryClip
            ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            .also { if (it == null) Toast.makeText(this, "The clipboard is empty.", Toast.LENGTH_SHORT).show() }

    private fun pasteLinks(onFailed: () -> Unit = {}) {
        val clip = clipboardText() ?: return onFailed()
        summarizeAsync(clip) { if (!addLinks(clip, "The clipboard", it)) onFailed() }
    }

    /** Parses off the UI thread. The result is dropped if the screen or the profile has changed. */
    private fun summarizeAsync(input: String, done: (List<NodeSummary>) -> Unit) {
        val strict = strictTlsVerify
        val profile = activeProfileId
        workExecutor.execute {
            val nodes = runCatching { ConfigGenerator.summarize(input, strict).first }.getOrDefault(emptyList())
            mainHandler.post {
                if (!isFinishing && !isDestroyed && profile == activeProfileId) done(nodes)
            }
        }
    }

    /** Returns false when nothing was added. */
    private fun addLinks(clip: String, source: String, nodes: List<NodeSummary>): Boolean {
        if (nodes.isEmpty()) {
            val why = if (strictTlsVerify) " Strict security refuses unencrypted and unverified servers." else ""
            showMessage("$source has no usable server link.$why", isError = true)
            return false
        }
        // A Base64 subscription is only decoded when it is the whole input, so it cannot be appended to.
        if (shareInput.isNotEmpty() && ("://" !in clip || "://" !in shareInput)) {
            showMessage("A subscription blob can’t be added to other links. Use Edit links to replace them.", isError = true)
            return false
        }
        saveLinks(if (shareInput.isEmpty()) clip else "$shareInput\n$clip")
        return true
    }

    /** A tapped or shared link. Any web page can send one, so the user sees the servers before they are saved. */
    private fun handleSharedLinks(intent: Intent) {
        val raw = when (intent.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_SEND -> intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            else -> return
        }?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (raw.length > MAX_SHARED_CHARS) {
            showMessage("The shared text is too long. Use Edit links instead.", isError = true)
            return
        }
        // Drop any text around the links; without one, it may be a Base64 subscription.
        val found = raw.lines().mapNotNull { line -> SHARE_LINK.find(line)?.let { line.substring(it.range.first).trim() } }
        val links = if (found.isEmpty()) raw else found.joinToString("\n")

        summarizeAsync(links) { confirmSharedLinks(links, it) }
    }

    private fun confirmSharedLinks(links: String, nodes: List<NodeSummary>) {
        if (nodes.isEmpty()) {
            addLinks(links, "The shared text", nodes) // shows why nothing can be added
            return
        }
        val saved = shareInput.lines().mapTo(HashSet()) { it.trim() }
        if (links.lines().all { it.trim() in saved }) {
            showMessage("Already in this profile.")
            return
        }
        val names = nodes.take(5).joinToString("\n\n") { "${it.displayName}\n${it.protocol}  ${it.server}:${it.port}" }
        val more = if (nodes.size > 5) "\n\nand ${nodes.size - 5} more" else ""
        AlertDialog.Builder(this)
            .setTitle("Add to “${activeProfileName()}”?")
            .setMessage("Only add servers from a source you trust.\n\n$names$more")
            .setPositiveButton("Add") { _, _ ->
                if (addLinks(links, "The shared text", nodes)) showScreen(SCREEN_SERVERS)
            }
            .setNegativeButton("Cancel", null)
            .showSecure()
    }

    private fun selectNode(tag: String?) {
        selectedNodeTag = tag
        SecureStorage.setSelectedNodeTag(this, tag)
        val name = tag?.let(ConfigGenerator::displayName) ?: "Auto"
        if (isRunning) {
            startService(BoxVpnService.reloadIntent(this, strictTlsVerify, tag))
            showMessage("Switching to $name")
        }
        renderServers()
        updateRoute()
    }

    private fun latencyKey(node: NodeSummary) = "${node.tag}|${node.server}:${node.port}"

    // ---- Connecting --------------------------------------------------------------------------------

    private fun onConnectButton() {
        when {
            isRunning || isConnecting -> {
                isConnecting = false
                mainHandler.removeCallbacks(connectTimeout)
                startService(BoxVpnService.stopIntent(this))
                updateConnectionUi()
            }
            parsedNodes.isEmpty() && !isParsing -> {
                pasteLinks(onFailed = ::editLinks)
            }
            else -> connect()
        }
    }

    private fun connect() {
        // An edit that is still being parsed is finished here, so that the check sees the current links.
        if (isParsing) {
            parseGeneration.incrementAndGet()
            val (nodes, skipped) = runCatching { ConfigGenerator.summarize(shareInput, strictTlsVerify) }
                .getOrDefault(emptyList<NodeSummary>() to 0)
            applyParsed(nodes, skipped)
        }
        if (parsedNodes.isEmpty()) {
            showMessage("No valid vless, hy2, tuic, trojan, ss or anytls links found.", isError = true)
            return
        }
        val permission = VpnService.prepare(this)
        if (permission != null) {
            @Suppress("DEPRECATION")
            startActivityForResult(permission, REQ_VPN_PERMISSION)
        } else {
            startTunnel()
        }
    }

    private fun startTunnel() {
        messageView.visibility = View.GONE
        startForegroundService(
            BoxVpnService.startIntent(this, strictTlsVerify, selectedNodeTag, perAppMode, selectedPackages)
        )
        if (!isRunning) {
            isConnecting = true
            mainHandler.removeCallbacks(connectTimeout)
            mainHandler.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
            updateConnectionUi()
        }
    }

    // ---- Latency -----------------------------------------------------------------------------------

    private fun pingNode(node: NodeSummary) {
        if (node.usesUdp) {
            showMessage("${node.protocol} runs over UDP, which a ping can’t measure. Connect, then use Real test.")
            return
        }
        val generation = pingGeneration.get()
        val network = physicalNetwork()
        pingExecutor.execute {
            val ms = measureTcpPingMs(node, network)
            mainHandler.post {
                if (pingGeneration.get() != generation) return@post
                latencyMap[latencyKey(node)] = ms
                renderServers()
            }
        }
    }

    private fun pingAllNodes() {
        if (pendingPings > 0) return
        val targets = parsedNodes.filter { !it.usesUdp }
        if (targets.isEmpty()) {
            showMessage("These servers use UDP, which a ping can’t measure. Connect, then use Real test.")
            return
        }
        val generation = pingGeneration.get()
        val network = physicalNetwork()
        pendingPings = targets.size
        renderServers()
        for (node in targets) {
            pingExecutor.execute {
                if (pingGeneration.get() != generation) return@execute
                val ms = measureTcpPingMs(node, network)
                mainHandler.post {
                    if (pingGeneration.get() != generation) return@post
                    latencyMap[latencyKey(node)] = ms
                    pendingPings--
                    if (pendingPings == 0) {
                        sortByLatency()
                        renderServers()
                    } else {
                        // Not re-posted while one is queued: a steady stream of results must still be shown.
                        if (!redrawQueued) {
                            redrawQueued = true
                            mainHandler.postDelayed(redrawServers, 200L)
                        }
                    }
                }
            }
        }
    }

    private fun sortByLatency() {
        parsedNodes = parsedNodes.sortedBy {
            val key = latencyKey(it)
            val ms = realMap[key]?.takeIf { v -> v > 0 } ?: latencyMap[key]
            when {
                ms == null -> Int.MAX_VALUE - 1
                ms < 0 -> Int.MAX_VALUE
                else -> ms
            }
        }
    }

    private fun measureTcpPingMs(node: NodeSummary, network: Network?): Int =
        runCatching {
            val address = network?.getByName(node.server)?.let { InetSocketAddress(it, node.port) }
                ?: InetSocketAddress(node.server, node.port)
            val start = SystemClock.elapsedRealtime()
            Socket().use {
                network?.bindSocket(it)
                it.connect(address, 3000)
            }
            (SystemClock.elapsedRealtime() - start).toInt().coerceAtLeast(1)
        }.getOrDefault(-1)

    /** While connected this app is inside the VPN, so pings are bound to the physical network instead. */
    private fun physicalNetwork(): Network? {
        if (!isRunning) return null
        val cm = getSystemService(ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        return cm.allNetworks
            .mapNotNull { net -> cm.getNetworkCapabilities(net)?.let { net to it } }
            .filter { (_, caps) ->
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            }
            .maxByOrNull { (_, caps) ->
                (if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 2 else 0) +
                    (if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) 1 else 0)
            }?.first
    }

    private fun runRealTest() {
        if (isRealTesting) return
        if (!isRunning) {
            showMessage("Connect first. The real test measures delay through the tunnel.", isError = true)
            return
        }
        isRealTesting = true
        realTestStartedAt = System.currentTimeMillis()
        showMessage(
            if (parsedNodes.size > 1 && selectedNodeTag != null) "Testing the current server. Choose Auto to test all."
            else "Testing delay through the tunnel…"
        )
        renderServers()
        startService(BoxVpnService.urlTestIntent(this))
        mainHandler.removeCallbacks(realTestTimeout)
        mainHandler.postDelayed(realTestTimeout, REAL_TEST_TIMEOUT_MS)
    }

    private fun applyRealResult() {
        if (!isRealTesting) return
        val result = RealLatency.read(this) ?: return
        if (result.timeMs < realTestStartedAt) return // an earlier run's answer
        mainHandler.removeCallbacks(realTestTimeout)
        isRealTesting = false
        if (result.error != null) {
            showMessage("Real test: ${result.error}", isError = true)
            renderServers()
            return
        }
        // With one node pinned, the core has a single outbound called "proxy".
        val pinned = if (parsedNodes.size == 1) parsedNodes[0].tag else selectedNodeTag
        var answered = 0
        var pinnedMs: Int? = null
        for (node in parsedNodes) {
            val ms = result.delays[node.tag] ?: (if (node.tag == pinned) result.delays["proxy"] else null) ?: continue
            realMap[latencyKey(node)] = ms
            if (node.tag == pinned) pinnedMs = ms
            if (ms > 0) answered++
        }
        if (answered > 0) sortByLatency()
        showMessage(
            when {
                pinned == null -> "$answered of ${parsedNodes.size} servers answered."
                pinnedMs != null && pinnedMs > 0 -> "Delay through the tunnel: $pinnedMs ms."
                else -> "The server didn’t answer through the tunnel."
            },
            isError = answered == 0
        )
        renderServers()
    }

    // ---- Profiles ----------------------------------------------------------------------------------

    private fun loadProfileState() {
        // Links first: they decide which of the saved settings still apply.
        shareInput = SecureStorage.loadLinks(this)
        val state = SecureStorage.loadProfiles(this)
        profiles = state.profiles
        activeProfileId = state.activeId
        val settings = SecureStorage.loadSettings(this)
        strictTlsVerify = settings.strictTlsVerify
        selectedNodeTag = settings.selectedNodeTag
        perAppMode = settings.perAppMode
        selectedPackages = settings.perAppPackages
        bypassDomains = settings.bypassDomains
        lanShare = settings.lanShare
        autoConnect = settings.autoConnect
    }

    private fun activeProfileName(): String =
        profiles.firstOrNull { it.id == activeProfileId }?.name ?: SecureStorage.DEFAULT_PROFILE_NAME

    private fun updateProfileButton() {
        profileButton.text = "${activeProfileName()}  ▾"
        profileButton.contentDescription = "Profile: ${activeProfileName()}. Change profile"
    }

    private fun showProfilesDialog() {
        val names = profiles.map { it.name }.toTypedArray()
        val dialog = AlertDialog.Builder(this)
            .setTitle("Profiles")
            .setSingleChoiceItems(names, profiles.indexOfFirst { it.id == activeProfileId }) { d, which ->
                d.dismiss()
                switchProfile(profiles[which].id)
            }
            .setPositiveButton("New profile") { _, _ -> promptProfileName(null) }
            .setNeutralButton("Edit current") { _, _ ->
                profiles.firstOrNull { it.id == activeProfileId }?.let(::showProfileActions)
            }
            .showSecure()
        dialog.listView.setOnItemLongClickListener { _, _, position, _ ->
            dialog.dismiss()
            profiles.getOrNull(position)?.let(::showProfileActions)
            true
        }
    }

    private fun showProfileActions(profile: Profile) {
        AlertDialog.Builder(this)
            .setTitle(profile.name)
            .setItems(arrayOf("Rename", "Delete")) { _, which ->
                if (which == 0) promptProfileName(profile) else confirmDeleteProfile(profile)
            }
            .setNegativeButton("Cancel", null)
            .showSecure()
    }

    private fun promptProfileName(existing: Profile?) {
        val input = field(existing?.name.orEmpty(), "Profile name")
        input.setSelection(input.text.length)
        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "New profile" else "Rename profile")
            .setView(column().apply {
                setPadding(dp(20), dp(12), dp(20), 0)
                addView(input)
            })
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString()
                if (existing == null) {
                    val created = SecureStorage.addProfile(this, name)
                    if (created == null) {
                        showMessage("You can have up to ${SecureStorage.MAX_PROFILES} profiles.", isError = true)
                    } else {
                        profiles = profiles + created
                        switchProfile(created.id)
                    }
                } else {
                    SecureStorage.renameProfile(this, existing.id, name)
                    profiles = SecureStorage.loadProfiles(this).profiles
                    updateProfileButton()
                    renderSettings()
                }
            }
            .setNegativeButton("Cancel", null)
            .showSecure()
    }

    private fun confirmDeleteProfile(profile: Profile) {
        if (profiles.size <= 1) {
            showMessage("You can’t delete your only profile. Use Wipe to clear its links.", isError = true)
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Delete “${profile.name}”?")
            .setMessage("Its links and settings are removed too.")
            .setPositiveButton("Delete") { _, _ ->
                val wasActive = profile.id == activeProfileId
                if (SecureStorage.deleteProfile(this, profile.id) != null) {
                    if (wasActive) {
                        onProfileChanged()
                    } else {
                        profiles = SecureStorage.loadProfiles(this).profiles
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .showSecure()
    }

    private fun switchProfile(id: String) {
        if (id == activeProfileId || !SecureStorage.setActiveProfile(this, id)) return
        onProfileChanged()
    }

    private fun onProfileChanged() {
        loadProfileState()
        pingGeneration.incrementAndGet()
        pendingPings = 0
        isRealTesting = false
        mainHandler.removeCallbacks(realTestTimeout)
        latencyMap.clear()
        realMap.clear()
        parsedNodes = emptyList() // the old profile's servers must not stay selectable
        skippedLinks = 0
        updateProfileButton()
        renderSettings()
        parseInBackground()

        val name = activeProfileName()
        when {
            !isRunning -> showMessage("Profile: $name")
            shareInput.isBlank() -> {
                startService(BoxVpnService.stopIntent(this))
                showMessage("“$name” has no links, so the VPN was disconnected.", isError = true)
            }
            else -> {
                startService(BoxVpnService.reloadIntent(this, strictTlsVerify, null))
                showMessage("Switching to “$name”")
            }
        }
    }

    // ---- Settings ----------------------------------------------------------------------------------

    private fun reloadTunnel() {
        if (isRunning && shareInput.isNotBlank()) {
            startService(BoxVpnService.reloadIntent(this, strictTlsVerify, selectedNodeTag))
        }
    }

    private fun setStrictTls(checked: Boolean) {
        strictTlsVerify = checked
        SecureStorage.setStrictTlsVerify(this, checked)
        renderSettings()
        parseInBackground()
        showMessage(
            if (checked) "Strict security on. Reconnect to apply."
            else "Unencrypted and unverified servers allowed. Reconnect to apply.",
            isError = !checked
        )
    }

    private fun savePerApp(mode: PerAppMode, packages: Set<String>) {
        perAppMode = mode
        selectedPackages = packages
        PerAppPrefs.saveSettings(this, mode, packages)
        updateRoute()
        if ((isRunning || isConnecting) && parsedNodes.isNotEmpty()) {
            // A reload opens a new TUN before the old one is closed, so nothing goes out directly
            // meanwhile. A start that is still in progress has to be redone instead.
            if (isRunning) reloadTunnel() else startTunnel()
            showMessage("Applying app routing…")
        } else {
            showMessage("App routing saved.")
        }
    }

    private fun loadInstalledApps(deliver: (List<InstalledAppInfo>) -> Unit) {
        cachedInstalledApps?.let { return deliver(it) }
        workExecutor.execute {
            val apps = PerAppPrefs.loadInstalledApps(applicationContext)
            mainHandler.post {
                cachedInstalledApps = apps
                deliver(apps)
            }
        }
    }

    private fun editBypassDomains() = showBypassDialog(bypassDomains) { text ->
        val result = BypassDomains.parse(text)
        bypassDomains = result.domains
        SecureStorage.setBypassDomains(this, bypassDomains)
        reloadTunnel()
        renderSettings()
        updateRoute()
        if (result.invalid.isEmpty()) {
            showMessage("Bypass domains saved.")
        } else {
            val shown = result.invalid.take(3).joinToString()
            showMessage("Saved ${bypassDomains.size}. Ignored ${result.invalid.size} invalid: $shown", isError = true)
        }
    }

    private fun editAutoConnect() {
        autoPermissionView = showAutoConnectDialog(
            autoConnect,
            onRequestAccess = ::requestWifiNameAccess,
            onSave = ::saveAutoConnect,
            onDismiss = { autoPermissionView = null }
        )
    }

    private fun requestWifiNameAccess() {
        when {
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED ->
                requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), REQ_LOCATION)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED ->
                requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), REQ_BACKGROUND_LOCATION)
            else -> Toast.makeText(this, "Already allowed.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun saveAutoConnect(updated: AutoConnect) {
        SecureStorage.setAutoConnect(this, updated)
        autoConnect = updated
        renderSettings()
        if (updated.onUntrustedWifi) {
            startForegroundService(BoxVpnService.watchIntent(this))
        } else {
            startService(BoxVpnService.autoSyncIntent(this))
        }
        when {
            updated.isOff -> showMessage("Auto-connect is off.")
            VpnService.prepare(this) != null ->
                showMessage("Connect once by hand so Android grants VPN permission. Auto-connect needs it.", isError = true)
            shareInput.isBlank() -> showMessage("Add a server first so auto-connect has one to use.", isError = true)
            else -> showMessage("Auto-connect saved.")
        }
    }

    private fun saveLanShare(share: LanShare) {
        if (runCatching { SecureStorage.setLanShare(this, share) }.isFailure) {
            showMessage("Couldn’t save LAN sharing settings.", isError = true)
            return
        }
        lanShare = share
        reloadTunnel()
        renderSettings()
        updateRoute()
        val open = share.enabled && !share.requireAuth
        showMessage(
            if (open) "Saved. Anyone on this network can use your VPN." else "LAN sharing saved.",
            isError = open
        )
    }

    private fun confirmWipe() {
        AlertDialog.Builder(this)
            .setTitle("Wipe links and logs?")
            .setMessage("This removes the links of every profile and clears the log. It can’t be undone.")
            .setPositiveButton("Wipe") { _, _ ->
                SecureStorage.wipeAllLinks(this)
                RealLatency.clear(this)
                shareInput = ""
                selectedNodeTag = null
                latencyMap.clear()
                realMap.clear()
                parseInBackground()
                clearLog()
                showMessage("Links and logs wiped.")
            }
            .setNegativeButton("Cancel", null)
            .showSecure()
    }

    // ---- Log ---------------------------------------------------------------------------------------

    private fun refreshLogs() {
        if (currentScreen == SCREEN_LOG) workExecutor.execute {
        val file = VpnStateBridge.logFile(this)
        val stamp = if (file.exists()) (file.lastModified() xor (file.length() shl 16)) else 0L
        if (stamp == lastLogStamp) return@execute
        lastLogStamp = stamp
        val lines = VpnStateBridge.readRecentLogs(this)
        mainHandler.post { showLogs(lines) }
        }
    }

    private fun showLogs(lines: List<String>) {
        if (currentScreen != SCREEN_LOG) return
        val atEnd = !logScroll.canScrollVertically(1)
        val styled = SpannableStringBuilder()
        for (line in lines) {
            val start = styled.length
            styled.append(line).append('\n')
            val color = when {
                line.startsWith("ERROR") || line.startsWith("FATAL") || line.startsWith("PANIC") -> R.color.error
                line.startsWith("WARN") -> R.color.warn
                else -> null
            }
            color?.let {
                styled.setSpan(ForegroundColorSpan(getColor(it)), start, styled.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        logsView.text = if (lines.isEmpty()) "Nothing logged yet." else styled
        if (atEnd) logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun copyLog() {
        val lines = VpnStateBridge.readRecentLogs(this)
        if (lines.isEmpty()) return
        getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText("log", lines.joinToString("\n")))
        Toast.makeText(this, "Log copied", Toast.LENGTH_SHORT).show()
    }

    private fun clearLog() {
        VpnStateBridge.clearLogs(this)
        lastLogStamp = -1L
        refreshLogs()
    }
}
