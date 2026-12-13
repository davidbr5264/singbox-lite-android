package com.example.singboxlite

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.StatusBarManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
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
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.example.singboxlite.config.BypassDomains
import com.example.singboxlite.config.ConfigGenerator
import com.example.singboxlite.config.InstalledAppInfo
import com.example.singboxlite.config.NodeSummary
import com.example.singboxlite.config.PerAppMode
import com.example.singboxlite.config.PerAppPrefs
import com.example.singboxlite.config.SecureStorage
import com.example.singboxlite.vpn.BoxTileService
import com.example.singboxlite.vpn.BoxVpnService
import com.example.singboxlite.vpn.VpnStateBridge
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {

    companion object {
        private const val REQ_VPN_PERMISSION = 1001
        private const val REQ_POST_NOTIFICATIONS = 1002
        private const val LOG_POLL_MS = 2000L
        private const val PARSE_DEBOUNCE_MS = 250L

        private const val BG_DARK = 0xFF101418.toInt()
        private const val SURFACE_DARK = 0xFF1A2027.toInt()
        private const val SELECTED_BG = 0xFF15302F.toInt()
        private const val BORDER_MUTED = 0xFF2C3640.toInt()
        private const val ACCENT_BLUE = 0xFF4FD1C5.toInt()
        private const val TEXT_PRIMARY = 0xFFEDEDED.toInt()
        private const val TEXT_SECONDARY = 0xFFA5A5A5.toInt()
        private const val ERROR_RED = 0xFFF28B82.toInt()
        private const val PING_GREEN = 0xFF81C995.toInt()
        private const val PING_AMBER = 0xFFFDD663.toInt()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor: ExecutorService = Executors.newFixedThreadPool(7) { r ->
        Thread(r, "sb-ui-io").apply { isDaemon = true }
    }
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
    private var parsedNodes: List<NodeSummary> = emptyList()
    private val latencyMap = mutableMapOf<String, Int>()
    private var isPingingAll: Boolean = false

    private lateinit var linkInput: EditText
    private lateinit var bannerView: TextView
    private lateinit var strictTlsSwitch: Switch
    private lateinit var connectBtn: Button
    private lateinit var perAppBtn: Button
    private lateinit var bypassBtn: Button
    private lateinit var nodesHeaderRow: LinearLayout
    private lateinit var nodesTitleView: TextView
    private lateinit var pingAllBtn: Button
    private lateinit var nodesContainer: LinearLayout
    private lateinit var logsView: TextView

    private val parseRunnable = Runnable {
        if (!destroyed.get()) {
            reparseNodes(initial = false)
            persistLinksIfDirty()
        }
    }

    private val logPollRunnable = object : Runnable {
        override fun run() {
            if (!isResumed || destroyed.get()) return
            refreshLogs()
            mainHandler.postDelayed(this, LOG_POLL_MS)
        }
    }

    private val vpnStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            isRunning = intent?.getBooleanExtra(VpnStateBridge.EXTRA_RUNNING, false)
                ?: VpnStateBridge.isRunning(this@MainActivity)
            updateConnectionUi()
            refreshLogs()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        @Suppress("DEPRECATION")
        window.statusBarColor = BG_DARK
        @Suppress("DEPRECATION")
        window.navigationBarColor = BG_DARK

        shareInput = SecureStorage.loadLinks(this)
        strictTlsVerify = SecureStorage.isStrictTlsVerify(this)
        selectedNodeTag = SecureStorage.getSelectedNodeTag(this)
        perAppMode = PerAppPrefs.getMode(this)
        selectedPackages = PerAppPrefs.getSelectedPackages(this)
        bypassDomains = SecureStorage.getBypassDomains(this)
        isRunning = VpnStateBridge.isRunning(this)

        setContentView(buildRootView())
        reparseNodes(initial = true)
        updateConnectionUi()
        refreshLogs()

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
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        isRunning = VpnStateBridge.isRunning(this)
        updateConnectionUi()
        refreshLogs()
        mainHandler.removeCallbacks(logPollRunnable)
        mainHandler.postDelayed(logPollRunnable, LOG_POLL_MS)
    }

    override fun onPause() {
        isResumed = false
        mainHandler.removeCallbacks(logPollRunnable)
        mainHandler.removeCallbacks(parseRunnable)
        persistLinksIfDirty()
        super.onPause()
    }

    override fun onStop() {
        runCatching { unregisterReceiver(vpnStateReceiver) }
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            latencyMap.clear()
            cachedInstalledApps = null
        }
    }

    override fun onDestroy() {
        destroyed.set(true)
        mainHandler.removeCallbacksAndMessages(null)
        ioExecutor.shutdownNow()
        super.onDestroy()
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

    private lateinit var statusView: TextView

    private fun buildRootView(): View {
        @Suppress("DEPRECATION")
        window.statusBarColor = SURFACE_DARK
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG_DARK)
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

        // App bar with live status
        val bar = column(SURFACE_DARK)
        bar.addView(label("sing-box Lite", 20f, TEXT_PRIMARY).apply { setTypeface(null, Typeface.BOLD) })
        statusView = label("", 12.5f, TEXT_SECONDARY)
        bar.addView(statusView)
        root.addView(bar)

        // Home
        val home = column(BG_DARK)
        linkInput = EditText(this).apply {
            hint = "Paste share links or a Base64 subscription"
            setHintTextColor(TEXT_SECONDARY)
            setTextColor(TEXT_PRIMARY)
            textSize = 13f
            minLines = 4
            maxLines = 6
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            background = roundedBox(SURFACE_DARK, BORDER_MUTED, radiusDp = 6)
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
        home.addView(linkInput)
        strictTlsSwitch = Switch(this).apply {
            text = "Verify TLS certificates"
            setTextColor(TEXT_PRIMARY)
            textSize = 14f
            isChecked = strictTlsVerify
            setPadding(dp(4), dp(14), dp(4), dp(14))
            setOnCheckedChangeListener { _, checked ->
                strictTlsVerify = checked
                SecureStorage.setStrictTlsVerify(this@MainActivity, checked)
                setBanner(if (checked) "Certificate verification on." else "Links with insecure=1 skip verification.")
            }
        }
        home.addView(strictTlsSwitch)
        perAppBtn = row("Apps: ${PerAppPrefs.summaryText(perAppMode, selectedPackages.size)}") { showPerAppDialog() }
        bypassBtn = row("Bypass Domains (${bypassDomains.size})") { showBypassDomainsDialog() }
        home.addView(perAppBtn)
        home.addView(bypassBtn)
        home.addView(row("Add Quick Settings tile") { requestQuickSettingsTile() })
        home.addView(row("Always-on VPN and kill switch") {
            runCatching { startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) }
                .onFailure { setBanner("Open Android Settings, then VPN.", isError = true) }
        })
        home.addView(row("Wipe saved links and logs") {
            linksDirty = false
            SecureStorage.wipeLinks(this)
            shareInput = ""
            linkInput.setText("")
            selectedNodeTag = null
            latencyMap.clear()
            clearLog()
            setBanner("Saved links and logs wiped.")
        })

        // Servers
        val servers = column(BG_DARK)
        val emptyNodes = label("No servers yet. Paste a link on the Home tab.", 13f, TEXT_SECONDARY)
        servers.addView(emptyNodes)
        nodesHeaderRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        nodesTitleView = label("", 15f, TEXT_PRIMARY)
        nodesHeaderRow.addView(nodesTitleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        pingAllBtn = flatButton("Ping All") { pingAllNodes() }
        nodesHeaderRow.addView(pingAllBtn)
        servers.addView(nodesHeaderRow)
        nodesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        servers.addView(nodesContainer)

        // Log
        val log = column(BG_DARK)
        log.addView(flatButton("Clear log") { clearLog() }.apply { gravity = Gravity.END })
        logsView = label("", 11.5f, TEXT_SECONDARY).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        log.addView(logsView)

        val pages = listOf(home, servers, log).map { page ->
            ScrollView(this).apply { addView(page) }
        }
        val tabs = LinearLayout(this).apply { setBackgroundColor(SURFACE_DARK) }
        val tabButtons = mutableListOf<Button>()
        fun showTab(index: Int) {
            pages.forEachIndexed { i, v -> v.visibility = if (i == index) View.VISIBLE else View.GONE }
            tabButtons.forEachIndexed { i, b -> b.setTextColor(if (i == index) ACCENT_BLUE else TEXT_SECONDARY) }
            emptyNodes.visibility = if (parsedNodes.isEmpty()) View.VISIBLE else View.GONE
        }
        listOf("Home", "Servers", "Log").forEachIndexed { i, name ->
            val tab = flatButton(name) { showTab(i) }
            tabButtons.add(tab)
            tabs.addView(tab, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(tabs)
        pages.forEach { root.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)) }

        // Message line and the Start/Stop button stay pinned under every tab
        bannerView = label("", 12f, ACCENT_BLUE).apply {
            setPadding(dp(16), dp(6), dp(16), 0)
            visibility = View.GONE
        }
        root.addView(bannerView)
        connectBtn = Button(this).apply {
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                if (isRunning) startService(BoxVpnService.stopIntent(this@MainActivity))
                else connectWithValidation()
            }
        }
        root.addView(connectBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(54)).apply {
            setMargins(dp(14), dp(8), dp(14), dp(12))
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
        setTextColor(ACCENT_BLUE)
        setOnClickListener { onClick() }
    }

    private fun row(value: String, onClick: () -> Unit) = flatButton(value, onClick).apply {
        textSize = 14f
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        setTextColor(TEXT_PRIMARY)
        background = roundedBox(SURFACE_DARK, BORDER_MUTED, radiusDp = 6)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        layoutParams = marginParams(top = 6)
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
        bannerView.setTextColor(if (isError) ERROR_RED else ACCENT_BLUE)
        bannerView.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun updateConnectionUi() {
        statusView.text = if (isRunning) "● Connected" else "○ Disconnected"
        statusView.setTextColor(if (isRunning) PING_GREEN else TEXT_SECONDARY)
        connectBtn.text = if (isRunning) "STOP" else "START"
        val color = if (isRunning) ERROR_RED else ACCENT_BLUE
        connectBtn.background = roundedBox(color, color, radiusDp = 6)
        connectBtn.setTextColor(BG_DARK)
    }

    private fun reparseNodes(initial: Boolean) {
        parsedNodes = runCatching { ConfigGenerator.extractNodeSummaries(shareInput) }.getOrDefault(emptyList())
        val validKeys = parsedNodes.mapTo(HashSet()) { latencyKey(it) }
        latencyMap.keys.retainAll(validKeys)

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
        nodesContainer.removeAllViews()
        if (parsedNodes.isEmpty()) {
            nodesHeaderRow.visibility = View.GONE
            return
        }

        nodesHeaderRow.visibility = View.VISIBLE
        nodesTitleView.text = "Nodes (${parsedNodes.size})"
        pingAllBtn.isEnabled = !isPingingAll
        pingAllBtn.text = if (isPingingAll) "Pinging..." else "Ping All"

        if (parsedNodes.size > 1) {
            val autoSelected = selectedNodeTag == null
            val autoCard = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBox(
                    fillColor = if (autoSelected) SELECTED_BG else SURFACE_DARK,
                    strokeColor = if (autoSelected) ACCENT_BLUE else BORDER_MUTED,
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
                        setTextColor(ACCENT_BLUE)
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
            val pingText = when {
                pingMs == null -> "Ping"
                pingMs < 0 -> "Timeout"
                else -> "${pingMs} ms"
            }
            val pingColor = when {
                pingMs == null -> ACCENT_BLUE
                pingMs < 0 -> ERROR_RED
                pingMs < 150 -> PING_GREEN
                pingMs < 350 -> PING_AMBER
                else -> ERROR_RED
            }

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBox(
                    fillColor = if (isSelected) SELECTED_BG else SURFACE_DARK,
                    strokeColor = if (isSelected) ACCENT_BLUE else BORDER_MUTED,
                    strokeDp = if (isSelected) 2 else 1
                )
                setPadding(dp(10), dp(8), dp(10), dp(8))
                if (parsedNodes.size > 1) {
                    setOnClickListener { selectNode(node.tag) }
                }

                addView(TextView(this@MainActivity).apply {
                    text = node.protocol
                    setTextColor(ACCENT_BLUE)
                    textSize = 11f
                    setTypeface(null, Typeface.BOLD)
                    background = roundedBox(0xFF283548.toInt(), ACCENT_BLUE, strokeDp = 1, radiusDp = 6)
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
        val snapshot = parsedNodes.toList()
        if (snapshot.isEmpty() || isPingingAll) return
        isPingingAll = true
        renderNodeList()

        ioExecutor.execute {
            val latch = CountDownLatch(snapshot.size)
            val permits = Semaphore(6)
            val results = ConcurrentHashMap<String, Int>()
            for (node in snapshot) {
                val key = latencyKey(node)
                ioExecutor.execute {
                    permits.acquireUninterruptibly()
                    try {
                        results[key] = measureTcpPingMs(node.server, node.port)
                    } finally {
                        permits.release()
                        latch.countDown()
                    }
                }
            }
            runCatching { latch.await() }
            if (!destroyed.get()) {
                mainHandler.post {
                    latencyMap.putAll(results)
                    parsedNodes = parsedNodes.sortedBy { node ->
                        val ms = latencyMap[latencyKey(node)]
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
            background = roundedBox(SURFACE_DARK, BORDER_MUTED)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setText(bypassDomains.joinToString("\n"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
            addView(TextView(this@MainActivity).apply {
                text = "One domain per line. These connect directly, without the proxy. " +
                    "A domain includes its subdomains; *.domain means subdomains only."
                setTextColor(TEXT_SECONDARY)
                textSize = 12f
            })
            addView(input, marginParams(top = 8))
        }

        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Proxy Bypass Domains")
            .setView(root)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ -> saveBypassDomains(input.text.toString()) }
            .show()
    }

    private fun saveBypassDomains(text: String) {
        val result = BypassDomains.parse(text)
        bypassDomains = result.domains
        SecureStorage.setBypassDomains(this, bypassDomains)
        bypassBtn.text = "Bypass Domains (${bypassDomains.size})"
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

    private fun refreshLogs() {
        val file = VpnStateBridge.logFile(this)
        val stamp = if (file.exists()) (file.lastModified() xor (file.length() shl 16)) else 0L
        if (stamp == lastLogStamp) return
        lastLogStamp = stamp
        val lines = VpnStateBridge.readRecentLogs(this)
        logsView.text = if (lines.isEmpty()) "No warnings or errors logged." else lines.joinToString("\n")
    }

    private fun requestQuickSettingsTile() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getSystemService(StatusBarManager::class.java)?.requestAddTileService(
                ComponentName(this, BoxTileService::class.java),
                "sing-box VPN",
                Icon.createWithResource(this, R.drawable.ic_vpn_tile),
                mainExecutor
            ) { resultCode ->
                setBanner(
                    when (resultCode) {
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                            "Added 'sing-box VPN' to Quick Settings."
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                            "'sing-box VPN' is already in Quick Settings."
                        else ->
                            "Pull down status bar, tap Edit (pencil), and drag 'sing-box VPN' into Quick Settings."
                    }
                )
            }
        } else {
            setBanner("Pull down status bar twice, tap Edit (pencil), and drag 'sing-box VPN' into Quick Settings.")
        }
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
            background = roundedBox(SURFACE_DARK, BORDER_MUTED)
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
            setTextColor(ACCENT_BLUE)
        }
        val clearBtn = Button(this).apply {
            text = "Clear (${draftSelected.size})"
            isAllCaps = false
            textSize = 11.5f
            background = null
            setTextColor(ACCENT_BLUE)
        }
        controlsRow.addView(sysCheck, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        controlsRow.addView(selectShownBtn)
        controlsRow.addView(clearBtn)
        filterSection.addView(controlsRow)

        val appListScroll = ScrollView(this)
        val appListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        appListScroll.addView(appListContainer)
        filterSection.addView(appListScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(280)))
        root.addView(filterSection)

        var currentFiltered: List<InstalledAppInfo> = emptyList()

        fun renderApps() {
            clearBtn.text = "Clear (${draftSelected.size})"
            appListContainer.removeAllViews()
            if (allApps.isEmpty()) {
                appListContainer.addView(TextView(this).apply {
                    text = "Loading installed apps..."
                    setTextColor(TEXT_SECONDARY)
                    setPadding(dp(8), dp(12), dp(8), dp(12))
                })
                return
            }
            val q = query.trim().lowercase()
            currentFiltered = allApps
                .filter { app ->
                    (showSystem || !app.isSystemApp || draftSelected.contains(app.packageName)) &&
                        (q.isEmpty() || app.label.lowercase().contains(q) || app.packageName.lowercase().contains(q))
                }
                .sortedWith(
                    compareByDescending<InstalledAppInfo> { draftSelected.contains(it.packageName) }
                        .thenBy { it.label.lowercase() }
                )

            for (app in currentFiltered.take(150)) {
                val cb = CheckBox(this).apply {
                    text = "${app.label}\n${app.packageName}"
                    textSize = 12.5f
                    setTextColor(TEXT_PRIMARY)
                    isChecked = draftSelected.contains(app.packageName)
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) draftSelected.add(app.packageName) else draftSelected.remove(app.packageName)
                        clearBtn.text = "Clear (${draftSelected.size})"
                    }
                }
                appListContainer.addView(cb)
            }
        }

        radioGroup.setOnCheckedChangeListener { group, checkedId ->
            val rb = group.findViewById<RadioButton>(checkedId)
            draftMode = (rb?.tag as? PerAppMode) ?: PerAppMode.ALL
            updateDesc()
            filterSection.visibility = if (draftMode == PerAppMode.ALL) View.GONE else View.VISIBLE
            if (draftMode != PerAppMode.ALL) renderApps()
        }

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString().orEmpty()
                renderApps()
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

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Per-App Proxy Routing")
            .setView(root)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                perAppMode = draftMode
                selectedPackages = draftSelected.toSet()
                PerAppPrefs.saveSettings(this, perAppMode, selectedPackages)
                perAppBtn.text = "Apps: ${PerAppPrefs.summaryText(perAppMode, selectedPackages.size)}"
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
