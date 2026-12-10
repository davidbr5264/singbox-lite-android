package com.example.singboxlite.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.service.quicksettings.TileService
import android.system.Os
import com.example.singboxlite.R
import com.example.singboxlite.config.ConfigGenerator
import com.example.singboxlite.config.PerAppMode
import com.example.singboxlite.config.PerAppPrefs
import com.example.singboxlite.config.SecureStorage
import io.nekohasekai.libbox.*
import kotlinx.coroutines.*
import java.io.File
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class BoxVpnService : VpnService(), PlatformInterface, CommandServerHandler {

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val ACTION_RELOAD = "ACTION_RELOAD"
        const val EXTRA_LINKS = "EXTRA_LINKS"
        const val EXTRA_STRICT_TLS = "EXTRA_STRICT_TLS"
        const val EXTRA_SELECTED_NODE = "EXTRA_SELECTED_NODE"
        const val EXTRA_PER_APP_MODE = "EXTRA_PER_APP_MODE"
        const val EXTRA_PER_APP_PACKAGES = "EXTRA_PER_APP_PACKAGES"
        private const val CHANNEL_ID = "singbox_vpn_channel"
        private const val NOTIFICATION_ID = 1

        fun startIntent(
            context: Context,
            links: String,
            strictTls: Boolean,
            selectedNode: String?,
            perAppMode: PerAppMode,
            perAppPackages: Set<String>
        ): Intent = Intent(context, BoxVpnService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_LINKS, links)
            putExtra(EXTRA_STRICT_TLS, strictTls)
            putExtra(EXTRA_SELECTED_NODE, selectedNode)
            putExtra(EXTRA_PER_APP_MODE, perAppMode.name)
            putStringArrayListExtra(EXTRA_PER_APP_PACKAGES, ArrayList(perAppPackages))
        }

        fun reloadIntent(
            context: Context,
            links: String,
            strictTls: Boolean,
            selectedNode: String?
        ): Intent = Intent(context, BoxVpnService::class.java).apply {
            action = ACTION_RELOAD
            putExtra(EXTRA_LINKS, links)
            putExtra(EXTRA_STRICT_TLS, strictTls)
            putExtra(EXTRA_SELECTED_NODE, selectedNode)
        }

        fun stopIntent(context: Context): Intent =
            Intent(context, BoxVpnService::class.java).apply { action = ACTION_STOP }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dnsExecutor: ExecutorService = ThreadPoolExecutor(
        0, 2, 15L, TimeUnit.SECONDS, LinkedBlockingQueue()
    )
    private var commandServer: CommandServer? = null
    private var tunFd: ParcelFileDescriptor? = null

    private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var interfaceListener: InterfaceUpdateListener? = null
    private var lastReportedInterface: String = ""
    @Volatile
    private var activeUnderlyingNetwork: Network? = null

    private var pendingPerAppMode: PerAppMode? = null
    private var pendingPerAppPackages: Set<String>? = null
    private var powerReceiver: BroadcastReceiver? = null
    @Volatile
    private var isCorePaused: Boolean = false

    private fun cacheDbPath(): String = File(filesDir, "cache.db").absolutePath

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val logFile = VpnStateBridge.logFile(this)
                val rawLinks = intent.getStringExtra(EXTRA_LINKS) ?: SecureStorage.loadLinks(this)
                val strictTls = intent.getBooleanExtra(EXTRA_STRICT_TLS, SecureStorage.isStrictTlsVerify(this))
                val selectedNode = intent.getStringExtra(EXTRA_SELECTED_NODE)
                    ?: SecureStorage.getSelectedNodeTag(this)
                pendingPerAppMode = intent.getStringExtra(EXTRA_PER_APP_MODE)?.let(PerAppMode::fromName)
                pendingPerAppPackages = intent.getStringArrayListExtra(EXTRA_PER_APP_PACKAGES)?.toSet()

                val configJson = runCatching {
                    ConfigGenerator.buildConfigFromInput(
                        rawInput = rawLinks,
                        strictTlsVerify = strictTls,
                        logOutputPath = logFile.absolutePath,
                        selectedNodeTag = selectedNode,
                        cacheDbPath = cacheDbPath()
                    )
                }.getOrElse {
                    appendLog("FATAL: ${it.message}")
                    stopSelf()
                    return START_NOT_STICKY
                }

                startForeground(NOTIFICATION_ID, buildNotification("Connecting..."))
                serviceScope.launch { startCore(configJson, logFile, selectedNode) }
            }
            ACTION_RELOAD -> {
                val server = commandServer ?: return START_STICKY
                val logFile = VpnStateBridge.logFile(this)
                val rawLinks = intent.getStringExtra(EXTRA_LINKS) ?: SecureStorage.loadLinks(this)
                val strictTls = intent.getBooleanExtra(EXTRA_STRICT_TLS, SecureStorage.isStrictTlsVerify(this))
                val selectedNode = intent.getStringExtra(EXTRA_SELECTED_NODE)
                    ?: SecureStorage.getSelectedNodeTag(this)
                if (rawLinks.isNotBlank()) {
                    serviceScope.launch {
                        runCatching {
                            val updatedJson = ConfigGenerator.buildConfigFromInput(
                                rawInput = rawLinks,
                                strictTlsVerify = strictTls,
                                logOutputPath = logFile.absolutePath,
                                selectedNodeTag = selectedNode,
                                cacheDbPath = cacheDbPath()
                            )
                            Libbox.checkConfig(updatedJson)
                            server.startOrReloadService(updatedJson, OverrideOptions())
                            val activeLabel = selectedNode ?: "Auto (Fastest)"
                            appendLog("INFO: Switched active outbound -> $activeLabel")
                            updateNotification("Connected ($activeLabel)")
                        }.onFailure {
                            appendLog("ERROR: Node switch failed: ${it.message}")
                        }
                    }
                }
            }
            ACTION_STOP -> stopCore()
        }
        return START_STICKY
    }

    private fun setRunningState(running: Boolean) {
        VpnStateBridge.setRunning(this, running)
        runCatching {
            TileService.requestListeningState(this, ComponentName(this, BoxTileService::class.java))
        }
    }

    private fun startCore(configJson: String, logFile: File, selectedNode: String?) {
        try {
            runCatching {
                if (logFile.exists()) logFile.delete()
                logFile.createNewFile()
            }
            runCatching {
                Os.setenv("GOGC", "20", true)
                Os.setenv("GOMEMLIMIT", "24MiB", true)
            }
            Libbox.setup(
                SetupOptions().apply {
                    basePath = filesDir.absolutePath
                    workingPath = filesDir.absolutePath
                    tempPath = cacheDir.absolutePath
                    fixAndroidStack = true
                }
            )
            Libbox.checkConfig(configJson)
            val server = Libbox.newCommandServer(this, this)
            server.start()
            server.startOrReloadService(configJson, OverrideOptions())
            commandServer = server
            isCorePaused = false
            registerPowerStateReceiver()
            setRunningState(true)
            val activeLabel = selectedNode ?: "Auto"
            appendLog("INFO: Tunnel active ($activeLabel | 24MiB cap | TUN 1400 MTU).")
            updateNotification("Connected ($activeLabel)")
        } catch (e: Exception) {
            appendLog("FATAL: ${e.message}")
            stopCore()
        }
    }

    private fun stopCore() {
        try {
            unregisterPowerStateReceiver()
            unregisterDefaultNetworkCallback()
            commandServer?.closeService()
            commandServer?.close()
            commandServer = null
            isCorePaused = false
            tunFd?.close()
            tunFd = null
        } catch (_: Exception) {
        } finally {
            setRunningState(false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun registerPowerStateReceiver() {
        if (powerReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> setCorePausedState(true)
                    Intent.ACTION_SCREEN_ON -> setCorePausedState(false)
                    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                        if (pm != null) setCorePausedState(pm.isDeviceIdleMode)
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
            powerReceiver = receiver
        }
    }

    private fun unregisterPowerStateReceiver() {
        powerReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        powerReceiver = null
    }

    private fun setCorePausedState(paused: Boolean) {
        val server = commandServer ?: return
        if (isCorePaused == paused) return
        isCorePaused = paused
        val methodName = if (paused) "pause" else "wake"
        runCatching {
            val method = server.javaClass.methods.firstOrNull {
                it.name == methodName && it.parameterCount == 0
            }
            if (method != null) {
                method.invoke(server)
                appendLog("INFO: Core power state -> $methodName")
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
        val inet4 = options.inet4Address
        while (inet4.hasNext()) {
            val prefix = inet4.next()
            builder.addAddress(prefix.address(), prefix.prefix())
            hasInet4 = true
        }
        var hasInet6 = false
        val inet6 = options.inet6Address
        while (inet6.hasNext()) {
            val prefix = inet6.next()
            builder.addAddress(prefix.address(), prefix.prefix())
            hasInet6 = true
        }

        if (options.autoRoute) {
            var addedRoute4 = false
            val route4 = options.inet4RouteAddress
            while (route4.hasNext()) {
                val prefix = route4.next()
                val addr = prefix.address()
                if (!isLoopbackAddress(addr)) {
                    runCatching {
                        builder.addRoute(addr, prefix.prefix())
                        addedRoute4 = true
                    }
                }
            }
            if (!addedRoute4 && hasInet4) {
                builder.addRoute("0.0.0.0", 0)
            }

            var addedRoute6 = false
            val route6 = options.inet6RouteAddress
            while (route6.hasNext()) {
                val prefix = route6.next()
                val addr = prefix.address()
                if (!isLoopbackAddress(addr)) {
                    runCatching {
                        builder.addRoute(addr, prefix.prefix())
                        addedRoute6 = true
                    }
                }
            }
            if (!addedRoute6 && hasInet6) {
                builder.addRoute("::", 0)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val exclude4 = options.inet4RouteExcludeAddress
                while (exclude4.hasNext()) {
                    val prefix = exclude4.next()
                    val addr = prefix.address()
                    if (!isLoopbackAddress(addr)) {
                        runCatching {
                            builder.excludeRoute(IpPrefix(InetAddress.getByName(addr), prefix.prefix()))
                        }
                    }
                }
                val exclude6 = options.inet6RouteExcludeAddress
                while (exclude6.hasNext()) {
                    val prefix = exclude6.next()
                    val addr = prefix.address()
                    if (!isLoopbackAddress(addr)) {
                        runCatching {
                            builder.excludeRoute(IpPrefix(InetAddress.getByName(addr), prefix.prefix()))
                        }
                    }
                }
            }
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
        if (!hasDnsServer && hasInet4) {
            builder.addDnsServer("172.18.0.2")
        }

        val pfd = builder.establish() ?: throw IllegalStateException("Failed to establish TUN")
        tunFd = pfd
        return pfd.fd
    }

    private fun isLoopbackAddress(address: String): Boolean =
        address == "127.0.0.1" || address.startsWith("127.") || address == "::1"

    private fun applyPerAppRouting(builder: Builder) {
        val mode = pendingPerAppMode ?: PerAppPrefs.getMode(this)
        val rawSelected = pendingPerAppPackages ?: PerAppPrefs.getSelectedPackages(this)
        val selected = rawSelected.filter { it.isNotBlank() && it != packageName }

        when (mode) {
            PerAppMode.ALL -> {
                builder.addDisallowedApplication(packageName)
                appendLog("INFO: Per-app routing = All Apps")
            }
            PerAppMode.INCLUDE -> {
                val addedCount = selected.count { runCatching { builder.addAllowedApplication(it) }.isSuccess }
                if (addedCount == 0) {
                    builder.addDisallowedApplication(packageName)
                    appendLog("WARN: Proxy Selected has 0 valid apps; defaulting to All Apps")
                } else {
                    appendLog("INFO: Per-app routing = Proxy Only ($addedCount apps)")
                }
            }
            PerAppMode.EXCLUDE -> {
                builder.addDisallowedApplication(packageName)
                val excludedCount = selected.count { runCatching { builder.addDisallowedApplication(it) }.isSuccess }
                appendLog("INFO: Per-app routing = Bypass ($excludedCount apps)")
            }
        }
    }

    override fun autoDetectInterfaceControl(fd: Int) { protect(fd) }
    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int
    ): ConnectionOwner = ConnectionOwner()

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        interfaceListener = listener
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        pushCurrentUnderlyingNetwork(cm, listener)

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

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
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                cm.registerBestMatchingNetworkCallback(request, callback, android.os.Handler(mainLooper))
            } else {
                cm.registerNetworkCallback(request, callback)
            }
        }.onFailure {
            runCatching { cm.registerNetworkCallback(request, callback) }
        }
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        unregisterDefaultNetworkCallback()
        interfaceListener = null
    }

    private fun unregisterDefaultNetworkCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        defaultNetworkCallback?.let { cb -> runCatching { cm?.unregisterNetworkCallback(cb) } }
        defaultNetworkCallback = null
        activeUnderlyingNetwork = null
        lastReportedInterface = ""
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

        @Suppress("DEPRECATION")
        val fallback = cm.allNetworks.firstOrNull { cm.isPhysicalInternet(it) != null }
        if (fallback != null) {
            reportNetwork(cm, fallback, listener)
        } else {
            activeUnderlyingNetwork = null
            lastReportedInterface = ""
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
        if (networkChanged && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && tunFd != null) {
            runCatching { setUnderlyingNetworks(arrayOf(network)) }
        }

        val ifName = lp.interfaceName ?: return
        val ifIndex = runCatching { NetworkInterface.getByName(ifName)?.index ?: -1 }.getOrDefault(-1)
        if (ifIndex < 0) return

        val isExpensive = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val isConstrained = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED)

        runCatching {
            listener.updateDefaultInterface(ifName, ifIndex, isExpensive, isConstrained)
            if (lastReportedInterface != ifName) {
                lastReportedInterface = ifName
                appendLog("INFO: Underlying network interface = $ifName (index=$ifIndex)")
            }
        }
    }

    override fun localDNSTransport(): LocalDNSTransport = object : LocalDNSTransport {
        override fun raw(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
            try {
                val addresses = activeUnderlyingNetwork?.getAllByName(domain) ?: InetAddress.getAllByName(domain)
                ctx.success(addresses.mapNotNull { it.hostAddress }.joinToString("\n"))
            } catch (_: Exception) {
                ctx.errorCode(3)
            }
        }

        override fun exchange(ctx: ExchangeContext, message: ByteArray) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                ctx.errorCode(3)
                return
            }
            val signal = CancellationSignal()
            ctx.onCancel { signal.cancel() }
            DnsResolver.getInstance().rawQuery(
                activeUnderlyingNetwork,
                message,
                DnsResolver.FLAG_EMPTY,
                dnsExecutor,
                signal,
                object : DnsResolver.Callback<ByteArray> {
                    override fun onAnswer(answer: ByteArray, rcode: Int) {
                        if (rcode == 0) ctx.rawSuccess(answer) else ctx.errorCode(rcode)
                    }
                    override fun onError(error: DnsResolver.DnsException) {
                        ctx.errorCode(3)
                    }
                }
            )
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

            val cidrList = lp.linkAddresses.mapNotNull { linkAddr ->
                val hostAddr = linkAddr.address?.hostAddress?.substringBefore('%') ?: return@mapNotNull null
                "$hostAddr/${linkAddr.prefixLength}"
            }.ifEmpty { return@mapNotNull null }

            val dnsList = lp.dnsServers.mapNotNull { it.hostAddress?.substringBefore('%') }
            val flags = 1 or (if (sysIf.supportsMulticast()) 16 else 0) or (if (sysIf.isPointToPoint) 8 else 2)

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
    override fun includeAllNetworks(): Boolean = false
    override fun clearDNSCache() {}
    override fun readWIFIState(): WIFIState? = null
    override fun sendNotification(notification: io.nekohasekai.libbox.Notification) {
        appendLog("${notification.title}: ${notification.body}")
    }
    override fun cancelNotification(identifier: String, typeID: Int) {}
    override fun checkPlatformShell() {}
    override fun usePlatformAutoRedirect(): Boolean = false
    override fun createAutoRedirect(options: ByteArray?, handler: AutoRedirectHandler?): AutoRedirectSession? = null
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

    override fun serviceStop() = stopCore()
    override fun serviceReload() {}
    override fun getSystemProxyStatus(): SystemProxyStatus? = null
    override fun setSystemProxyEnabled(isEnabled: Boolean) {}
    override fun connectSSHAgent(): Int = -1
    override fun triggerNativeCrash() {}
    override fun writeDebugMessage(message: String) = appendLog(message)

    private fun appendLog(line: String) = VpnStateBridge.appendSanitizedLog(this, line)

    private fun buildNotification(status: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "VPN Status", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("sing-box Lite")
            .setContentText(status)
            .setSmallIcon(R.drawable.ic_vpn_tile)
            .build()
    }

    private fun updateNotification(status: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(status))
    }

    override fun onDestroy() {
        stopCore()
        dnsExecutor.shutdownNow()
        serviceScope.cancel()
        super.onDestroy()
    }
}
