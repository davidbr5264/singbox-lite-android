package com.example.singboxlite.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.service.quicksettings.TileService
import com.example.singboxlite.R
import com.example.singboxlite.config.PerAppMode
import com.example.singboxlite.config.PerAppPrefs
import io.nekohasekai.libbox.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class BoxVpnService : VpnService(), PlatformInterface, CommandServerHandler {

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val EXTRA_CONFIG = "EXTRA_CONFIG"
        private const val CHANNEL_ID = "singbox_vpn_channel"
        private const val NOTIFICATION_ID = 1

        private val _isRunning = MutableStateFlow(false)
        val isRunning = _isRunning.asStateFlow()

        private val _logs = MutableStateFlow<List<String>>(emptyList())
        val logs = _logs.asStateFlow()
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var commandServer: CommandServer? = null
    private var tunFd: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val configJson = intent.getStringExtra(EXTRA_CONFIG) ?: return START_NOT_STICKY
                startForeground(NOTIFICATION_ID, buildNotification("Connecting..."))
                serviceScope.launch { startCore(configJson) }
            }
            ACTION_STOP -> {
                stopCore()
            }
        }
        return START_STICKY
    }

    private fun setRunningState(running: Boolean) {
        _isRunning.value = running
        runCatching {
            TileService.requestListeningState(
                this,
                ComponentName(this, BoxTileService::class.java)
            )
        }
    }

    private fun startCore(configJson: String) {
        try {
            Libbox.setup(
                SetupOptions().apply {
                    basePath = filesDir.absolutePath
                    workingPath = filesDir.absolutePath
                    tempPath = cacheDir.absolutePath
                }
            )
            Libbox.checkConfig(configJson)
            val server = Libbox.newCommandServer(this, this)
            server.start()
            server.startOrReloadService(configJson, OverrideOptions())
            commandServer = server
            setRunningState(true)
            appendLog("INFO: sing-box tunnel started.")
            updateNotification("Connected")
        } catch (e: Exception) {
            appendLog("FATAL: ${e.message}")
            stopCore()
        }
    }

    private fun stopCore() {
        try {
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

        val dnsServers = options.dnsServerAddress
        while (dnsServers.hasNext()) {
            val dnsServer = dnsServers.next()
            if (dnsServer.isNotEmpty()) {
                builder.addDnsServer(dnsServer)
            }
        }

        val pfd = builder.establish() ?: throw IllegalStateException("Failed to establish TUN")
        tunFd = pfd
        return pfd.fd
    }

    private fun applyPerAppRouting(builder: Builder) {
        val mode = PerAppPrefs.getMode(this)
        val selected = PerAppPrefs.getSelectedPackages(this)
            .filter { it.isNotBlank() && it != packageName }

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

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {}
    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {}
    override fun startNeighborMonitor(listener: NeighborUpdateListener) {}
    override fun closeNeighborMonitor(listener: NeighborUpdateListener) {}
    override fun getInterfaces(): NetworkInterfaceIterator? = null
    override fun underNetworkExtension(): Boolean = false
    override fun includeAllNetworks(): Boolean = false
    override fun clearDNSCache() {}
    override fun readWIFIState(): WIFIState? = null
    override fun localDNSTransport(): LocalDNSTransport? = null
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
        _logs.value = (_logs.value + line).takeLast(150)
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
        serviceScope.cancel()
        super.onDestroy()
    }
}
