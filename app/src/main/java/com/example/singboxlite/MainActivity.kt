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
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.example.singboxlite.config.BypassDomains
import com.example.singboxlite.config.ConfigGenerator
import com.example.singboxlite.config.InstalledAppInfo
import com.example.singboxlite.config.LanShare
import com.example.singboxlite.config.NodeSummary
import com.example.singboxlite.config.PerAppMode
import com.example.singboxlite.config.PerAppPrefs
import com.example.singboxlite.config.SecureStorage
import com.example.singboxlite.vpn.BoxVpnService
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
        private const val LOG_POLL_MS = 2000L
        private const val PARSE_DEBOUNCE_MS = 250L

        // Matte graphite + sage palette. No gradients, neon accents, or glossy surfaces.
        private const val BG = 0xFF171B18.toInt()
        private const val SURFACE = 0xFF202621.toInt()
        private const val SURFACE_ELEVATED = 0xFF252D27.toInt()
        private const val SELECTED_BG = 0xFF344036.toInt()
        private const val BORDER_MUTED = 0xFF3A463C.toInt()
        private const val ACCENT_SAGE = 0xFFA9B99D.toInt() // muted sage accent
        private const val TEXT_PRIMARY = 0xFFE8EAE2.toInt()
        private const val TEXT_SECONDARY = 0xFFA2ADA1.toInt()
        private const val ERROR_RED = 0xFFC98E82.toInt() // matte terracotta
        private const val PING_GREEN = 0xFFA9B99D.toInt()
        private const val PING_AMBER = 0xFFC4AC7D.toInt()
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

    private lateinit var linkInput: EditText
    private lateinit var bannerView: TextView
    private lateinit var strictTlsSwitch: Switch
    private lateinit var connectBtn: Button
    private lateinit var perAppBtn: Button
    private lateinit var bypassBtn: Button
    private lateinit var lanBtn: Button
    private lateinit var nodesHeaderRow: LinearLayout
    private lateinit var nodesTitleView: TextView
    private lateinit var pingAllBtn: Button
    private lateinit var nodesContainer: LinearLayout
    private lateinit var logsView: TextView

    private val parseRunnable = Runnable {
        if (!destroyed.get()) {
            reparseNodes(initial = false)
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
        window.navigationBarColor = SURFACE

        shareInput = SecureStorage.loadLinks(this)
        strictTlsVerify = SecureStorage.isStrictTlsVerify(this)
        selectedNodeTag = SecureStorage.getSelectedNodeTag(this)
        perAppMode = PerAppPrefs.getMode(this)
        selectedPackages = PerAppPrefs.getSelectedPackages(this)
        bypassDomains = SecureStorage.getBypassDomains(this)
        lanShare = SecureStorage.getLanShare(this)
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

    private lateinit var heroTitleView: TextView
    private lateinit var heroSubtitleView: TextView
    private lateinit var serverMetricValueView: TextView
    private lateinit var routeMetricValueView: TextView
    private lateinit var emptyNodesView: View

    private fun buildRootView(): View {
        @Suppress("DEPRECATION")
        window.statusBarColor = BG
        @Suppress("DEPRECATION")
        window.navigationBarColor = BG
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            window.decorView.systemUiVisibility = 0
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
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

        // Quiet, editorial app header.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(12))
            setBackgroundColor(BG)
        }
        val mark = TextView(this).apply {
            text = "S"
            gravity = Gravity.CENTER
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(BG)
            background = roundedBox(ACCENT_SAGE, ACCENT_SAGE, radiusDp = 13)
        }
        header.addView(mark, LinearLayout.LayoutParams(dp(42), dp(42)))
        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
            addView(label("SING-BOX LITE", 16f, TEXT_PRIMARY).apply {
                setTypeface(null, Typeface.BOLD)
                letterSpacing = 0.07f
            })
            addView(label("PRIVATE NETWORK", 9.5f, TEXT_SECONDARY).apply {
                letterSpacing = 0.16f
                setPadding(0, dp(2), 0, 0)
            })
        }
        header.addView(brand, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statusView = label("DISCONNECTED", 10f, TEXT_SECONDARY).apply {
            gravity = Gravity.CENTER
            letterSpacing = 0.06f
            setTypeface(null, Typeface.BOLD)
            background = roundedBox(SURFACE_ELEVATED, BORDER_MUTED, radiusDp = 20)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        header.addView(statusView)
        root.addView(header)

        // Home page.
        val home = column(BG).apply { setPadding(dp(18), dp(8), dp(18), dp(22)) }
        val hero = column(SURFACE_ELEVATED).apply {
            background = roundedBox(SURFACE_ELEVATED, BORDER_MUTED, radiusDp = 22)
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        hero.addView(label("SECURE CONNECTION", 10f, ACCENT_SAGE).apply {
            letterSpacing = 0.15f
            setTypeface(null, Typeface.BOLD)
        })
        heroTitleView = label("Your network,\nyour rules.", 26f, TEXT_PRIMARY).apply {
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(12), 0, dp(8))
            letterSpacing = -0.02f
        }
        hero.addView(heroTitleView)
        heroSubtitleView = label("Connect to route your device traffic through your selected sing-box server.", 13f, TEXT_SECONDARY).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        hero.addView(heroSubtitleView)

        val metrics = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(18), 0, 0)
        }
        val serverMetric = metricBlock("SERVERS", "0 ready").also {
            serverMetricValueView = it.getChildAt(1) as TextView
        }
        val routeMetric = metricBlock("ROUTING", "AUTO SELECT").also {
            routeMetricValueView = it.getChildAt(1) as TextView
        }
        metrics.addView(serverMetric, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        metrics.addView(routeMetric, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        hero.addView(metrics)
        home.addView(hero, marginParams(bottom = 20))

        home.addView(sectionHeading("CONFIGURATION", "Add your server links"), marginParams(bottom = 10))
        val inputCard = column(SURFACE).apply {
            background = roundedBox(SURFACE, BORDER_MUTED, radiusDp = 18)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        val inputCaption = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        inputCaption.addView(label("SHARE LINKS / SUBSCRIPTION", 10f, TEXT_SECONDARY).apply {
            letterSpacing = 0.1f
            setTypeface(null, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        inputCaption.addView(label("AUTO PARSE", 9f, ACCENT_SAGE).apply {
            setTypeface(null, Typeface.BOLD)
            background = roundedBox(SELECTED_BG, SELECTED_BG, radiusDp = 10)
            setPadding(dp(8), dp(5), dp(8), dp(5))
        })
        inputCard.addView(inputCaption)
        linkInput = EditText(this).apply {
            hint = "Paste VLESS, Trojan, Shadowsocks… or a Base64 subscription"
            setHintTextColor(TEXT_SECONDARY)
            setTextColor(TEXT_PRIMARY)
            textSize = 13f
            minLines = 4
            maxLines = 6
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            background = roundedBox(BG, BORDER_MUTED, radiusDp = 13)
            setPadding(dp(13), dp(12), dp(13), dp(12))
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
        inputCard.addView(linkInput, marginParams(top = 12))
        inputCard.addView(label("Your links are stored securely on this device.", 11f, TEXT_SECONDARY).apply {
            setPadding(dp(2), dp(9), 0, 0)
        })
        home.addView(inputCard, marginParams(bottom = 20))

        home.addView(sectionHeading("PREFERENCES", "Fine-tune your tunnel"), marginParams(bottom = 10))
        strictTlsSwitch = Switch(this).apply {
            text = "Strict security"
            setTextColor(TEXT_PRIMARY)
            textSize = 14f
            isChecked = strictTlsVerify
            setPadding(dp(14), dp(13), dp(14), dp(13))
            setOnCheckedChangeListener { _, checked ->
                strictTlsVerify = checked
                SecureStorage.setStrictTlsVerify(this@MainActivity, checked)
                reparseNodes(initial = false)
                setBanner(if (checked) "Strict security on. Reconnect to apply."
                    else "Unencrypted and unverified links allowed. Reconnect to apply.", isError = !checked)
            }
        }
        perAppBtn = row("Apps", PerAppPrefs.summaryText(perAppMode, selectedPackages.size)) { showPerAppDialog() }
        bypassBtn = row("Bypass domains", "${bypassDomains.size} rules") { showBypassDomainsDialog() }
        lanBtn = row("LAN sharing", if (lanShare.enabled) "On · port ${lanShare.port}" else "Off") { showLanShareDialog() }
        val preferences = column(SURFACE).apply {
            background = roundedBox(SURFACE, BORDER_MUTED, radiusDp = 18)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(strictTlsSwitch)
            addView(divider())
            addView(perAppBtn)
            addView(divider())
            addView(bypassBtn)
            addView(divider())
            addView(lanBtn)
        }
        home.addView(preferences, marginParams(bottom = 14))
        val wipeButton = flatButton("Wipe saved links and logs") {
            linksDirty = false
            SecureStorage.wipeLinks(this)
            shareInput = ""
            linkInput.setText("")
            selectedNodeTag = null
            latencyMap.clear()
            clearLog()
            setBanner("Saved links and logs wiped.")
        }.apply {
            gravity = Gravity.CENTER
            setTextColor(ERROR_RED)
            textSize = 12f
            minHeight = dp(44)
        }
        home.addView(wipeButton)

        // Server page.
        val servers = column(BG).apply { setPadding(dp(18), dp(10), dp(18), dp(24)) }
        nodesHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, 0, 0, dp(10))
        }
        nodesTitleView = label("Servers", 22f, TEXT_PRIMARY).apply { setTypeface(null, Typeface.BOLD) }
        nodesHeaderRow.addView(nodesTitleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        pingAllBtn = flatButton("TEST ALL") { pingAllNodes() }.apply {
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            letterSpacing = 0.06f
            background = roundedBox(SURFACE_ELEVATED, BORDER_MUTED, radiusDp = 14)
            setPadding(dp(12), dp(7), dp(12), dp(7))
        }
        nodesHeaderRow.addView(pingAllBtn)
        servers.addView(nodesHeaderRow)
        val emptyCard = column(SURFACE_ELEVATED).apply {
            background = roundedBox(SURFACE_ELEVATED, BORDER_MUTED, radiusDp = 18)
            setPadding(dp(18), dp(20), dp(18), dp(20))
        }
        emptyCard.addView(label("NO SERVERS ADDED", 10f, ACCENT_SAGE).apply {
            letterSpacing = 0.12f
            setTypeface(null, Typeface.BOLD)
        })
        emptyCard.addView(label("Your server list is waiting.", 18f, TEXT_PRIMARY).apply {
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(9), 0, dp(5))
        })
        emptyCard.addView(label("Paste a share link or subscription on the Home tab to get started.", 13f, TEXT_SECONDARY))
        val emptyNodes = emptyCard
        emptyNodesView = emptyCard
        servers.addView(emptyNodes, marginParams(top = 4, bottom = 12))
        nodesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        servers.addView(nodesContainer)

        // Activity page.
        val log = column(BG).apply { setPadding(dp(18), dp(10), dp(18), dp(24)) }
        val logHeading = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val logTitle = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label("ACTIVITY", 10f, ACCENT_SAGE).apply {
                letterSpacing = 0.14f
                setTypeface(null, Typeface.BOLD)
            })
            addView(label("Connection log", 22f, TEXT_PRIMARY).apply {
                setTypeface(null, Typeface.BOLD)
                setPadding(0, dp(4), 0, 0)
            })
        }
        logHeading.addView(logTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        logHeading.addView(flatButton("CLEAR") { clearLog() }.apply {
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            letterSpacing = 0.08f
            background = roundedBox(SURFACE_ELEVATED, BORDER_MUTED, radiusDp = 12)
            setPadding(dp(12), dp(7), dp(12), dp(7))
        })
        log.addView(logHeading, marginParams(bottom = 14))
        val logCard = column(SURFACE).apply {
            background = roundedBox(SURFACE, BORDER_MUTED, radiusDp = 18)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        logsView = label("", 11.5f, TEXT_SECONDARY).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setLineSpacing(dp(3).toFloat(), 1f)
            minHeight = dp(180)
        }
        logCard.addView(logsView)
        log.addView(logCard)
        log.addView(label("Recent events reported by the sing-box core appear here.", 11f, TEXT_SECONDARY).apply {
            setPadding(dp(2), dp(10), dp(2), 0)
        })

        val pages = listOf(home, servers, log).map { page ->
            ScrollView(this).apply {
                setBackgroundColor(BG)
                isFillViewport = true
                clipToPadding = false
                addView(page)
            }
        }
        pages.forEach { root.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)) }

        // Compact bottom navigation.
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = roundedBox(SURFACE, BORDER_MUTED, radiusDp = 18)
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        val navItems = mutableListOf<LinearLayout>()
        val navIcons = listOf("⌂", "◈", "≋")
        val navLabels = listOf("HOME", "SERVERS", "ACTIVITY")
        fun showTab(index: Int) {
            pages.forEachIndexed { i, view -> view.visibility = if (i == index) View.VISIBLE else View.GONE }
            navItems.forEachIndexed { i, item ->
                val selected = i == index
                item.background = if (selected) roundedBox(SELECTED_BG, SELECTED_BG, radiusDp = 13) else null
                (item.getChildAt(0) as TextView).setTextColor(if (selected) ACCENT_SAGE else TEXT_SECONDARY)
                (item.getChildAt(1) as TextView).setTextColor(if (selected) TEXT_PRIMARY else TEXT_SECONDARY)
            }
            emptyNodesView.visibility = if (parsedNodes.isEmpty()) View.VISIBLE else View.GONE
        }
        navLabels.forEachIndexed { index, name ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(8), dp(4), dp(8))
                isClickable = true
                isFocusable = true
                setOnClickListener { showTab(index) }
                addView(label(navIcons[index], 17f, TEXT_SECONDARY).apply { gravity = Gravity.CENTER })
                addView(label(name, 9f, TEXT_SECONDARY).apply {
                    gravity = Gravity.CENTER
                    letterSpacing = 0.08f
                    setTypeface(null, Typeface.BOLD)
                    setPadding(0, dp(3), 0, 0)
                })
            }
            navItems.add(item)
            tabs.addView(item, LinearLayout.LayoutParams(0, dp(54), 1f))
        }
        root.addView(tabs, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(18), dp(8), dp(18), dp(8))
        })

        // A quiet inline message and a persistent primary action remain visible on every page.
        bannerView = label("", 11.5f, ACCENT_SAGE).apply {
            setPadding(dp(18), dp(5), dp(18), dp(4))
            visibility = View.GONE
        }
        root.addView(bannerView)
        connectBtn = Button(this).apply {
            isAllCaps = false
            stateListAnimator = null
            textSize = 14f
            letterSpacing = 0.09f
            setTypeface(null, Typeface.BOLD)
            minHeight = dp(56)
            setOnClickListener {
                if (isRunning) startService(BoxVpnService.stopIntent(this@MainActivity))
                else connectWithValidation()
            }
        }
        root.addView(connectBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply {
            setMargins(dp(18), dp(4), dp(18), dp(12))
        })
        showTab(0)
        return root
    }

    private fun metricBlock(caption: String, value: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(label(caption, 9f, TEXT_SECONDARY).apply {
            letterSpacing = 0.12f
            setTypeface(null, Typeface.BOLD)
        })
        addView(label(value, 12f, TEXT_PRIMARY).apply {
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(4), 0, 0)
        })
    }

    private fun sectionHeading(kicker: String, title: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(label(kicker, 9.5f, ACCENT_SAGE).apply {
            letterSpacing = 0.15f
            setTypeface(null, Typeface.BOLD)
        })
        addView(label(title, 19f, TEXT_PRIMARY).apply {
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(3), 0, 0)
        })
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
        setTextColor(ACCENT_SAGE)
        setOnClickListener { onClick() }
    }

    private fun settingRowText(title: String, detail: String): CharSequence {
        val text = android.text.SpannableString("$title\n$detail")
        val detailStart = title.length + 1
        text.setSpan(android.text.style.StyleSpan(Typeface.BOLD), 0, title.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(android.text.style.RelativeSizeSpan(0.82f), detailStart, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(android.text.style.ForegroundColorSpan(TEXT_SECONDARY), detailStart, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return text
    }

    private fun row(title: String, detail: String, onClick: () -> Unit) = flatButton("", onClick).apply {
        text = settingRowText(title, detail)
        textSize = 14f
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        setTextColor(TEXT_PRIMARY)
        minHeight = dp(62)
        stateListAnimator = null
        setPadding(dp(14), dp(9), dp(14), dp(9))
        isSingleLine = false
    }

    private fun divider() = View(this).apply {
        setBackgroundColor(BORDER_MUTED)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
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
        bannerView.setTextColor(if (isError) ERROR_RED else ACCENT_SAGE)
        bannerView.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun updateConnectionUi() {
        val sharedAt = if (isRunning && lanShare.enabled) {
            LanShare.localAddresses().joinToString { "$it:${lanShare.port}" }
        } else ""
        statusView.text = if (isRunning) "CONNECTED" else "DISCONNECTED"
        statusView.setTextColor(if (isRunning) PING_GREEN else TEXT_SECONDARY)
        statusView.background = roundedBox(
            if (isRunning) SELECTED_BG else SURFACE_ELEVATED,
            if (isRunning) BORDER_MUTED else BORDER_MUTED,
            radiusDp = 20
        )
        heroTitleView.text = if (isRunning) "Tunnel active.\nTraffic is routed." else "Your network,\nyour rules."
        heroSubtitleView.text = when {
            !isRunning -> "Connect to route your device traffic through your selected sing-box server."
            sharedAt.isNotEmpty() -> "Your VPN tunnel is active. LAN sharing is available at $sharedAt."
            else -> "Your VPN tunnel is active. Device traffic is being sent through the selected outbound."
        }
        connectBtn.text = if (isRunning) "DISCONNECT VPN" else "CONNECT VPN"
        connectBtn.background = if (isRunning) {
            roundedBox(SELECTED_BG, ACCENT_SAGE, strokeDp = 1, radiusDp = 18)
        } else {
            roundedBox(ACCENT_SAGE, ACCENT_SAGE, strokeDp = 1, radiusDp = 18)
        }
        connectBtn.setTextColor(if (isRunning) TEXT_PRIMARY else BG)
        updateMetricsUi()
    }

    private fun updateMetricsUi() {
        if (!::serverMetricValueView.isInitialized) return
        serverMetricValueView.text = "${parsedNodes.size} ready"
        routeMetricValueView.text = when {
            selectedNodeTag == null -> "AUTO SELECT"
            else -> parsedNodes.firstOrNull { it.tag == selectedNodeTag }?.displayName?.uppercase()?.take(18) ?: "MANUAL"
        }
    }

    private fun reparseNodes(initial: Boolean) {
        parsedNodes = runCatching { ConfigGenerator.extractNodeSummaries(shareInput, strictTlsVerify) }.getOrDefault(emptyList())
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
        updateMetricsUi()
        if (::emptyNodesView.isInitialized) {
            emptyNodesView.visibility = if (parsedNodes.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun renderNodeList() {
        nodesContainer.removeAllViews()
        if (parsedNodes.isEmpty()) {
            nodesHeaderRow.visibility = View.GONE
            return
        }

        nodesHeaderRow.visibility = View.VISIBLE
        nodesTitleView.text = "Servers · ${parsedNodes.size}"
        pingAllBtn.isEnabled = !isPingingAll
        pingAllBtn.text = if (isPingingAll) "Pinging..." else "Ping All"

        if (parsedNodes.size > 1) {
            val autoSelected = selectedNodeTag == null
            val autoCard = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBox(
                    fillColor = if (autoSelected) SELECTED_BG else SURFACE_ELEVATED,
                    strokeColor = if (autoSelected) ACCENT_SAGE else BORDER_MUTED,
                    strokeDp = 1,
                    radiusDp = 17
                )
                setPadding(dp(15), dp(14), dp(15), dp(14))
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
                        text = when {
                            parsedNodes.all { it.supportsUdp } -> "urltest probes every 10m (pauses when idle)"
                            parsedNodes.any { it.supportsUdp } -> "Auto prefers UDP-capable nodes for calls"
                            else -> "No UDP-capable nodes detected; voice calls may fail"
                        }
                        setTextColor(TEXT_SECONDARY)
                        textSize = 12f
                    })
                }
                addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                if (autoSelected) {
                    addView(TextView(this@MainActivity).apply {
                        text = "ACTIVE"
                        setTextColor(ACCENT_SAGE)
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
                pingMs == null -> ACCENT_SAGE
                pingMs < 0 -> ERROR_RED
                pingMs < 150 -> PING_GREEN
                pingMs < 350 -> PING_AMBER
                else -> ERROR_RED
            }

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBox(
                    fillColor = if (isSelected) SELECTED_BG else SURFACE_ELEVATED,
                    strokeColor = if (isSelected) ACCENT_SAGE else BORDER_MUTED,
                    strokeDp = 1,
                    radiusDp = 17
                )
                setPadding(dp(12), dp(12), dp(12), dp(12))
                if (parsedNodes.size > 1) {
                    setOnClickListener { selectNode(node.tag) }
                }

                addView(TextView(this@MainActivity).apply {
                    text = node.protocol
                    setTextColor(ACCENT_SAGE)
                    textSize = 11f
                    setTypeface(null, Typeface.BOLD)
                    background = roundedBox(BG, BORDER_MUTED, strokeDp = 1, radiusDp = 8)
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
                        text = if (node.supportsUdp) "${node.server}:${node.port}"
                            else "${node.server}:${node.port} · TCP-only"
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
        updateMetricsUi()
    }

    private fun pingAllNodes() {
        val snapshot = parsedNodes.toList()
        if (snapshot.isEmpty() || isPingingAll) return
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
                        val ms = latencyMap[latencyKey(it)]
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
        bypassBtn.text = settingRowText("Bypass domains", "${bypassDomains.size} rules")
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
        "LAN Sharing: " + if (lanShare.enabled) "On (port ${lanShare.port})" else "Off"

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
        lanBtn.text = settingRowText("LAN sharing", if (lanShare.enabled) "On · port ${lanShare.port}" else "Off")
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
            setTextColor(ACCENT_SAGE)
        }
        val clearBtn = Button(this).apply {
            text = "Clear (${draftSelected.size})"
            isAllCaps = false
            textSize = 11.5f
            background = null
            setTextColor(ACCENT_SAGE)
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
            .setTitle("Per-App Proxy Routing")
            .setView(root)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                perAppMode = draftMode
                selectedPackages = draftSelected.toSet()
                PerAppPrefs.saveSettings(this, perAppMode, selectedPackages)
                perAppBtn.text = settingRowText("Apps", PerAppPrefs.summaryText(perAppMode, selectedPackages.size))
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
