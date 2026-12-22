package com.example.singboxlite

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.RadioButton
import android.widget.RadioGroup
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
import com.example.singboxlite.config.WifiNames
import com.example.singboxlite.vpn.BoxVpnService
import com.example.singboxlite.vpn.RealLatency
import com.example.singboxlite.vpn.VpnStateBridge
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : Activity() {

    companion object {
        private const val REQ_VPN_PERMISSION = 1001
        private const val REQ_POST_NOTIFICATIONS = 1002
        private const val REQ_LOCATION = 1003
        private const val REQ_BACKGROUND_LOCATION = 1004
        private const val REAL_TEST_TIMEOUT_MS = 90_000L
        private const val LOG_POLL_MS = 2000L
        private const val PARSE_DEBOUNCE_MS = 250L

        // Material 3 baseline (default) dark purple scheme.
        private const val BG = 0xFF141218.toInt()
        private const val SURFACE = 0xFF211F26.toInt()
        private const val SELECTED_BG = 0xFF332D41.toInt()
        private const val BORDER_MUTED = 0xFF49454F.toInt()
        private const val ACCENT_PURPLE = 0xFFD0BCFF.toInt()
        private const val TEXT_PRIMARY = 0xFFE6E0E9.toInt()
        private const val TEXT_SECONDARY = 0xFFCAC4D0.toInt()
        private const val ERROR_RED = 0xFFF2B8B5.toInt()
        private const val PING_GREEN = 0xFF6FBF8F.toInt()
        private const val PING_AMBER = 0xFFD6B25E.toInt()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    // Up to six parallel pings; idle threads exit instead of living as long as the Activity.
    private val ioExecutor: ExecutorService = ThreadPoolExecutor(6, 6, 10L, TimeUnit.SECONDS, LinkedBlockingQueue()) { r ->
        Thread(r, "sb-ui-io").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }
    private val destroyed = AtomicBoolean(false)
    private var isResumed = false
    private var lastLogStamp: Long = -1L
    private var linksDirty = false
    @Volatile
    private var cachedInstalledApps: List<InstalledAppInfo>? = null

    private var shareInput: String = ""
    private var strictTlsVerify: Boolean = true
    private var selectedNodeTag: String? = null
    private var perAppMode: PerAppMode = PerAppMode.ALL
    private var selectedPackages: Set<String> = emptySet()
    private var bypassDomains: List<String> = emptyList()
    private var isRunning: Boolean = false
    private var lanShare = LanShare()
    private var parsedNodes: List<NodeSummary> = emptyList()
    private val latencyMap = mutableMapOf<String, Int>()
    private var isPingingAll: Boolean = false
    private val realMap = mutableMapOf<String, Int>()
    private var isRealTesting: Boolean = false
    private var realTestStartedAt: Long = 0L
    private var profiles: List<Profile> = emptyList()
    private var activeProfileId: String = ""
    private var autoConnect = AutoConnect()
    private var autoPermissionView: TextView? = null

    private lateinit var linkInput: EditText
    private lateinit var bannerView: TextView
    private lateinit var connectBtn: Button
    private lateinit var profileNameView: TextView
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var statusTimer: TextView
    private var connectedSince = 0L
    private var lanAddressText = ""
    private lateinit var realTestBtn: Button
    private lateinit var nodesHeaderRow: LinearLayout
    private lateinit var nodesTitleView: TextView
    private lateinit var pingAllBtn: Button
    private lateinit var nodesContainer: LinearLayout
    private lateinit var logsView: TextView

    // Bumped by every parse; a background result that is no longer the newest one is dropped.
    private val parseGeneration = AtomicInteger(0)

    private val parseRunnable = Runnable {
        if (!destroyed.get()) {
            reparseNodesInBackground()
        }
    }

    private val logPollRunnable = object : Runnable {
        override fun run() {
            if (!isResumed || destroyed.get()) return
            refreshLogs()
            mainHandler.postDelayed(this, LOG_POLL_MS)
        }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isResumed || destroyed.get()) return
            updateTimer()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private val vpnStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            isRunning = intent?.getBooleanExtra(VpnStateBridge.EXTRA_RUNNING, false)
                ?: VpnStateBridge.isRunning(this@MainActivity)
            updateConnectionUi()
            refreshLogs()
            if (!isRunning && (realMap.isNotEmpty() || isRealTesting)) {
                // Real delays describe the tunnel that just went away.
                realMap.clear()
                isRealTesting = false
                mainHandler.removeCallbacks(realTestTimeout)
                renderNodeList()
            }
        }
    }

    private val latencyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            applyRealResult()
        }
    }

    private val realTestTimeout = Runnable {
        if (isRealTesting) {
            isRealTesting = false
            setBanner("The real test timed out.", isError = true)
            renderNodeList()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        @Suppress("DEPRECATION")
        window.navigationBarColor = SURFACE

        // Links first: an unreadable (lost Keystore key) set of links also clears the selected node.
        shareInput = SecureStorage.loadLinks(this)
        val profileState = SecureStorage.loadProfiles(this)
        profiles = profileState.profiles
        activeProfileId = profileState.activeId
        val settings = SecureStorage.loadSettings(this)
        autoConnect = settings.autoConnect
        strictTlsVerify = settings.strictTlsVerify
        selectedNodeTag = settings.selectedNodeTag
        perAppMode = settings.perAppMode
        selectedPackages = settings.perAppPackages
        bypassDomains = settings.bypassDomains
        lanShare = settings.lanShare
        isRunning = VpnStateBridge.isRunning(this)

        setContentView(buildRootView())
        reparseNodes(initial = true)
        updateConnectionUi()
        refreshLogs()

        // After a process kill or an update the watcher service may be gone: bring it back on a fresh launch.
        if (savedInstanceState == null && autoConnect.onUntrustedWifi) {
            runCatching { startForegroundService(BoxVpnService.watchIntent(this)) }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIFICATIONS)
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(VpnStateBridge.ACTION_VPN_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(vpnStateReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(vpnStateReceiver, filter)
        }
        val latencyFilter = IntentFilter(RealLatency.ACTION_LATENCY_READY)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(latencyReceiver, latencyFilter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(latencyReceiver, latencyFilter)
        }
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        isRunning = VpnStateBridge.isRunning(this)
        updateConnectionUi()
        refreshLogs()
        // The notification's "Turn off" button changes this behind the UI's back.
        autoConnect = SecureStorage.getAutoConnect(this)
        autoPermissionView?.text = wifiAccessStatus()
        if (isRealTesting) applyRealResult() // the answer may have arrived while the app was in the background
        mainHandler.removeCallbacks(logPollRunnable)
        mainHandler.postDelayed(logPollRunnable, LOG_POLL_MS)
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.post(tickRunnable)
    }

    override fun onPause() {
        isResumed = false
        mainHandler.removeCallbacks(logPollRunnable)
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.removeCallbacks(parseRunnable)
        persistLinksIfDirty()
        super.onPause()
    }

    override fun onStop() {
        runCatching { unregisterReceiver(vpnStateReceiver) }
        runCatching { unregisterReceiver(latencyReceiver) }
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            latencyMap.clear()
            realMap.clear()
            cachedInstalledApps = null
        }
    }

    override fun onDestroy() {
        destroyed.set(true)
        mainHandler.removeCallbacksAndMessages(null)
        ioExecutor.shutdownNow()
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
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN_PERMISSION && resultCode == RESULT_OK) {
            startTunnel()
        }
    }

    private fun persistLinksIfDirty() {
        if (!linksDirty) return
        linksDirty = false
        SecureStorage.saveLinks(this, shareInput)
    }

    private fun latencyKey(node: NodeSummary): String = "${node.tag}|${node.server}:${node.port}"

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun roundedBox(fillColor: Int, strokeColor: Int, strokeDp: Int = 1, radiusDp: Int = 10): GradientDrawable =
        GradientDrawable().apply {
            setColor(fillColor)
            setStroke(dp(strokeDp), strokeColor)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun buildRootView(): View {
        @Suppress("DEPRECATION")
        window.statusBarColor = SURFACE
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(SURFACE)
        }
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

        // App bar: title and the overflow menu that holds every setting
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(SURFACE)
            setPadding(dp(16), dp(4), dp(4), dp(4))
        }
        bar.addView(
            label("sing-box Lite", 20f, TEXT_PRIMARY).apply { setTypeface(null, Typeface.BOLD) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        val menuBtn = Button(this).apply {
            text = "⋮"
            textSize = 24f
            background = null
            setTextColor(TEXT_PRIMARY)
            minWidth = 0
            minimumWidth = dp(48)
            contentDescription = "Menu"
            setOnClickListener { showOverflowMenu(this) }
        }
        bar.addView(menuBtn)
        root.addView(bar)

        // Home: profile, status, links
        val home = column(BG)
        profileNameView = label(activeProfileName(), 16f, TEXT_PRIMARY).apply {
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val profileCard = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBox(SURFACE, BORDER_MUTED, radiusDp = 12)
            setPadding(dp(16), dp(12), dp(14), dp(12))
            setOnClickListener { showProfilesDialog() }
            addView(
                LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(label("PROFILE", 11f, TEXT_SECONDARY))
                    addView(profileNameView)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(label("▾", 18f, TEXT_SECONDARY))
        }
        home.addView(profileCard, marginParams())

        statusTitle = label("", 22f, TEXT_PRIMARY).apply {
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        statusDetail = label("", 13f, TEXT_SECONDARY).apply {
            gravity = Gravity.CENTER
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        statusTimer = label("", 14f, TEXT_SECONDARY).apply {
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
        }
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = roundedBox(SURFACE, BORDER_MUTED, radiusDp = 12)
            setPadding(dp(16), dp(20), dp(16), dp(20))
            addView(statusTitle, marginParams())
            addView(statusDetail, marginParams(top = 4))
            addView(statusTimer, marginParams(top = 6))
        }
        home.addView(statusCard, marginParams(top = 12))

        linkInput = EditText(this).apply {
            hint = "Paste share links or a Base64 subscription"
            setHintTextColor(TEXT_SECONDARY)
            setTextColor(TEXT_PRIMARY)
            textSize = 13f
            minLines = 4
            maxLines = 6
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            background = roundedBox(SURFACE, BORDER_MUTED, radiusDp = 6)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setText(shareInput)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    shareInput = s?.toString().orEmpty()
                    linksDirty = true
                    mainHandler.removeCallbacks(parseRunnable)
                    mainHandler.postDelayed(parseRunnable, PARSE_DEBOUNCE_MS)
                }
            })
        }
        val linksHeader = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        linksHeader.addView(
            label("SERVERS", 11f, TEXT_SECONDARY),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        linksHeader.addView(flatButton("Paste") { pasteLinks() }.apply { textSize = 12f; minWidth = 0; minimumWidth = 0 })
        linksHeader.addView(flatButton("Clear") { clearLinkInput() }.apply { textSize = 12f; minWidth = 0; minimumWidth = 0 })
        home.addView(linksHeader, marginParams(top = 12))
        home.addView(linkInput)

        // Servers
        val servers = column(BG)
        val emptyNodes = label("No servers yet. Paste a link on the Home tab.", 13f, TEXT_SECONDARY)
        servers.addView(emptyNodes)
        nodesHeaderRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        nodesTitleView = label("", 15f, TEXT_PRIMARY)
        nodesHeaderRow.addView(nodesTitleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        realTestBtn = flatButton("Real test") { runRealTest() }
        nodesHeaderRow.addView(realTestBtn)
        pingAllBtn = flatButton("Ping All") { pingAllNodes() }
        nodesHeaderRow.addView(pingAllBtn)
        servers.addView(nodesHeaderRow)
        nodesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        servers.addView(nodesContainer)

        // Log
        val log = column(BG)
        val logHeader = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        logHeader.addView(
            label("LOG", 11f, TEXT_SECONDARY),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        logHeader.addView(flatButton("Copy") { copyLog() }.apply { textSize = 12f; minWidth = 0; minimumWidth = 0 })
        logHeader.addView(flatButton("Clear") { clearLog() }.apply { textSize = 12f; minWidth = 0; minimumWidth = 0 })
        log.addView(logHeader)
        logsView = label("", 11.5f, TEXT_SECONDARY).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        log.addView(logsView)

        val pages = listOf(home, servers, log).map { page ->
            ScrollView(this).apply {
                setBackgroundColor(BG)
                addView(page)
            }
        }
        val tabs = LinearLayout(this).apply { setBackgroundColor(SURFACE) }
        val tabButtons = mutableListOf<Button>()
        val tabIndicators = mutableListOf<View>()
        fun showTab(index: Int) {
            pages.forEachIndexed { i, v -> v.visibility = if (i == index) View.VISIBLE else View.GONE }
            tabButtons.forEachIndexed { i, b -> b.setTextColor(if (i == index) ACCENT_PURPLE else TEXT_SECONDARY) }
            tabIndicators.forEachIndexed { i, v -> v.visibility = if (i == index) View.VISIBLE else View.INVISIBLE }
            emptyNodes.visibility = if (parsedNodes.isEmpty()) View.VISIBLE else View.GONE
        }
        listOf("Home", "Servers", "Log").forEachIndexed { i, name ->
            val tab = flatButton(name) { showTab(i) }.apply { textSize = 14f }
            val indicator = View(this).apply { setBackgroundColor(ACCENT_PURPLE) }
            tabButtons.add(tab)
            tabIndicators.add(indicator)
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(tab, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(indicator, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)).apply {
                    setMargins(dp(28), 0, dp(28), 0)
                })
            }
            tabs.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(tabs)
        pages.forEach { root.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)) }

        // Message line and the Start/Stop button stay pinned under every tab
        bannerView = label("", 12f, ACCENT_PURPLE).apply {
            setPadding(dp(16), dp(6), dp(16), 0)
            visibility = View.GONE
        }
        root.addView(bannerView)
        connectBtn = Button(this).apply {
            isAllCaps = false
            stateListAnimator = null
            textSize = 17f
            letterSpacing = 0.05f
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                if (isRunning) startService(BoxVpnService.stopIntent(this@MainActivity))
                else connectWithValidation()
            }
        }
        root.addView(connectBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply {
            setMargins(dp(16), dp(8), dp(16), dp(14))
        })
        showTab(0)
        return root
    }

    private fun column(color: Int) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(color)
        setPadding(dp(16), dp(12), dp(16), dp(12))
    }

    private fun label(value: String, size: Float, color: Int) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
    }

    private fun flatButton(value: String, onClick: () -> Unit) = Button(this).apply {
        text = value
        isAllCaps = false
        textSize = 13f
        background = null
        setTextColor(ACCENT_PURPLE)
        setOnClickListener { onClick() }
    }

    private fun clearLog() {
        VpnStateBridge.clearLogs(this)
        lastLogStamp = -1L
        refreshLogs()
    }

    private fun marginParams(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        }

    private fun setBanner(message: String, isError: Boolean = false) {
        bannerView.text = message
        bannerView.setTextColor(if (isError) ERROR_RED else ACCENT_PURPLE)
        bannerView.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun updateConnectionUi() {
        if (isRunning) {
            if (connectedSince == 0L) connectedSince = VpnStateBridge.runningSince(this)
        } else {
            connectedSince = 0L
        }
        lanAddressText = if (isRunning && lanShare.enabled) {
            LanShare.localAddresses().joinToString { "$it:${lanShare.port}" }
        } else ""
        statusTitle.text = if (isRunning) "● Connected" else "○ Disconnected"
        statusTitle.setTextColor(if (isRunning) PING_GREEN else TEXT_PRIMARY)
        updateStatusDetail()
        updateTimer()
        connectBtn.text = if (isRunning) "Disconnect" else "Connect"
        val color = if (isRunning) TEXT_PRIMARY else ACCENT_PURPLE
        connectBtn.background = roundedBox(color, color, radiusDp = 28)
        connectBtn.setTextColor(SURFACE)
    }

    /** The node that is (or, when disconnected, would be) used, plus where LAN clients can connect. */
    private fun updateStatusDetail() {
        val active = when {
            parsedNodes.isEmpty() -> "No servers yet. Paste a link below."
            parsedNodes.size == 1 -> parsedNodes[0].displayName
            else -> parsedNodes.firstOrNull { it.tag == selectedNodeTag }?.displayName ?: "Auto (lowest latency)"
        }
        statusDetail.text = if (lanAddressText.isEmpty()) active else "$active\nLAN $lanAddressText"
    }

    private fun updateTimer() {
        if (!isRunning || connectedSince <= 0L) {
            statusTimer.text = ""
            return
        }
        val seconds = ((System.currentTimeMillis() - connectedSince) / 1000).coerceAtLeast(0)
        statusTimer.text = "%02d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
    }

    private fun showOverflowMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.apply {
            add(0, 1, 0, "Apps (profile): ${PerAppPrefs.summaryText(perAppMode, selectedPackages.size)}")
            add(0, 2, 1, "Bypass domains (profile: ${bypassDomains.size})")
            add(0, 3, 2, lanSummary())
            add(0, 4, 3, autoSummary())
            add(0, 5, 4, "Strict security (profile)").apply {
                isCheckable = true
                isChecked = strictTlsVerify
            }
            add(0, 6, 5, "Wipe saved links and logs")
        }
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> showPerAppDialog()
                2 -> showBypassDomainsDialog()
                3 -> showLanShareDialog()
                4 -> showAutoConnectDialog()
                5 -> setStrictTls(!strictTlsVerify)
                6 -> confirmWipe()
            }
            true
        }
        popup.show()
    }

    private fun setStrictTls(checked: Boolean) {
        strictTlsVerify = checked
        SecureStorage.setStrictTlsVerify(this, checked)
        reparseNodes(initial = false)
        setBanner(
            if (checked) "Strict security on. Reconnect to apply."
            else "Unencrypted and unverified links allowed. Reconnect to apply.",
            isError = !checked
        )
    }

    private fun pasteLinks() {
        val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (text.isNullOrEmpty()) {
            setBanner("The clipboard is empty.", isError = true)
            return
        }
        val current = linkInput.text.toString().trimEnd()
        linkInput.setText(if (current.isEmpty()) text else "$current\n$text")
        linkInput.setSelection(linkInput.text.length)
    }

    private fun clearLinkInput() {
        if (linkInput.text.isNotEmpty()) linkInput.setText("")
    }

    private fun copyLog() {
        val text = logsView.text.toString()
        if (text.isBlank()) return
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("log", text))
        Toast.makeText(this, "Log copied.", Toast.LENGTH_SHORT).show()
    }

    private fun reparseNodes(initial: Boolean) {
        parseGeneration.incrementAndGet() // supersedes a background parse that is still running
        applyParsedNodes(
            runCatching { ConfigGenerator.extractNodeSummaries(shareInput, strictTlsVerify) }.getOrDefault(emptyList()),
            initial
        )
    }

    /** Typing in the link box: a large subscription is parsed off the main thread, so that keystrokes stay smooth. */
    private fun reparseNodesInBackground() {
        val input = shareInput
        val strict = strictTlsVerify
        val generation = parseGeneration.incrementAndGet()
        ioExecutor.execute {
            val nodes = runCatching { ConfigGenerator.extractNodeSummaries(input, strict) }.getOrDefault(emptyList())
            if (destroyed.get()) return@execute
            mainHandler.post {
                if (!destroyed.get() && parseGeneration.get() == generation) applyParsedNodes(nodes, initial = false)
            }
        }
    }

    private fun applyParsedNodes(nodes: List<NodeSummary>, initial: Boolean) {
        parsedNodes = nodes
        val validKeys = parsedNodes.mapTo(HashSet()) { latencyKey(it) }
        latencyMap.keys.retainAll(validKeys)
        realMap.keys.retainAll(validKeys)

        if (selectedNodeTag != null && parsedNodes.none { it.tag == selectedNodeTag }) {
            selectedNodeTag = null
            SecureStorage.setSelectedNodeTag(this, null)
        }
        if (!initial && bannerView.currentTextColor == ERROR_RED) {
            setBanner("")
        }
        renderNodeList()
    }

    private fun renderNodeList() {
        updateStatusDetail()
        nodesContainer.removeAllViews()
        if (parsedNodes.isEmpty()) {
            nodesHeaderRow.visibility = View.GONE
            return
        }

        nodesHeaderRow.visibility = View.VISIBLE
        nodesTitleView.text = "Nodes (${parsedNodes.size})"
        pingAllBtn.isEnabled = !isPingingAll
        pingAllBtn.text = if (isPingingAll) "Pinging..." else "Ping All"
        realTestBtn.isEnabled = !isRealTesting
        realTestBtn.text = if (isRealTesting) "Testing..." else "Real test"

        if (parsedNodes.size > 1) {
            val autoSelected = selectedNodeTag == null
            val autoCard = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBox(
                    fillColor = if (autoSelected) SELECTED_BG else SURFACE,
                    strokeColor = if (autoSelected) ACCENT_PURPLE else BORDER_MUTED,
                    strokeDp = if (autoSelected) 2 else 1
                )
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setOnClickListener { selectNode(null) }

                val col = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(this@MainActivity).apply {
                        text = "Auto (Lowest Latency)"
                        setTextColor(TEXT_PRIMARY)
                        textSize = 14f
                        setTypeface(null, Typeface.BOLD)
                    })
                    addView(TextView(this@MainActivity).apply {
                        text = "urltest probes every 10m (pauses when idle)"
                        setTextColor(TEXT_SECONDARY)
                        textSize = 12f
                    })
                }
                addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                if (autoSelected) {
                    addView(TextView(this@MainActivity).apply {
                        text = "ACTIVE"
                        setTextColor(ACCENT_PURPLE)
                        textSize = 11f
                        setTypeface(null, Typeface.BOLD)
                    })
                }
            }
            nodesContainer.addView(autoCard, marginParams(top = 6))
        }

        for (node in parsedNodes) {
            val isSelected = parsedNodes.size == 1 || selectedNodeTag == node.tag
            val key = latencyKey(node)
            val pingMs = latencyMap[key]
            val realMs = realMap[key]
            val pingText = when {
                pingMs == null -> if (node.usesUdp) "UDP" else "Ping"
                pingMs < 0 -> "Timeout"
                else -> "${pingMs} ms"
            }
            val pingColor = when {
                pingMs == null -> if (node.usesUdp) TEXT_SECONDARY else ACCENT_PURPLE
                pingMs < 0 -> ERROR_RED
                pingMs < 150 -> PING_GREEN
                pingMs < 350 -> PING_AMBER
                else -> ERROR_RED
            }

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBox(
                    fillColor = if (isSelected) SELECTED_BG else SURFACE,
                    strokeColor = if (isSelected) ACCENT_PURPLE else BORDER_MUTED,
                    strokeDp = if (isSelected) 2 else 1
                )
                setPadding(dp(10), dp(8), dp(10), dp(8))
                if (parsedNodes.size > 1) {
                    setOnClickListener { selectNode(node.tag) }
                }

                addView(TextView(this@MainActivity).apply {
                    text = node.protocol
                    setTextColor(ACCENT_PURPLE)
                    textSize = 11f
                    setTypeface(null, Typeface.BOLD)
                    background = roundedBox(BG, ACCENT_PURPLE, strokeDp = 1, radiusDp = 6)
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                })

                val infoCol = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(8), 0, dp(6), 0)
                    addView(TextView(this@MainActivity).apply {
                        text = node.displayName
                        setTextColor(TEXT_PRIMARY)
                        textSize = 13.5f
                        setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    addView(TextView(this@MainActivity).apply {
                        text = "${node.server}:${node.port}"
                        setTextColor(TEXT_SECONDARY)
                        textSize = 11.5f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    if (realMs != null) {
                        addView(TextView(this@MainActivity).apply {
                            text = if (realMs < 0) "Real: failed" else "Real: $realMs ms"
                            setTextColor(
                                when {
                                    realMs < 0 -> ERROR_RED
                                    realMs < 400 -> PING_GREEN
                                    realMs < 900 -> PING_AMBER
                                    else -> ERROR_RED
                                }
                            )
                            textSize = 11.5f
                        })
                    }
                }
                addView(infoCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                addView(Button(this@MainActivity).apply {
                    text = pingText
                    isAllCaps = false
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(pingColor)
                    background = null
                    minimumWidth = 0
                    minWidth = 0
                    setPadding(dp(6), dp(4), dp(4), dp(4))
                    setOnClickListener {
                        if (node.usesUdp) {
                            setBanner("${node.protocol} runs over UDP, so a TCP ping cannot measure it. Connect, then use Real test.")
                            return@setOnClickListener
                        }
                        ioExecutor.execute {
                            val ms = measureTcpPingMs(node.server, node.port)
                            if (!destroyed.get()) {
                                mainHandler.post {
                                    latencyMap[key] = ms
                                    renderNodeList()
                                }
                            }
                        }
                    }
                })
            }
            nodesContainer.addView(card, marginParams(top = 6))
        }
    }

    private fun startTunnel() {
        linksDirty = false
        SecureStorage.saveLinks(this, shareInput)
        SecureStorage.setSelectedNodeTag(this, selectedNodeTag)
        startForegroundService(
            BoxVpnService.startIntent(
                context = this,
                strictTls = strictTlsVerify,
                selectedNode = selectedNodeTag,
                perAppMode = perAppMode,
                perAppPackages = selectedPackages
            )
        )
    }

    @Suppress("DEPRECATION")
    private fun connectWithValidation() {
        mainHandler.removeCallbacks(parseRunnable)
        reparseNodes(initial = false)
        if (parsedNodes.isEmpty()) {
            setBanner("No valid vless, hy2, tuic, trojan, ss, or anytls links found.", isError = true)
            return
        }
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            startActivityForResult(prepareIntent, REQ_VPN_PERMISSION)
        } else {
            startTunnel()
        }
    }

    private fun selectNode(tag: String?) {
        selectedNodeTag = tag
        SecureStorage.setSelectedNodeTag(this, tag)
        val label = tag ?: "Auto (Fastest)"
        if (isRunning && shareInput.isNotBlank()) {
            linksDirty = false
            SecureStorage.saveLinks(this, shareInput)
            startService(BoxVpnService.reloadIntent(this, strictTlsVerify, tag))
            setBanner("Hot-switched active node -> $label")
        } else {
            setBanner("Selected outbound: $label")
        }
        renderNodeList()
    }

    private fun pingAllNodes() {
        if (parsedNodes.isEmpty() || isPingingAll) return
        val snapshot = parsedNodes.filter { !it.usesUdp }
        if (snapshot.isEmpty()) {
            setBanner("These nodes use UDP, which a TCP ping cannot measure. Connect, then use Real test.")
            return
        }
        isPingingAll = true
        renderNodeList()

        val results = ConcurrentHashMap<String, Int>()
        val remaining = AtomicInteger(snapshot.size)
        for (node in snapshot) {
            ioExecutor.execute {
                results[latencyKey(node)] = measureTcpPingMs(node.server, node.port)
                if (remaining.decrementAndGet() > 0 || destroyed.get()) return@execute
                mainHandler.post {
                    latencyMap.putAll(results)
                    parsedNodes = parsedNodes.sortedBy {
                        val ms = realMap[latencyKey(it)]?.takeIf { v -> v > 0 } ?: latencyMap[latencyKey(it)]
                        when {
                            ms == null -> Int.MAX_VALUE - 1
                            ms < 0 -> Int.MAX_VALUE
                            else -> ms
                        }
                    }
                    isPingingAll = false
                    renderNodeList()
                }
            }
        }
    }

    private fun measureTcpPingMs(host: String, port: Int, timeoutMs: Int = 3000): Int =
        runCatching {
            // While connected this app is inside the VPN: ping over the physical network, not the proxy.
            val network = physicalNetwork()
            val address = network?.getByName(host)?.let { InetSocketAddress(it, port) }
                ?: InetSocketAddress(host, port)
            val start = SystemClock.elapsedRealtime()
            Socket().use {
                network?.bindSocket(it)
                it.connect(address, timeoutMs)
            }
            (SystemClock.elapsedRealtime() - start).toInt().coerceAtLeast(1)
        }.getOrDefault(-1)

    /** The non-VPN network to measure on while the tunnel is up; null when the system default will do. */
    @Suppress("DEPRECATION")
    private fun physicalNetwork(): android.net.Network? {
        if (!isRunning) return null
        val cm = getSystemService(ConnectivityManager::class.java) ?: return null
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

    // ---- Real latency ------------------------------------------------------------------------------

    private fun runRealTest() {
        if (isRealTesting) return
        if (!isRunning) {
            setBanner("Connect first: the real test measures the delay through the tunnel.", isError = true)
            return
        }
        isRealTesting = true
        realTestStartedAt = System.currentTimeMillis()
        setBanner(
            if (parsedNodes.size > 1 && selectedNodeTag != null)
                "Testing the active node. Select Auto to test every node."
            else "Testing the delay through the tunnel..."
        )
        renderNodeList()
        startService(BoxVpnService.urlTestIntent(this))
        mainHandler.removeCallbacks(realTestTimeout)
        mainHandler.postDelayed(realTestTimeout, REAL_TEST_TIMEOUT_MS)
    }

    private fun applyRealResult() {
        if (!isRealTesting || destroyed.get()) return
        val result = RealLatency.read(this) ?: return
        if (result.timeMs < realTestStartedAt) return // an earlier run's answer
        mainHandler.removeCallbacks(realTestTimeout)
        isRealTesting = false
        if (result.error != null) {
            setBanner("Real test: ${result.error}", isError = true)
            renderNodeList()
            return
        }

        // With one node pinned, the core has a single outbound called "proxy".
        val pinned = if (parsedNodes.size == 1) parsedNodes[0].tag else selectedNodeTag
        var answered = 0
        for (node in parsedNodes) {
            val ms = result.delays[node.tag] ?: (if (node.tag == pinned) result.delays["proxy"] else null) ?: continue
            realMap[latencyKey(node)] = ms
            if (ms > 0) answered++
        }
        if (parsedNodes.size > 1 && answered > 0) {
            parsedNodes = parsedNodes.sortedBy {
                val ms = realMap[latencyKey(it)]
                when {
                    ms == null -> Int.MAX_VALUE - 1
                    ms < 0 -> Int.MAX_VALUE
                    else -> ms
                }
            }
        }
        val single = pinned != null || parsedNodes.size == 1
        val pinnedMs = pinned?.let { tag -> parsedNodes.firstOrNull { it.tag == tag }?.let { realMap[latencyKey(it)] } }
        setBanner(
            when {
                single && pinnedMs != null && pinnedMs > 0 -> "Real delay through the tunnel: $pinnedMs ms."
                single -> "The node did not answer through the tunnel."
                else -> "Real test: $answered of ${parsedNodes.size} nodes answered."
            },
            isError = answered == 0
        )
        renderNodeList()
    }

    // ---- Profiles ----------------------------------------------------------------------------------

    private fun activeProfileName(): String =
        profiles.firstOrNull { it.id == activeProfileId }?.name ?: SecureStorage.DEFAULT_PROFILE_NAME

    private fun refreshProfileList() {
        val state = SecureStorage.loadProfiles(this)
        profiles = state.profiles
        activeProfileId = state.activeId
        profileNameView.text = activeProfileName()
    }

    private fun showProfilesDialog() {
        persistLinksIfDirty()
        val items = profiles.map { (if (it.id == activeProfileId) "✓  " else "      ") + it.name }.toTypedArray()
        val dialog = AlertDialog.Builder(this)
            .setTitle("Profiles (VPN settings saved per profile)")
            .setItems(items) { _, which -> switchProfile(profiles[which].id) }
            .setNeutralButton("New profile") { _, _ -> promptProfileName(null) }
            .setNegativeButton("Close", null)
            .create()
        dialog.show()
        dialog.listView.setOnItemLongClickListener { _, _, position, _ ->
            dialog.dismiss()
            profiles.getOrNull(position)?.let { showProfileActions(it) }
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
            .show()
    }

    private fun promptProfileName(existing: Profile?) {
        val input = EditText(this).apply {
            hint = "Profile name"
            setHintTextColor(TEXT_SECONDARY)
            setTextColor(TEXT_PRIMARY)
            textSize = 14f
            maxLines = 1
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            background = roundedBox(SURFACE, BORDER_MUTED)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            if (existing != null) {
                setText(existing.name)
                setSelection(existing.name.length)
            }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(4))
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "New profile" else "Rename profile")
            .setView(root)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString()
                if (existing == null) {
                    val created = SecureStorage.addProfile(this, name)
                    if (created == null) {
                        setBanner("At most ${SecureStorage.MAX_PROFILES} profiles.", isError = true)
                    } else {
                        switchProfile(created.id)
                    }
                } else {
                    SecureStorage.renameProfile(this, existing.id, name)
                    refreshProfileList()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDeleteProfile(profile: Profile) {
        if (profiles.size <= 1) {
            setBanner("The last profile cannot be deleted. Use Wipe to clear its links.", isError = true)
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Delete \"${profile.name}\"?")
            .setMessage("Its saved links and VPN settings are removed too.")
            .setPositiveButton("Delete") { _, _ ->
                persistLinksIfDirty()
                val wasActive = profile.id == activeProfileId
                if (SecureStorage.deleteProfile(this, profile.id) != null) {
                    if (wasActive) {
                        loadActiveProfileIntoUi()
                        applyActiveProfileToTunnel()
                    } else {
                        refreshProfileList()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun switchProfile(id: String) {
        if (id == activeProfileId) return
        persistLinksIfDirty() // still saves into the profile being left
        if (!SecureStorage.setActiveProfile(this, id)) return
        loadActiveProfileIntoUi()
        applyActiveProfileToTunnel()
    }

    /** Loads the active profile's links and VPN settings, then refreshes its node list. */
    private fun loadActiveProfileIntoUi() {
        refreshProfileList()
        val settings = SecureStorage.loadSettings(this)
        shareInput = SecureStorage.loadLinks(this)
        strictTlsVerify = settings.strictTlsVerify
        selectedNodeTag = settings.selectedNodeTag
        perAppMode = settings.perAppMode
        selectedPackages = settings.perAppPackages
        bypassDomains = settings.bypassDomains
        latencyMap.clear()
        realMap.clear()
        isRealTesting = false
        mainHandler.removeCallbacks(realTestTimeout)
        linkInput.setText(shareInput) // the watcher marks it dirty and schedules a parse; both are redone below
        mainHandler.removeCallbacks(parseRunnable)
        linksDirty = false
        reparseNodes(initial = false)
    }

    private fun applyActiveProfileToTunnel() {
        val name = profiles.firstOrNull { it.id == activeProfileId }?.name ?: return
        when {
            !isRunning -> setBanner("Profile: $name")
            shareInput.isBlank() -> {
                startService(BoxVpnService.stopIntent(this))
                setBanner("Profile \"$name\" is empty. Disconnected; add links to connect.", isError = true)
            }
            else -> {
                startService(BoxVpnService.reloadIntent(this, strictTlsVerify, null))
                setBanner("Switched to profile \"$name\".")
            }
        }
    }

    private fun confirmWipe() {
        AlertDialog.Builder(this)
            .setTitle("Wipe saved links?")
            .setMessage("This removes the links of every profile and clears the log.")
            .setPositiveButton("Wipe") { _, _ ->
                mainHandler.removeCallbacks(parseRunnable)
                SecureStorage.wipeAllLinks(this)
                RealLatency.clear(this)
                shareInput = ""
                linkInput.setText("")
                linksDirty = false
                selectedNodeTag = null
                latencyMap.clear()
                realMap.clear()
                reparseNodes(initial = false)
                clearLog()
                setBanner("Saved links and logs wiped.")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- Auto-connect ------------------------------------------------------------------------------

    private fun autoSummary() = "Auto-connect (device): ${autoConnect.summary()}"

    private fun wifiAccessStatus(): String = when {
        !WifiNames.hasLocationAccess(this) ->
            "Wi-Fi name: no access, so every Wi-Fi counts as untrusted (the VPN connects)."
        !WifiNames.hasBackgroundLocation(this) ->
            "Wi-Fi name: readable only while this app is open. Allow Location \"all the time\" for background use."
        else -> "Wi-Fi name access: OK. Location must also be switched on."
    }

    private fun requestWifiNameAccess() {
        when {
            !WifiNames.hasLocationAccess(this) ->
                requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), REQ_LOCATION)
            !WifiNames.hasBackgroundLocation(this) ->
                requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), REQ_BACKGROUND_LOCATION)
            else -> Toast.makeText(this, "Already allowed.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showAutoConnectDialog() {
        fun switchRow(title: String, checked: Boolean) = Switch(this).apply {
            text = title
            setTextColor(TEXT_PRIMARY)
            textSize = 14f
            isChecked = checked
            setPadding(dp(4), dp(10), dp(4), dp(10))
        }
        val bootSwitch = switchRow("Connect when the phone starts", autoConnect.onBoot)
        val wifiSwitch = switchRow("Connect on untrusted Wi-Fi", autoConnect.onUntrustedWifi)
        val ssidInput = EditText(this).apply {
            hint = "Home Wi-Fi\nOffice"
            setHintTextColor(TEXT_SECONDARY)
            setTextColor(TEXT_PRIMARY)
            textSize = 13f
            minLines = 3
            maxLines = 6
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            background = roundedBox(SURFACE, BORDER_MUTED)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setText(autoConnect.trustedSsids.joinToString("\n"))
        }
        val addCurrent = flatButton("Add current Wi-Fi") {
            val ssid = WifiNames.fromWifiManager(this)
            if (ssid == null) {
                Toast.makeText(this, "Cannot read the Wi-Fi name. Allow Location and switch it on.", Toast.LENGTH_LONG).show()
            } else {
                val names = AutoConnect.parseSsids(ssidInput.text.toString())
                if (ssid !in names) ssidInput.setText((names + ssid).joinToString("\n"))
            }
        }
        val status = label(wifiAccessStatus(), 12f, TEXT_SECONDARY)
        autoPermissionView = status
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
            addView(bootSwitch)
            addView(wifiSwitch)
            addView(
                label(
                    "Trusted Wi-Fi names, one per line. The VPN is not started on these, and a VPN that " +
                        "auto-connect started stops when you join one.",
                    12f, TEXT_SECONDARY
                ),
                marginParams(top = 8)
            )
            addView(ssidInput, marginParams(top = 6))
            addView(addCurrent)
            addView(status, marginParams(top = 8))
            addView(flatButton("Allow Wi-Fi name access") { requestWifiNameAccess() })
            addView(
                label(
                    "Android may stop background apps. For reliable auto-connect, exclude this app from battery optimization.",
                    12f, TEXT_SECONDARY
                ),
                marginParams(top = 8)
            )
            addView(flatButton("Battery settings") {
                runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            })
        }
        AlertDialog.Builder(this)
            .setTitle("Auto-connect")
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton("Save") { _, _ ->
                saveAutoConnect(bootSwitch.isChecked, wifiSwitch.isChecked, ssidInput.text.toString())
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { autoPermissionView = null }
            .show()
    }

    @Suppress("DEPRECATION")
    private fun saveAutoConnect(onBoot: Boolean, onWifi: Boolean, ssidText: String) {
        persistLinksIfDirty() // the service reads the links from storage
        val updated = AutoConnect(onBoot, onWifi, AutoConnect.parseSsids(ssidText))
        SecureStorage.setAutoConnect(this, updated)
        autoConnect = updated
        if (updated.onUntrustedWifi) {
            startForegroundService(BoxVpnService.watchIntent(this))
        } else {
            startService(BoxVpnService.autoSyncIntent(this))
        }
        when {
            updated.isOff -> setBanner("Auto-connect is off.")
            VpnService.prepare(this) != null ->
                setBanner("Connect once by hand so Android grants the VPN permission. Auto-connect needs it.", isError = true)
            shareInput.isBlank() ->
                setBanner("Paste links first: auto-connect has nothing to connect to.", isError = true)
            else -> setBanner("Auto-connect: ${updated.summary()}.")
        }
    }

    private fun showBypassDomainsDialog() {
        val input = EditText(this).apply {
            hint = "example.com\nbank.com.sg\n*.internal.net"
            setHintTextColor(TEXT_SECONDARY)
            setTextColor(TEXT_PRIMARY)
            textSize = 13f
            minLines = 6
            maxLines = 12
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            background = roundedBox(SURFACE, BORDER_MUTED)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setText(bypassDomains.joinToString("\n"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
            addView(TextView(this@MainActivity).apply {
                text = "One domain per line. These connect directly, without the proxy. " +
                    "a.com includes subdomains, *.a.com is subdomains only, full:a.com is that host only, " +
                    "and .sg covers a whole TLD."
                setTextColor(TEXT_SECONDARY)
                textSize = 12f
            })
            addView(input, marginParams(top = 8))
        }

        AlertDialog.Builder(this)
            .setTitle("Proxy Bypass Domains (profile)")
            .setView(root)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ -> saveBypassDomains(input.text.toString()) }
            .show()
    }

    private fun saveBypassDomains(text: String) {
        val result = BypassDomains.parse(text)
        bypassDomains = result.domains
        SecureStorage.setBypassDomains(this, bypassDomains)
        if (isRunning && shareInput.isNotBlank()) {
            persistLinksIfDirty()
            startService(BoxVpnService.reloadIntent(this, strictTlsVerify, selectedNodeTag))
        }
        if (result.invalid.isEmpty()) {
            setBanner("Saved ${bypassDomains.size} bypass domain(s).")
        } else {
            val shown = result.invalid.take(3).joinToString(", ")
            setBanner("Saved ${bypassDomains.size}; ignored ${result.invalid.size} invalid: $shown", isError = true)
        }
    }

    private fun lanSummary(): String =
        "LAN Sharing (device): " + if (lanShare.enabled) "On (port ${lanShare.port})" else "Off"

    private fun showLanShareDialog() {
        fun field(value: String, hintText: String, type: Int) = EditText(this).apply {
            setText(value)
            hint = hintText
            setHintTextColor(TEXT_SECONDARY)
            setTextColor(TEXT_PRIMARY)
            textSize = 14f
            inputType = type
            isSingleLine = true
            background = roundedBox(BG, BORDER_MUTED)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val enable = Switch(this).apply {
            text = "Share VPN with LAN devices"
            setTextColor(TEXT_PRIMARY)
            isChecked = lanShare.enabled
        }
        val port = field(lanShare.port.toString(), "Port", InputType.TYPE_CLASS_NUMBER)
        val auth = CheckBox(this).apply {
            text = "Require password"
            setTextColor(TEXT_PRIMARY)
            isChecked = lanShare.requireAuth
        }
        val user = field(lanShare.username, "Username",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        // Shown in clear: it has to be typed into the other device (and the window blocks screenshots).
        val password = field(lanShare.password.ifEmpty { LanShare.randomPassword() }, "Password",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        fun showCredentials(show: Boolean) {
            user.visibility = if (show) View.VISIBLE else View.GONE
            password.visibility = user.visibility
        }
        showCredentials(lanShare.requireAuth)
        auth.setOnCheckedChangeListener { _, checked -> showCredentials(checked) }

        val addresses = LanShare.localAddresses()
        val info = label(
            "Set the other device's HTTP or SOCKS5 proxy to this phone's address and the port above. " +
                "Only apps that use that proxy go through the VPN.\n\n" +
                if (addresses.isEmpty()) "No LAN address yet: join Wi-Fi or turn on the hotspot."
                else "This phone: ${addresses.joinToString()}",
            12f, TEXT_SECONDARY
        )

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
            addView(enable)
            addView(port, marginParams(top = 10))
            addView(auth, marginParams(top = 6))
            addView(user, marginParams(top = 6))
            addView(password, marginParams(top = 6))
            addView(info, marginParams(top = 10))
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("LAN Sharing")
            .setView(ScrollView(this).apply { addView(content) })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save", null)
        if (addresses.isNotEmpty()) {
            builder.setNeutralButton("Copy address") { _, _ ->
                getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("proxy", "${addresses[0]}:${lanShare.port}"))
            }
        }
        val dialog = builder.create()
        dialog.show()
        // Replaced after show() so that invalid input keeps the dialog open.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val portNumber = port.text.toString().toIntOrNull()
            val name = user.text.toString().trim()
            val secret = password.text.toString().trim()
            when {
                portNumber == null || portNumber !in LanShare.PORT_RANGE ->
                    port.error = "Use ${LanShare.PORT_RANGE.first}-${LanShare.PORT_RANGE.last}"
                auth.isChecked && name.isEmpty() -> user.error = "Required"
                auth.isChecked && secret.isEmpty() -> password.error = "Required"
                else -> {
                    saveLanShare(LanShare(enable.isChecked, portNumber, auth.isChecked, name, secret))
                    dialog.dismiss()
                }
            }
        }
    }

    private fun saveLanShare(share: LanShare) {
        val saved = runCatching { SecureStorage.setLanShare(this, share) }.isSuccess
        if (!saved) {
            setBanner("Could not save LAN sharing settings.", isError = true)
            return
        }
        lanShare = share
        if (isRunning && shareInput.isNotBlank()) {
            persistLinksIfDirty()
            startService(BoxVpnService.reloadIntent(this, strictTlsVerify, selectedNodeTag))
        }
        updateConnectionUi()
        val open = share.enabled && !share.requireAuth
        setBanner(
            if (open) "Saved. Anyone on this network can use your VPN." else "LAN sharing saved.",
            isError = open
        )
    }

    private fun refreshLogs() {
        val file = VpnStateBridge.logFile(this)
        val stamp = if (file.exists()) (file.lastModified() xor (file.length() shl 16)) else 0L
        if (stamp == lastLogStamp) return
        lastLogStamp = stamp
        val lines = VpnStateBridge.readRecentLogs(this)
        logsView.text = if (lines.isEmpty()) "No warnings or errors logged." else lines.joinToString("\n")
    }

    private fun showPerAppDialog() {
        var draftMode = perAppMode
        val draftSelected = selectedPackages.toMutableSet()
        var query = ""
        var showSystem = false
        var allApps: List<InstalledAppInfo> = emptyList()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
        }

        val descText = TextView(this).apply {
            setTextColor(TEXT_SECONDARY)
            textSize = 12f
        }

        fun updateDesc() {
            descText.text = when (draftMode) {
                PerAppMode.ALL -> "All device traffic routes through sing-box."
                PerAppMode.INCLUDE -> "Only checked apps use sing-box; all other apps connect directly."
                PerAppMode.EXCLUDE -> "Checked apps bypass sing-box directly; all other apps use sing-box."
            }
        }
        updateDesc()

        val radioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
        }
        PerAppMode.entries.forEach { mode ->
            val rb = RadioButton(this).apply {
                id = View.generateViewId()
                text = mode.label
                textSize = 12f
                setTextColor(TEXT_PRIMARY)
                isChecked = mode == draftMode
                tag = mode
            }
            radioGroup.addView(rb, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(radioGroup)
        root.addView(descText, marginParams(top = 4, bottom = 6))

        val filterSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (draftMode == PerAppMode.ALL) View.GONE else View.VISIBLE
        }

        val searchBox = EditText(this).apply {
            hint = "Search app name or package"
            setHintTextColor(TEXT_SECONDARY)
            setTextColor(TEXT_PRIMARY)
            textSize = 13f
            isSingleLine = true
            background = roundedBox(SURFACE, BORDER_MUTED)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        filterSection.addView(searchBox)

        val controlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sysCheck = CheckBox(this).apply {
            text = "System"
            textSize = 12f
            setTextColor(TEXT_PRIMARY)
        }
        val selectShownBtn = Button(this).apply {
            text = "Select Shown"
            isAllCaps = false
            textSize = 11.5f
            background = null
            setTextColor(ACCENT_PURPLE)
        }
        val clearBtn = Button(this).apply {
            text = "Clear (${draftSelected.size})"
            isAllCaps = false
            textSize = 11.5f
            background = null
            setTextColor(ACCENT_PURPLE)
        }
        controlsRow.addView(sysCheck, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        controlsRow.addView(selectShownBtn)
        controlsRow.addView(clearBtn)
        filterSection.addView(controlsRow)

        // A ListView creates views only for the rows on screen and reuses them, so every app can be listed.
        var currentFiltered: List<InstalledAppInfo> = emptyList()
        val appAdapter = object : BaseAdapter() {
            override fun getCount(): Int = currentFiltered.size
            override fun getItem(position: Int): InstalledAppInfo = currentFiltered[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val cb = convertView as? CheckBox ?: CheckBox(this@MainActivity).apply {
                    textSize = 12.5f
                    setTextColor(TEXT_PRIMARY)
                }
                val app = currentFiltered[position]
                cb.setOnCheckedChangeListener(null) // a reused row still holds the previous app's listener
                cb.text = "${app.label}\n${app.packageName}"
                cb.isChecked = app.packageName in draftSelected
                cb.setOnCheckedChangeListener { _, checked ->
                    if (checked) draftSelected.add(app.packageName) else draftSelected.remove(app.packageName)
                    clearBtn.text = "Clear (${draftSelected.size})"
                }
                return cb
            }
        }
        val loadingView = label("Loading installed apps...", 14f, TEXT_SECONDARY).apply {
            setPadding(dp(8), dp(12), dp(8), dp(12))
        }
        filterSection.addView(loadingView)
        val appList = ListView(this).apply {
            adapter = appAdapter
            divider = null
        }
        filterSection.addView(appList, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(280)))
        root.addView(filterSection)

        fun renderApps() {
            clearBtn.text = "Clear (${draftSelected.size})"
            loadingView.visibility = if (allApps.isEmpty()) View.VISIBLE else View.GONE
            val q = query.trim().lowercase()
            currentFiltered = allApps
                .filter { app ->
                    (showSystem || !app.isSystemApp || draftSelected.contains(app.packageName)) &&
                        (q.isEmpty() || app.searchKey.contains(q))
                }
                .sortedWith(
                    compareByDescending<InstalledAppInfo> { draftSelected.contains(it.packageName) }
                        .thenBy { it.searchKey }
                )

            appAdapter.notifyDataSetChanged()
        }

        radioGroup.setOnCheckedChangeListener { group, checkedId ->
            val rb = group.findViewById<RadioButton>(checkedId)
            draftMode = (rb?.tag as? PerAppMode) ?: PerAppMode.ALL
            updateDesc()
            filterSection.visibility = if (draftMode == PerAppMode.ALL) View.GONE else View.VISIBLE
            if (draftMode != PerAppMode.ALL) renderApps()
        }

        val renderRunnable = Runnable { renderApps() }
        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString().orEmpty()
                mainHandler.removeCallbacks(renderRunnable)
                mainHandler.postDelayed(renderRunnable, PARSE_DEBOUNCE_MS)
            }
        })

        sysCheck.setOnCheckedChangeListener { _, checked ->
            showSystem = checked
            renderApps()
        }

        selectShownBtn.setOnClickListener {
            draftSelected.addAll(currentFiltered.map { it.packageName })
            renderApps()
        }

        clearBtn.setOnClickListener {
            draftSelected.clear()
            renderApps()
        }

        renderApps()

        val dialog = AlertDialog.Builder(this)
            .setTitle("Per-App Proxy Routing (profile)")
            .setView(root)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                perAppMode = draftMode
                selectedPackages = draftSelected.toSet()
                PerAppPrefs.saveSettings(this, perAppMode, selectedPackages)
                if (isRunning && shareInput.isNotBlank()) {
                    connectWithValidation()
                    setBanner("Per-app routing updated and tunnel restarted.")
                } else {
                    setBanner("Per-app routing saved (${PerAppPrefs.summaryText(perAppMode, selectedPackages.size)}).")
                }
            }
            .create()

        dialog.show()

        cachedInstalledApps?.let { cached ->
            allApps = cached
            if (draftMode != PerAppMode.ALL) renderApps()
        } ?: ioExecutor.execute {
            val loaded = PerAppPrefs.loadInstalledApps(this@MainActivity)
            cachedInstalledApps = loaded
            if (!destroyed.get()) {
                mainHandler.post {
                    allApps = loaded
                    if (dialog.isShowing && draftMode != PerAppMode.ALL) {
                        renderApps()
                    }
                }
            }
        }
    }
}
