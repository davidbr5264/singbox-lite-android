package com.example.singboxlite.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.annotation.TargetApi
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.service.quicksettings.TileService
import android.system.OsConstants
import com.example.singboxlite.MainActivity
import com.example.singboxlite.R
import com.example.singboxlite.config.AutoConnect
import com.example.singboxlite.config.ConfigGenerator
import com.example.singboxlite.config.PerAppMode
import com.example.singboxlite.config.SecureStorage
import com.example.singboxlite.config.WifiNames
import io.nekohasekai.libbox.*
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class BoxVpnService : VpnService(), PlatformInterface, CommandServerHandler {

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val ACTION_RELOAD = "ACTION_RELOAD"
        const val ACTION_URL_TEST = "ACTION_URL_TEST"
        const val ACTION_WATCH = "ACTION_WATCH"
        const val ACTION_AUTO_SYNC = "ACTION_AUTO_SYNC"
        const val ACTION_AUTO_OFF = "ACTION_AUTO_OFF"
        const val EXTRA_STRICT_TLS = "EXTRA_STRICT_TLS"
        const val EXTRA_SELECTED_NODE = "EXTRA_SELECTED_NODE"
        const val EXTRA_PER_APP_MODE = "EXTRA_PER_APP_MODE"
        const val EXTRA_PER_APP_PACKAGES = "EXTRA_PER_APP_PACKAGES"
        private const val CHANNEL_ID = "singbox_vpn_channel"
        private const val NOTIFICATION_ID = 1
        private const val WATCH_STATUS = "Auto-connect: waiting for an untrusted Wi-Fi"
        private const val WATCH_DEBOUNCE_MS = 1_500L
        private const val DNS_TIMEOUT_SECONDS = 10L
        private const val RCODE_SERVFAIL = 2
        private const val CORE_MEMORY_LIMIT_BYTES = 60L * 1024 * 1024 // libbox applies 4/5 of it: 48 MiB Go heap soft limit
        private val ansiRegex = Regex("\u001B\\[[0-9;]*m")
        private val importantLevels = listOf("WARN", "ERROR", "FATAL", "PANIC")

        fun startIntent(
            context: Context,
            strictTls: Boolean,
            selectedNode: String?,
            perAppMode: PerAppMode,
            perAppPackages: Set<String>
        ): Intent = Intent(context, BoxVpnService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_STRICT_TLS, strictTls)
            putExtra(EXTRA_SELECTED_NODE, selectedNode)
            putExtra(EXTRA_PER_APP_MODE, perAppMode.name)
            putStringArrayListExtra(EXTRA_PER_APP_PACKAGES, ArrayList(perAppPackages))
        }

        fun reloadIntent(
            context: Context,
            strictTls: Boolean,
            selectedNode: String?
        ): Intent = Intent(context, BoxVpnService::class.java).apply {
            action = ACTION_RELOAD
            putExtra(EXTRA_STRICT_TLS, strictTls)
            putExtra(EXTRA_SELECTED_NODE, selectedNode)
        }

        fun stopIntent(context: Context): Intent =
            Intent(context, BoxVpnService::class.java).apply { action = ACTION_STOP }

        /** Starts with the saved settings: no extras, so the service reads everything from storage. */
        fun autoStartIntent(context: Context): Intent =
            Intent(context, BoxVpnService::class.java).apply { action = ACTION_START }

        fun urlTestIntent(context: Context): Intent =
            Intent(context, BoxVpnService::class.java).apply { action = ACTION_URL_TEST }

        /** Use with startForegroundService: keeps the service alive to watch for untrusted Wi-Fi. */
        fun watchIntent(context: Context): Intent =
            Intent(context, BoxVpnService::class.java).apply { action = ACTION_WATCH }

        /** Use with startService: re-reads the auto-connect settings (e.g. after they were switched off). */
        fun autoSyncIntent(context: Context): Intent =
            Intent(context, BoxVpnService::class.java).apply { action = ACTION_AUTO_SYNC }
    }

    private val coreExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sb-core").apply { isDaemon = true }
    }
    private val dnsExecutor: ExecutorService = ThreadPoolExecutor(
        0, 2, 10L, TimeUnit.SECONDS, LinkedBlockingQueue()
    )
    private val isDestroying = AtomicBoolean(false)
    private val sessionGeneration = AtomicLong(0L)
    private val reloadRequest = AtomicLong(0L)
    // Profile of the config being run; only touched on the core thread.
    private var builtProfileId = ""
    private var runningProfileId = ""

    @Volatile
    private var commandServer: CommandServer? = null
    @Volatile
    private var tunFd: ParcelFileDescriptor? = null
    @Volatile
    private var activeUnderlyingNetwork: Network? = null

    private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private val networkThread = lazy { HandlerThread("sb-network").apply { start() } }
    private var lastReportedInterface: String = ""
    @Volatile
    private var lastInterfaceState = ""
    private var lastNotificationStatus: String = ""
    private var pendingPerAppMode: PerAppMode? = null
    private var pendingPerAppPackages: Set<String>? = null
    // Refreshed with every config build (start and reload), so that openTun() needs no storage read.
    @Volatile
    private var lanSharingEnabled = false
    @Volatile
    private var storedPerAppMode = PerAppMode.ALL
    @Volatile
    private var storedPerAppPackages: Set<String> = emptySet()
    private var contentIntent: PendingIntent? = null
    private var disconnectAction: Notification.Action? = null
    private var autoOffAction: Notification.Action? = null

    // Auto-connect. The watcher keeps this service in the foreground while the tunnel is down.
    @Volatile
    private var tunnelWanted = false
    @Volatile
    private var autoStarted = false
    @Volatile
    private var watchWanted = false
    @Volatile
    private var autoConnectCfg = AutoConnect()
    @Volatile
    private var wifiNetwork: Network? = null
    @Volatile
    private var wifiSsid: String? = null
    @Volatile
    private var suppressedHandle = 0L
    private var watchCallback: ConnectivityManager.NetworkCallback? = null
    private val networkHandler by lazy { Handler(networkThread.value.looper) }
    private val autoEvalRunnable = Runnable { evaluateAuto() }

    private val latencyBusy = AtomicBoolean(false)
    private val latencyExecutorLazy = lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "sb-latency").apply { isDaemon = true } }
    }
    private var idleReceiver: BroadcastReceiver? = null
    private val notificationLock = Any()
    private var speedLine = ""
    private val trafficMonitor = TrafficMonitor(::showTraffic)
    private val ifIndexCache = ConcurrentHashMap<String, Int>()

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "VPN Status", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
        )
        contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        disconnectAction = Notification.Action.Builder(
            null,
            "Disconnect",
            stopPendingIntent
        ).build()
        val autoOffPendingIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, BoxVpnService::class.java).apply { action = ACTION_AUTO_OFF },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        autoOffAction = Notification.Action.Builder(
            null,
            "Turn off",
            autoOffPendingIntent
        ).build()
    }

    private fun tunnelActive(): Boolean = tunnelWanted || commandServer != null

    private fun enterForeground(status: String, watching: Boolean = false) {
        val notification = buildNotification(status, watching)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildConfigForIntent(intent: Intent?): Pair<String, String?> {
        builtProfileId = SecureStorage.loadProfiles(this).activeId
        val rawLinks = SecureStorage.loadLinks(this)
        val settings = SecureStorage.loadSettings(this)
        val lanShare = settings.lanShare
        lanSharingEnabled = lanShare.enabled
        storedPerAppMode = settings.perAppMode
        storedPerAppPackages = settings.perAppPackages
        autoConnectCfg = settings.autoConnect
        watchWanted = settings.autoConnect.onUntrustedWifi
        pendingPerAppMode = intent?.getStringExtra(EXTRA_PER_APP_MODE)?.let(PerAppMode::fromName)
        pendingPerAppPackages = intent?.getStringArrayListExtra(EXTRA_PER_APP_PACKAGES)?.toSet()
        val strictTls = intent?.getBooleanExtra(EXTRA_STRICT_TLS, settings.strictTlsVerify) ?: settings.strictTlsVerify
        val selectedNode = intent?.getStringExtra(EXTRA_SELECTED_NODE) ?: settings.selectedNodeTag
        val result = ConfigGenerator.buildConfigFromInput(
            rawInput = rawLinks,
            strictTlsVerify = strictTls,
            selectedNodeTag = selectedNode,
            bypassDomains = settings.bypassDomains,
            lanShare = lanShare
        )
        File(filesDir, "cache.db").delete() // DNS history written by earlier versions
        if (result.skippedLinks > 0) appendLog("WARN: Skipped ${result.skippedLinks} invalid, unsupported or duplicate link(s).")
        if (lanShare.enabled && !lanShare.requireAuth) appendLog("WARN: LAN sharing has no password.")
        return result.json to selectedNode
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START, SERVICE_INTERFACE -> beginStart(intent, null)
            null -> {
                // The system restarted the service after killing its process.
                if (VpnStateBridge.wasRunning(this)) {
                    beginStart(null, null)
                } else {
                    enterForeground(WATCH_STATUS, watching = true)
                    syncAutoConnect()
                }
            }
            ACTION_WATCH -> {
                // Must reach startForeground whenever it was started with startForegroundService.
                if (tunnelActive()) {
                    enterForeground(lastNotificationStatus.ifEmpty { "Connected" })
                } else {
                    enterForeground(WATCH_STATUS, watching = true)
                }
                syncAutoConnect()
            }
            ACTION_AUTO_SYNC -> syncAutoConnect()
            ACTION_AUTO_OFF -> {
                if (!coreExecutor.isShutdown) {
                    coreExecutor.execute {
                        runCatching {
                            SecureStorage.setAutoConnect(
                                this,
                                SecureStorage.getAutoConnect(this).copy(onUntrustedWifi = false)
                            )
                        }
                        applyAutoConnectSettings()
                    }
                }
            }
            ACTION_URL_TEST -> runLatencyTest()
            ACTION_RELOAD -> {
                val server = commandServer ?: return START_STICKY
                val gen = sessionGeneration.get()
                val request = reloadRequest.incrementAndGet()
                if (!coreExecutor.isShutdown) {
                    coreExecutor.execute {
                        if (sessionGeneration.get() != gen || isDestroying.get()) return@execute
                        // Tapping through servers queues several reloads; only the newest one matters.
                        if (reloadRequest.get() != request) return@execute
                        withStartupWakeLock("singbox:reload") {
                            val (updatedJson, selectedNode) = runCatching { buildConfigForIntent(intent) }
                                .getOrElse {
                                    appendLog("ERROR: Reload failed: ${it.message}")
                                    // The same profile's tunnel is kept. Another profile's must not keep
                                    // running under the new profile's name.
                                    if (SecureStorage.loadProfiles(this).activeId != runningProfileId &&
                                        sessionGeneration.get() == gen
                                    ) {
                                        stopCore(asyncClose = false)
                                    }
                                    return@withStartupWakeLock
                                }
                            if (sessionGeneration.get() != gen) return@withStartupWakeLock
                            trafficMonitor.stop()
                            trafficMonitor.carryOver()
                            runCatching {
                                server.startOrReloadService(updatedJson, OverrideOptions())
                                runningProfileId = builtProfileId
                                val activeLabel = selectedNode?.let(ConfigGenerator::displayName) ?: "Auto"
                                appendLog("INFO: Tunnel reloaded ($activeLabel)")
                                updateNotification("Connected ($activeLabel)")
                                if (screenOn()) trafficMonitor.start()
                            }.onFailure {
                                // libbox has already closed the old instance: don't keep a dead tunnel "Connected".
                                appendLog("FATAL: Reload failed: ${it.message}")
                                if (sessionGeneration.get() == gen) stopCore(asyncClose = false)
                            }
                        }
                    }
                }
            }
            ACTION_STOP -> {
                sessionGeneration.incrementAndGet()
                stopCore(asyncClose = true)
            }
        }
        return START_STICKY
    }

    /** [autoReason] is logged for starts the user did not press; null for a normal start. */
    private fun beginStart(intent: Intent?, autoReason: String?) {
        enterForeground("Connecting...")
        tunnelWanted = true
        autoStarted = autoReason != null
        val gen = sessionGeneration.incrementAndGet()
        VpnStateBridge.clearLogs(this)
        trafficMonitor.reset()
        autoReason?.let { appendLog(it) }

        if (!coreExecutor.isShutdown) {
            // Keystore decryption and link parsing stay off the main thread.
            coreExecutor.execute {
                if (sessionGeneration.get() != gen || isDestroying.get()) return@execute
                withStartupWakeLock("singbox:start") {
                    val (configJson, selectedNode) = runCatching { buildConfigForIntent(intent) }
                        .getOrElse {
                            appendLog("FATAL: ${it.message}")
                            if (sessionGeneration.get() == gen) stopCore(asyncClose = false)
                            return@withStartupWakeLock
                        }
                    if (watchWanted) startWatching()
                    startCore(gen, configJson, selectedNode)
                }
            }
        }
    }

    // ---- Auto-connect ------------------------------------------------------------------------------

    private fun syncAutoConnect() {
        if (!coreExecutor.isShutdown) coreExecutor.execute { applyAutoConnectSettings() }
    }

    private fun applyAutoConnectSettings() {
        if (isDestroying.get()) return
        val cfg = runCatching { SecureStorage.getAutoConnect(this) }.getOrDefault(AutoConnect())
        autoConnectCfg = cfg
        watchWanted = cfg.onUntrustedWifi
        if (watchWanted) {
            startWatching()
            if (!tunnelActive()) enterForeground(WATCH_STATUS, watching = true)
            scheduleAutoEvaluation(0L)
        } else {
            stopWatching()
            if (!tunnelActive()) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun startWatching() {
        if (watchCallback != null || isDestroying.get()) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val callback: ConnectivityManager.NetworkCallback =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) LocationWatchCallback() else PlainWatchCallback()
        runCatching { cm.registerNetworkCallback(request, callback, networkHandler) }
            .onSuccess { watchCallback = callback }
            .onFailure { appendLog("ERROR: Cannot watch Wi-Fi: ${it.message}") }
    }

    private fun stopWatching() {
        if (networkThread.isInitialized()) networkHandler.removeCallbacks(autoEvalRunnable)
        val callback = watchCallback
        watchCallback = null
        if (callback != null) {
            runCatching {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(callback)
            }
        }
        wifiNetwork = null
        wifiSsid = null
    }

    private inner class PlainWatchCallback : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = onWifiChanged(network, null)
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
            onWifiChanged(network, networkCapabilities)
        override fun onLost(network: Network) = onWifiLost(network)
    }

    // Android 12+ only reports the Wi-Fi name in the capabilities when asked for it at registration.
    @TargetApi(Build.VERSION_CODES.S)
    private inner class LocationWatchCallback :
        ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
        override fun onAvailable(network: Network) = onWifiChanged(network, null)
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
            onWifiChanged(network, networkCapabilities)
        override fun onLost(network: Network) = onWifiLost(network)
    }

    private fun onWifiChanged(network: Network, caps: NetworkCapabilities?) {
        if (wifiNetwork != network) {
            wifiNetwork = network
            wifiSsid = null
        }
        WifiNames.fromCapabilities(caps)?.let { wifiSsid = it }
        scheduleAutoEvaluation(WATCH_DEBOUNCE_MS)
    }

    private fun onWifiLost(network: Network) {
        if (wifiNetwork == network) {
            wifiNetwork = null
            wifiSsid = null
        }
        scheduleAutoEvaluation(WATCH_DEBOUNCE_MS)
    }

    private fun scheduleAutoEvaluation(delayMs: Long) {
        if (isDestroying.get() || watchCallback == null) return
        networkHandler.removeCallbacks(autoEvalRunnable)
        networkHandler.postDelayed(autoEvalRunnable, delayMs)
    }

    /** Runs on the network thread, a moment after the last Wi-Fi event. */
    private fun evaluateAuto() {
        if (isDestroying.get() || watchCallback == null) return
        val cfg = autoConnectCfg
        if (!cfg.onUntrustedWifi) return
        val network = wifiNetwork ?: return
        val ssid = wifiSsid ?: WifiNames.fromWifiManager(this)
        val trusted = cfg.isTrusted(ssid)

        if (tunnelActive()) {
            if (trusted && autoStarted) {
                appendLog("INFO: Trusted Wi-Fi: stopping the auto-started tunnel.")
                sessionGeneration.incrementAndGet()
                stopCore(asyncClose = true)
            }
            return
        }
        if (trusted || network.networkHandle == suppressedHandle) return
        if (!SecureStorage.hasSavedLinks(this) || VpnService.prepare(this) != null) return
        beginStart(null, "INFO: Auto-connect on an untrusted Wi-Fi.")
    }

    // ---- Real latency ------------------------------------------------------------------------------

    private fun runLatencyTest() {
        if (commandServer == null) {
            RealLatency.publish(this, RealLatency.Result(emptyMap(), "Not connected."))
            return
        }
        if (!latencyBusy.compareAndSet(false, true)) return
        latencyExecutorLazy.value.execute {
            try {
                val result = runCatching { RealLatency.measure() }
                    .getOrElse { RealLatency.Result(emptyMap(), it.message ?: "The test failed.") }
                RealLatency.publish(this, result)
            } finally {
                latencyBusy.set(false)
            }
        }
    }

    // ---- Traffic -----------------------------------------------------------------------------------

    private fun screenOn(): Boolean =
        (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive != false

    /** Called on a core thread every few seconds while the screen is on. */
    private fun showTraffic(traffic: Traffic) {
        traffic.broadcast(this)
        synchronized(notificationLock) {
            // A late sample must not bring back a notification that stopCore() has removed.
            if (!tunnelWanted) return
            val line = traffic.speedText(this)
            if (line == speedLine) return
            speedLine = line
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(lastNotificationStatus))
        }
    }

    // ---- Doze --------------------------------------------------------------------------------------

    // Lets the core stop its timers and drop idle connections while the device sleeps.
    private fun registerIdleReceiver() {
        if (idleReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action
                if (action == Intent.ACTION_SCREEN_ON || action == Intent.ACTION_SCREEN_OFF) {
                    if (coreExecutor.isShutdown) return
                    coreExecutor.execute {
                        if (commandServer != null && screenOn()) {
                            trafficMonitor.start()
                        } else {
                            trafficMonitor.stop()
                            // Hand buffers left over from screen-on traffic back to Android.
                            if (commandServer != null) Libbox.releaseMemory()
                        }
                    }
                    return
                }
                val idle = (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isDeviceIdleMode == true
                if (coreExecutor.isShutdown) return
                coreExecutor.execute {
                    val server = commandServer ?: return@execute
                    runCatching { if (idle) server.pause() else server.wake() }
                }
            }
        }
        val filter = IntentFilter(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED).apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
            idleReceiver = receiver
        }
    }

    private fun unregisterIdleReceiver() {
        val receiver = idleReceiver ?: return
        idleReceiver = null
        runCatching { unregisterReceiver(receiver) }
    }

    private inline fun withStartupWakeLock(tag: String, block: () -> Unit) {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wl = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag)?.apply {
                setReferenceCounted(false)
                acquire(15_000L)
            }
        }.getOrNull()
        try {
            block()
        } finally {
            runCatching { if (wl?.isHeld == true) wl.release() }
        }
    }

    private fun setRunningState(running: Boolean) {
        VpnStateBridge.setRunning(this, running)
        runCatching {
            TileService.requestListeningState(this, ComponentName(this, BoxTileService::class.java))
        }
    }

    @Synchronized
    private fun closeActiveCore() {
        runCatching { unregisterIdleReceiver() }
        runCatching { unregisterDefaultNetworkCallback() }
        trafficMonitor.stop()
        val srv = commandServer
        commandServer = null
        runCatching { srv?.closeService() }
        runCatching { srv?.close() }
        val fd = tunFd
        tunFd = null
        runCatching { fd?.close() }
    }

    private fun startCore(gen: Long, configJson: String, selectedNode: String?) {
        var localServer: CommandServer? = null
        try {
            if (commandServer != null || tunFd != null) {
                closeActiveCore()
            }
            if (sessionGeneration.get() != gen || isDestroying.get()) return

            val setup = SetupOptions().apply {
                basePath = filesDir.absolutePath
                workingPath = filesDir.absolutePath
                tempPath = cacheDir.absolutePath
                fixAndroidStack = true
                // Required for core logs: without it libbox never calls writeDebugMessage().
                debug = true
            }
            Libbox.setup(setup)
            val server = Libbox.newCommandServer(this, this)
            localServer = server
            // Go heap soft limit (libbox applies 4/5 of this value). Set only after the command server
            // exists, so that libbox does not also start its polling OOM-killer service.
            setup.oomKillerEnabled = true
            setup.oomMemoryLimit = CORE_MEMORY_LIMIT_BYTES
            Libbox.reloadSetupOptions(setup)
            server.start()
            server.startOrReloadService(configJson, OverrideOptions())

            if (sessionGeneration.get() != gen || isDestroying.get()) {
                runCatching { server.closeService() }
                runCatching { server.close() }
                val fd = tunFd
                tunFd = null
                runCatching { fd?.close() }
                return
            }

            commandServer = server
            runningProfileId = builtProfileId
            registerIdleReceiver()
            setRunningState(true)
            if (screenOn()) trafficMonitor.start()
            val activeLabel = selectedNode?.let(ConfigGenerator::displayName) ?: "Auto"
            appendLog("INFO: Tunnel active ($activeLabel | sing-box ${Libbox.version()}).")
            updateNotification("Connected ($activeLabel)")
        } catch (e: Exception) {
            if (commandServer == null && localServer != null) {
                runCatching { localServer.closeService() }
                runCatching { localServer.close() }
            }
            appendLog("FATAL: ${e.message}")
            if (sessionGeneration.get() == gen) {
                stopCore(asyncClose = false)
            }
        }
    }

    /** [resumeWatch]: fall back to waiting for an untrusted Wi-Fi (if enabled) instead of ending the service. */
    private fun stopCore(asyncClose: Boolean = true, resumeWatch: Boolean = true) {
        synchronized(notificationLock) {
            tunnelWanted = false
            speedLine = ""
        }
        autoStarted = false
        setRunningState(false)
        val watching = resumeWatch && watchWanted && watchCallback != null && !isDestroying.get()
        if (watching) {
            // A stop or a failed start on this network must not be undone by the watcher right away.
            suppressedHandle = wifiNetwork?.networkHandle ?: 0L
            enterForeground(WATCH_STATUS, watching = true)
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        val finish = {
            closeActiveCore()
            // A Connect that arrived while this stop was queued must not be killed by it.
            if (!watching && !tunnelWanted && !isDestroying.get()) {
                stopSelf()
            }
        }
        if (asyncClose && !coreExecutor.isShutdown) {
            coreExecutor.execute { finish() }
        } else {
            finish()
        }
    }

    private inline fun RoutePrefixIterator.forEachNonLoopback(action: (String, Int) -> Unit) {
        while (hasNext()) {
            val prefix = next()
            val addr = prefix.address()
            if (addr != "127.0.0.1" && !addr.startsWith("127.") && addr != "::1") {
                action(addr, prefix.prefix())
            }
        }
    }

    override fun openTun(options: TunOptions): Int {
        val builder = Builder()
            .setSession("sing-box Lite")
            .setMtu(options.mtu)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
            activeUnderlyingNetwork?.let { net ->
                runCatching { builder.setUnderlyingNetworks(arrayOf(net)) }
            }
        }

        var hasInet4 = false
        options.inet4Address.forEachNonLoopback { addr, pfx ->
            builder.addAddress(addr, pfx)
            hasInet4 = true
        }
        var hasInet6 = false
        options.inet6Address.forEachNonLoopback { addr, pfx ->
            builder.addAddress(addr, pfx)
            hasInet6 = true
        }

        if (options.autoRoute) {
            var addedRoute4 = false
            options.inet4RouteAddress.forEachNonLoopback { addr, pfx ->
                if (runCatching { builder.addRoute(addr, pfx) }.isSuccess) addedRoute4 = true
            }
            if (!addedRoute4 && hasInet4) builder.addRoute("0.0.0.0", 0)

            var addedRoute6 = false
            options.inet6RouteAddress.forEachNonLoopback { addr, pfx ->
                if (runCatching { builder.addRoute(addr, pfx) }.isSuccess) addedRoute6 = true
            }
            if (!addedRoute6 && hasInet6) builder.addRoute("::", 0)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                options.inet4RouteExcludeAddress.forEachNonLoopback { addr, pfx ->
                    runCatching { builder.excludeRoute(IpPrefix(InetAddress.getByName(addr), pfx)) }
                }
                options.inet6RouteExcludeAddress.forEachNonLoopback { addr, pfx ->
                    runCatching { builder.excludeRoute(IpPrefix(InetAddress.getByName(addr), pfx)) }
                }
            }
        }

        // Replies to LAN proxy clients must leave by Wi-Fi / hotspot, not loop into the TUN. The core
        // already sends private destinations direct. 172.16/12 stays: the TUN's own subnet is inside it.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && lanSharingEnabled) {
            builder.excludeRoute(IpPrefix(InetAddress.getByName("10.0.0.0"), 8))
            builder.excludeRoute(IpPrefix(InetAddress.getByName("192.168.0.0"), 16))
        }

        applyPerAppRouting(builder)

        var hasDnsServer = false
        val dnsServers = options.dnsServerAddress
        while (dnsServers.hasNext()) {
            val dnsServer = dnsServers.next()
            if (dnsServer.isNotEmpty()) {
                builder.addDnsServer(dnsServer)
                hasDnsServer = true
            }
        }
        if (!hasDnsServer && hasInet4) builder.addDnsServer("172.18.0.2")

        val pfd = builder.establish() ?: throw IllegalStateException("Failed to establish TUN")
        // A reload calls openTun() again; close the previous descriptor or it leaks and keeps the old TUN alive.
        val previous = tunFd
        tunFd = pfd
        runCatching { previous?.close() }
        return pfd.fd
    }

    private fun applyPerAppRouting(builder: Builder) {
        val mode = pendingPerAppMode ?: storedPerAppMode
        val rawSelected = pendingPerAppPackages ?: storedPerAppPackages
        val selected = rawSelected.filter { it.isNotBlank() && it != packageName }

        // This app must stay inside the VPN: the system stack accepts app TCP connections on a local
        // socket whose replies have to return through the TUN. The core's outbound sockets avoid the
        // loop individually through protect() in autoDetectInterfaceControl().
        when (mode) {
            PerAppMode.ALL -> appendLog("INFO: Per-app routing = All Apps")
            PerAppMode.INCLUDE -> {
                val addedCount = selected.count { runCatching { builder.addAllowedApplication(it) }.isSuccess }
                if (addedCount == 0) {
                    appendLog("WARN: Proxy Selected has 0 valid apps; defaulting to All Apps")
                } else {
                    builder.addAllowedApplication(packageName)
                    appendLog("INFO: Per-app routing = Proxy Only ($addedCount apps)")
                }
            }
            PerAppMode.EXCLUDE -> {
                val excludedCount = selected.count { runCatching { builder.addDisallowedApplication(it) }.isSuccess }
                appendLog("INFO: Per-app routing = Bypass ($excludedCount apps)")
            }
        }
    }

    override fun autoDetectInterfaceControl(fd: Int) {
        // An unprotected core socket would loop back into the TUN, so fail loudly instead.
        check(protect(fd)) { "VpnService.protect() failed" }
    }
    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int
    ): ConnectionOwner = ConnectionOwner()

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        lastInterfaceState = "" // a new listener has seen nothing yet
        pushCurrentUnderlyingNetwork(cm, listener)

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = reportNetwork(cm, network, listener)
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                reportNetwork(cm, network, listener, caps)
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) =
                reportNetwork(cm, network, listener, linkProperties = lp)
            override fun onLost(network: Network) {
                if (activeUnderlyingNetwork == network) activeUnderlyingNetwork = null
                pushCurrentUnderlyingNetwork(cm, listener)
            }
        }

        defaultNetworkCallback = callback
        runCatching { registerPhysicalNetworkCallback(cm, callback) }
            .onFailure { appendLog("ERROR: Cannot monitor the network: ${it.message}") }
    }

    // This app is inside its own VPN, so its "default network" is the TUN itself. Ask for the best
    // non-VPN network instead (NetworkRequest excludes VPNs unless told otherwise).
    private fun registerPhysicalNetworkCallback(cm: ConnectivityManager, callback: ConnectivityManager.NetworkCallback) {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .build()
        val handler = Handler(networkThread.value.looper)
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                cm.registerBestMatchingNetworkCallback(request, callback, handler)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> cm.requestNetwork(request, callback, handler)
            else -> cm.registerDefaultNetworkCallback(callback)
        }
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        unregisterDefaultNetworkCallback()
    }

    private fun unregisterDefaultNetworkCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        defaultNetworkCallback?.let { cb -> runCatching { cm?.unregisterNetworkCallback(cb) } }
        defaultNetworkCallback = null
        activeUnderlyingNetwork = null
        lastReportedInterface = ""
        lastInterfaceState = ""
        ifIndexCache.clear()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && tunFd != null) {
            runCatching { setUnderlyingNetworks(null) }
        }
    }

    private fun ConnectivityManager.isPhysicalInternet(network: Network?): NetworkCapabilities? {
        val caps = network?.let(::getNetworkCapabilities) ?: return null
        return caps.takeIf {
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
    }

    private fun pushCurrentUnderlyingNetwork(cm: ConnectivityManager, listener: InterfaceUpdateListener) {
        val active = cm.activeNetwork
        cm.isPhysicalInternet(active)?.let { caps ->
            reportNetwork(cm, active!!, listener, caps)
            return
        }

        // With the VPN already up (reload, network loss) activeNetwork is the VPN: prefer a validated,
        // unmetered physical network over whatever happens to be listed first.
        @Suppress("DEPRECATION")
        val fallback = cm.allNetworks
            .mapNotNull { net -> cm.isPhysicalInternet(net)?.let { net to it } }
            .maxByOrNull { (_, caps) ->
                (if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 2 else 0) +
                    (if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) 1 else 0)
            }?.first
        if (fallback != null) {
            reportNetwork(cm, fallback, listener)
        } else {
            activeUnderlyingNetwork = null
            lastReportedInterface = ""
            lastInterfaceState = ""
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && tunFd != null) {
                runCatching { setUnderlyingNetworks(null) }
            }
            runCatching { listener.updateDefaultInterface("", -1, false, false) }
        }
    }

    private fun reportNetwork(
        cm: ConnectivityManager,
        network: Network,
        listener: InterfaceUpdateListener,
        capabilities: NetworkCapabilities? = cm.getNetworkCapabilities(network),
        linkProperties: LinkProperties? = cm.getLinkProperties(network)
    ) {
        val lp = linkProperties ?: return
        val caps = capabilities ?: return
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return

        val networkChanged = activeUnderlyingNetwork != network
        activeUnderlyingNetwork = network
        if (networkChanged) ifIndexCache.clear() // a re-created interface can reuse its name
        if (networkChanged && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && tunFd != null) {
            runCatching { setUnderlyingNetworks(arrayOf(network)) }
        }

        val ifName = lp.interfaceName ?: return
        val ifIndex = ifIndexCache[ifName] ?: runCatching {
            NetworkInterface.getByName(ifName)?.index ?: -1
        }.getOrDefault(-1).also { idx -> if (idx >= 0) ifIndexCache[ifName] = idx }
        if (ifIndex < 0) return

        val isExpensive = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val isConstrained = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED)

        // Signal-strength changes also land here, and each update makes the core rescan every interface.
        val state = "$network|$ifName|$ifIndex|$isExpensive|$isConstrained|${lp.linkAddresses}|${lp.dnsServers}"
        if (state == lastInterfaceState) return

        runCatching {
            listener.updateDefaultInterface(ifName, ifIndex, isExpensive, isConstrained)
            lastInterfaceState = state
            if (lastReportedInterface != ifName) {
                lastReportedInterface = ifName
                appendLog("INFO: Underlying network interface = $ifName (index=$ifIndex)")
            }
        }
    }

    override fun localDNSTransport(): LocalDNSTransport = object : LocalDNSTransport {
        override fun raw(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
            val underlying = activeUnderlyingNetwork
            if (underlying == null) {
                ctx.errorCode(RCODE_SERVFAIL)
                return
            }
            try {
                val addresses = underlying.getAllByName(domain)
                    .filter { if (network == "ip6") it is Inet6Address else it is Inet4Address }
                ctx.success(addresses.mapNotNull { it.hostAddress }.joinToString("\n"))
            } catch (_: UnknownHostException) {
                ctx.errorCode(3) // NXDOMAIN
            } catch (_: Exception) {
                ctx.errorCode(RCODE_SERVFAIL)
            }
        }

        override fun exchange(ctx: ExchangeContext, message: ByteArray) {
            val underlying = activeUnderlyingNetwork
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || underlying == null) {
                ctx.errorCode(RCODE_SERVFAIL)
                return
            }
            // libbox reads the response as soon as exchange() returns, so block until DnsResolver answers.
            val done = CountDownLatch(1)
            val signal = CancellationSignal()
            ctx.onCancel {
                signal.cancel()
                done.countDown()
            }
            runCatching {
                DnsResolver.getInstance().rawQuery(
                    underlying,
                    message,
                    DnsResolver.FLAG_EMPTY,
                    dnsExecutor,
                    signal,
                    object : DnsResolver.Callback<ByteArray> {
                        override fun onAnswer(answer: ByteArray, rcode: Int) {
                            if (rcode == 0) ctx.rawSuccess(answer) else ctx.errorCode(rcode)
                            done.countDown()
                        }
                        override fun onError(error: DnsResolver.DnsException) {
                            ctx.errorCode(RCODE_SERVFAIL)
                            done.countDown()
                        }
                    }
                )
                if (!done.await(DNS_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    signal.cancel()
                    ctx.errorCode(RCODE_SERVFAIL)
                }
            }.onFailure {
                ctx.errorCode(RCODE_SERVFAIL)
            }
        }
    }

    override fun startNeighborMonitor(listener: NeighborUpdateListener) {}
    override fun closeNeighborMonitor(listener: NeighborUpdateListener) {}

    override fun getInterfaces(): NetworkInterfaceIterator {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        val libboxInterfaces = cm.allNetworks.mapNotNull { network ->
            val caps = cm.isPhysicalInternet(network) ?: return@mapNotNull null
            val lp = cm.getLinkProperties(network) ?: return@mapNotNull null
            val ifName = lp.interfaceName ?: return@mapNotNull null
            val sysIf = runCatching { NetworkInterface.getByName(ifName) }.getOrNull() ?: return@mapNotNull null
            if (!sysIf.isUp || sysIf.isLoopback) return@mapNotNull null

            val linkAddrs = lp.linkAddresses
            val cidrList = ArrayList<String>(linkAddrs.size)
            for (linkAddr in linkAddrs) {
                val hostAddr = linkAddr.address?.hostAddress?.substringBefore('%') ?: continue
                cidrList.add("$hostAddr/${linkAddr.prefixLength}")
            }
            if (cidrList.isEmpty()) return@mapNotNull null

            val rawDns = lp.dnsServers
            val dnsList = ArrayList<String>(rawDns.size)
            for (dns in rawDns) {
                dns.hostAddress?.substringBefore('%')?.let(dnsList::add)
            }
            // libbox decodes these as Linux IFF_* bits, not as Go net.Flags.
            var flags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            if (sysIf.supportsMulticast()) flags = flags or OsConstants.IFF_MULTICAST
            flags = flags or if (sysIf.isPointToPoint) OsConstants.IFF_POINTOPOINT else OsConstants.IFF_BROADCAST

            io.nekohasekai.libbox.NetworkInterface().apply {
                name = ifName
                index = sysIf.index
                mtu = runCatching { sysIf.mtu }.getOrDefault(1500).takeIf { it > 0 } ?: 1500
                type = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                    else -> Libbox.InterfaceTypeOther
                }
                this.flags = flags
                addresses = stringIteratorOf(cidrList)
                dnsServer = stringIteratorOf(dnsList)
                metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }
        }

        val iterator = libboxInterfaces.iterator()
        return object : NetworkInterfaceIterator {
            override fun hasNext(): Boolean = iterator.hasNext()
            override fun next(): io.nekohasekai.libbox.NetworkInterface = iterator.next()
        }
    }

    private fun stringIteratorOf(items: List<String>): StringIterator {
        val iterator = items.iterator()
        return object : StringIterator {
            override fun len(): Int = items.size
            override fun hasNext(): Boolean = iterator.hasNext()
            override fun next(): String = iterator.next()
        }
    }

    override fun underNetworkExtension(): Boolean = false
    override fun underAppStore(): Boolean = false
    override fun includeAllNetworks(): Boolean = false
    override fun clearDNSCache() {}
    override fun readWIFIState(): WIFIState? = null
    override fun sendNotification(notification: io.nekohasekai.libbox.Notification) {
        appendLog("${notification.title}: ${notification.body}")
    }
    override fun cancelNotification(identifier: String, typeID: Int) {}
    override fun checkPlatformShell() {}
    override fun usePlatformBridge(): Boolean = false
    override fun createBridge(options: BridgeOptions?): BridgeSession? = null
    override fun usePlatformShell(): Boolean = false
    override fun openShellSession(
        user: PlatformUser?, command: String?, env: StringIterator?, workingDir: String?, rows: Int, cols: Int
    ): ShellSession? = null
    override fun lookupUser(userName: String?): PlatformUser? = null
    override fun lookupSFTPServer(): String = ""
    override fun readSystemSSHHostKey(): String = ""
    override fun registerMyInterface(name: String?) {}
    override fun tailscaleHostname(): String = ""

    override fun serviceStop() {
        sessionGeneration.incrementAndGet()
        stopCore(asyncClose = true)
    }
    override fun serviceReload() {}
    override fun getSystemProxyStatus(): SystemProxyStatus? = null
    override fun setSystemProxyEnabled(isEnabled: Boolean) {}
    override fun connectSSHAgent(): Int = -1
    override fun triggerNativeCrash() {}
    // libbox sends every level here, including trace, so keep only warnings and errors.
    override fun writeDebugMessage(message: String) {
        // Runs for every core message: skip the colour codes by index and allocate only for kept lines.
        var start = 0
        while (message.startsWith("\u001B[", start)) {
            val end = message.indexOf('m', start)
            if (end < 0) break
            start = end + 1
        }
        if (importantLevels.none { message.startsWith(it, start) }) return
        appendLog(message.replace(ansiRegex, ""))
    }

    private fun appendLog(line: String) = VpnStateBridge.appendSanitizedLog(this, line)

    private fun buildNotification(status: String, watching: Boolean = false): Notification {
        lastNotificationStatus = status
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("sing-box Lite")
            .setContentText(status)
            .setSubText(speedLine.takeIf { !watching && it.isNotEmpty() })
            .setSmallIcon(R.drawable.ic_vpn_tile)
            .setContentIntent(contentIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .apply { (if (watching) autoOffAction else disconnectAction)?.let(::addAction) }
            .build()
    }

    private fun updateNotification(status: String) {
        if (status == lastNotificationStatus) return
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(status))
    }

    override fun onRevoke() {
        sessionGeneration.incrementAndGet()
        // Another VPN took over or the user revoked access: do not fight it by reconnecting.
        stopWatching()
        stopCore(asyncClose = true, resumeWatch = false)
        super.onRevoke()
    }

    override fun onDestroy() {
        isDestroying.set(true)
        sessionGeneration.incrementAndGet()
        stopWatching()
        stopCore(asyncClose = false)
        dnsExecutor.shutdownNow()
        if (latencyExecutorLazy.isInitialized()) latencyExecutorLazy.value.shutdownNow()
        if (networkThread.isInitialized()) networkThread.value.quitSafely()
        coreExecutor.shutdownNow()
        super.onDestroy()
    }
}
