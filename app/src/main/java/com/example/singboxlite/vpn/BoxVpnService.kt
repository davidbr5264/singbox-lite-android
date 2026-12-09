package com.example.singboxlite.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.system.Os
import android.service.quicksettings.TileService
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
import java.util.concurrent.Executors

class BoxVpnService : VpnService(), PlatformInterface, CommandServerHandler {

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val ACTION_RELOAD = "ACTION_RELOAD"
        const val EXTRA_CONFIG = "EXTRA_CONFIG"
        const val EXTRA_LINKS = "EXTRA_LINKS"
        const val EXTRA_STRICT_TLS = "EXTRA_STRICT_TLS"
        const val EXTRA_SELECTED_NODE = "EXTRA_SELECTED_NODE"
        const val EXTRA_PER_APP_MODE = "EXTRA_PER_APP_MODE"
        const val EXTRA_PER_APP_PACKAGES = "EXTRA_PER_APP_PACKAGES"
        private const val CHANNEL_ID = "singbox_vpn_channel"
        private const val NOTIFICATION_ID = 1
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dnsExecutor: ExecutorService = Executors.newFixedThreadPool(2)
    private var commandServer: CommandServer? = null
    private var tunFd: ParcelFileDescriptor? = null

    private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var interfaceListener: InterfaceUpdateListener? = null
    private var lastReportedInterface: String = ""
    @Volatile
    private var activeUnderlyingNetwork: Network? = null

    private var pendingPerAppMode: PerAppMode? = null
    private var pendingPerAppPackages: Set<String>? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val logFile = VpnStateBridge.logFile(this)
                val rawLinks = intent.getStringExtra(EXTRA_LINKS)
                val strictTls = intent.getBooleanExtra(EXTRA_STRICT_TLS, true)
                val selectedNode = intent.getStringExtra(EXTRA_SELECTED_NODE)
                    ?: SecureStorage.getSelectedNodeTag(this)
                val modeName = intent.getStringExtra(EXTRA_PER_APP_MODE)
                pendingPerAppMode = if (modeName != null) PerAppMode.fromName(modeName) else null
                pendingPerAppPackages = intent.getStringArrayListExtra(EXTRA_PER_APP_PACKAGES)?.toSet()

                val configJson = if (!rawLinks.isNullOrBlank()) {
                    runCatching {
                        ConfigGenerator.buildConfigFromInput(
                            rawInput = rawLinks,
                            strictTlsVerify = strictTls,
                            logOutputPath = logFile.absolutePath,
                            selectedNodeTag = selectedNode
                        )
                    }.getOrElse {
                        appendLog("FATAL: ${it.message}")
                        stopSelf()
                        return START_NOT_STICKY
                    }
                } else {
                    intent.getStringExtra(EXTRA_CONFIG) ?: return START_NOT_STICKY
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
                                selectedNodeTag = selectedNode
                            )
                            Libbox.checkConfig(updatedJson)
                            server.startOrReloadService(updatedJson, OverrideOptions())
                            val activeLabel = selectedNode ?: "Auto (Fastest)"
                            appendLog("WARN: Switched active outbound -> $activeLabel")
                            updateNotification("Connected ($activeLabel)")
                        }.onFailure {
                            appendLog("ERROR: Node switch failed: ${it.message}")
                        }
                    }
                }
            }
            ACTION_STOP -> {
                stopCore()
            }
        }
        return START_STICKY
    }

    private fun setRunningState(running: Boolean) {
        VpnStateBridge.setRunning(this, running)
        runCatching {
            TileService.requestListeningState(
                this,
                ComponentName(this, BoxTileService::class.java)
            )
        }
    }

    private fun startCore(configJson: String, logFile: File, selectedNode: String? = null) {
        try {
            runCatching {
                if (logFile.exists()) logFile.delete()
                logFile.createNewFile()
            }

            runCatching {
                Os.setenv("GOGC", "15", true)
                Os.setenv("GOMEMLIMIT", "16MiB", true)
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
            setRunningState(true)
            val activeLabel = selectedNode ?: "Auto"
            appendLog("WARN: Tunnel active ($activeLabel | 16MiB cap | system TUN 9000 MTU).")
            updateNotification("Connected ($activeLabel)")
        } catch (e: Exception) {
            appendLog("FATAL: ${e.message}")
            stopCore()
        }
    }

    private fun stopCore() {
        try {
            unregisterDefaultNetworkCallback()
            commandServer?.closeService()
            commandServer?.close()
            commandServer = null
            tunFd?.close()
            tunFd = null
        } catch (_: Exception) {
        } finally {
            setRunningState(false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    // --- PlatformInterface ---

    override fun openTun(options: TunOptions): Int {
        val builder = Builder()
            .setSession("sing-box Lite")
            .setMtu(options.mtu)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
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
            if (hasInet4) builder.addRoute("0.0.0.0", 0)
            if (hasInet6) builder.addRoute("::", 0)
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
                if (selected.isEmpty()) {
                    builder.addDisallowedApplication(packageName)
                    appendLog("WARN: Proxy Selected mode has 0 apps; defaulting to All Apps")
                } else {
                    var addedCount = 0
                    selected.forEach { pkg ->
                        if (runCatching { builder.addAllowedApplication(pkg) }.isSuccess) {
                            addedCount++
                        }
                    }
                    if (addedCount == 0) {
                        builder.addDisallowedApplication(packageName)
                        appendLog("WARN: No valid target packages found; defaulting to All Apps")
                    } else {
                        appendLog("INFO: Per-app routing = Proxy Only ($addedCount apps)")
                    }
                }
            }
            PerAppMode.EXCLUDE -> {
                builder.addDisallowedApplication(packageName)
                var excludedCount = 0
                selected.forEach { pkg ->
                    if (runCatching { builder.addDisallowedApplication(pkg) }.isSuccess) {
                        excludedCount++
                    }
                }
                appendLog("INFO: Per-app routing = Bypass ($excludedCount apps)")
            }
        }
    }

    override fun autoDetectInterfaceControl(fd: Int) {
        protect(fd)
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
        interfaceListener = listener
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        pushCurrentUnderlyingNetwork(cm, listener)

        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                reportNetwork(cm, network, listener)
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) {
                reportNetwork(cm, network, listener, networkCapabilities)
            }

            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: LinkProperties
            ) {
                reportNetwork(cm, network, listener, linkProperties = linkProperties)
            }

            override fun onLost(network: Network) {
                if (activeUnderlyingNetwork == network) {
                    activeUnderlyingNetwork = null
                }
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
        defaultNetworkCallback?.let { cb ->
            runCatching { cm?.unregisterNetworkCallback(cb) }
        }
        defaultNetworkCallback = null
        activeUnderlyingNetwork = null
        lastReportedInterface = ""
    }

    private fun pushCurrentUnderlyingNetwork(
        cm: ConnectivityManager,
        listener: InterfaceUpdateListener
    ) {
        val active = cm.activeNetwork
        val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
        if (active != null && activeCaps != null &&
            activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        ) {
            reportNetwork(cm, active, listener, activeCaps)
            return
        }

        @Suppress("DEPRECATION")
        val fallback = cm.allNetworks.firstOrNull { net ->
            val caps = cm.getNetworkCapabilities(net)
            caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }

        if (fallback != null) {
            reportNetwork(cm, fallback, listener)
        } else {
            activeUnderlyingNetwork = null
            lastReportedInterface = ""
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

        activeUnderlyingNetwork = network
        val ifName = lp.interfaceName ?: return
        val ifIndex = runCatching { NetworkInterface.getByName(ifName)?.index ?: -1 }.getOrDefault(-1)
        if (ifIndex < 0) return

        val isExpensive = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val isConstrained = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED)
        } else {
            false
        }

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
                val net = activeUnderlyingNetwork
                val addresses = if (net != null) {
                    net.getAllByName(domain)
                } else {
                    InetAddress.getAllByName(domain)
                }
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
            val net = activeUnderlyingNetwork
            val signal = CancellationSignal()
            ctx.onCancel { signal.cancel() }
            DnsResolver.getInstance().rawQuery(
                net,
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
        val libboxInterfaces = mutableListOf<io.nekohasekai.libbox.NetworkInterface>()

        @Suppress("DEPRECATION")
        val networks = cm.allNetworks
        for (network in networks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) continue

            val lp = cm.getLinkProperties(network) ?: continue
            val ifName = lp.interfaceName ?: continue
            val sysIf = runCatching { NetworkInterface.getByName(ifName) }.getOrNull() ?: continue
            if (!sysIf.isUp || sysIf.isLoopback) continue

            val cidrList = lp.linkAddresses.mapNotNull { linkAddr ->
                val hostAddr = linkAddr.address?.hostAddress?.substringBefore('%') ?: return@mapNotNull null
                "$hostAddr/${linkAddr.prefixLength}"
            }
            if (cidrList.isEmpty()) continue

            val dnsList = lp.dnsServers.mapNotNull { it.hostAddress?.substringBefore('%') }

            var flags = 1 // net.FlagUp
            if (sysIf.supportsMulticast()) flags = flags or 16 // net.FlagMulticast
            flags = if (sysIf.isPointToPoint) flags or 8 else flags or 2 // FlagPointToPoint / FlagBroadcast

            val ifaceType = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                else -> Libbox.InterfaceTypeOther
            }

            val boxIf = io.nekohasekai.libbox.NetworkInterface().apply {
                name = ifName
                index = sysIf.index
                mtu = runCatching { sysIf.mtu }.getOrDefault(1500).takeIf { it > 0 } ?: 1500
                type = ifaceType
                this.flags = flags
                addresses = stringIteratorOf(cidrList)
                dnsServer = stringIteratorOf(dnsList)
                metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }
            libboxInterfaces.add(boxIf)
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
    override fun createAutoRedirect(
        options: ByteArray?,
        handler: AutoRedirectHandler?
    ): AutoRedirectSession? = null

    override fun usePlatformBridge(): Boolean = false
    override fun createBridge(options: BridgeOptions?): BridgeSession? = null

    override fun usePlatformShell(): Boolean = false
    override fun openShellSession(
        user: PlatformUser?,
        command: String?,
        env: StringIterator?,
        workingDir: String?,
        rows: Int,
        cols: Int
    ): ShellSession? = null
    override fun lookupUser(userName: String?): PlatformUser? = null
    override fun lookupSFTPServer(): String = ""
    override fun readSystemSSHHostKey(): String = ""

    override fun registerMyInterface(name: String?) {}
    override fun tailscaleHostname(): String = ""

    // --- CommandServerHandler ---

    override fun serviceStop() {
        stopCore()
    }

    override fun serviceReload() {}
    override fun getSystemProxyStatus(): SystemProxyStatus? = null
    override fun setSystemProxyEnabled(isEnabled: Boolean) {}
    override fun connectSSHAgent(): Int = -1
    override fun triggerNativeCrash() {}
    override fun writeDebugMessage(message: String) {
        appendLog(message)
    }

    private fun appendLog(line: String) {
        VpnStateBridge.appendSanitizedLog(this, line)
    }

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
