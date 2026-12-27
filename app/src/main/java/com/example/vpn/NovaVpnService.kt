package com.example.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.NovaVpnApplication
import com.example.R
import com.example.data.CountryUtils
import com.example.data.VpnCountryCatalog
import com.example.data.model.PublicIpInfo
import com.example.data.model.VpnServerEntity
import com.example.data.model.VpnSessionEntity
import com.example.data.remote.PublicIpService
import com.example.data.remote.PublicIpService.ProxyProbeResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean

class NovaVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var vpnInterface: ParcelFileDescriptor? = null
    private var forwarder: TunForwarder? = null
    private var statsJob: Job? = null
    private var connectJob: Job? = null
    private var healthJob: Job? = null
    private var replenishJob: Job? = null
    private var sessionSaveJob: Job? = null
    private val replenishLock = Any()
    private var lastReplenishAtMs: Long = 0L

    private var activeServer: VpnServerEntity? = null
    private var sessionStartMs: Long = 0L
    private var originalIpString: String = ""
    private var killSwitchEnabled: Boolean = false
    @Volatile private var patrolFailures: Int = 0
    @Volatile private var socketProtector: ((Socket) -> Boolean)? = null
    @Volatile private var relayPool: RelayPool? = null
    @Volatile private var disconnecting: Boolean = false
    private var wakeLock: PowerManager.WakeLock? = null

    private val networkLock = Any()
    private val availableUnderlyingNetworks = LinkedHashSet<Network>()
    private var activeUnderlyingNetwork: Network? = null
    private var hadUnderlyingNetwork: Boolean = false
    private var connectivityManager: ConnectivityManager? = null
    private var lastNetworkSwitchReconnectAtMs: Long = 0L
    private var lastConnectedServerId: String? = null
    private var lastConnectedCountryCode: String? = null
    private var wasConnectedBeforeInternetLoss: Boolean = false

    private val underlyingNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val switched = synchronized(networkLock) {
                availableUnderlyingNetworks.add(network)
                if (activeUnderlyingNetwork == null) {
                    activeUnderlyingNetwork = network
                    val wasKnown = hadUnderlyingNetwork
                    hadUnderlyingNetwork = true
                    wasKnown
                } else {
                    false
                }
            }
            if (switched) onUnderlyingNetworkSwitched()
        }

        override fun onLost(network: Network) {
            val switched = synchronized(networkLock) {
                availableUnderlyingNetworks.remove(network)
                if (activeUnderlyingNetwork == network) {
                    val next = availableUnderlyingNetworks.firstOrNull()
                    activeUnderlyingNetwork = next
                    next != null
                } else {
                    false
                }
            }
            if (switched) onUnderlyingNetworkSwitched()
        }
    }

    private val internetCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val caps = connectivityManager?.getNetworkCapabilities(network) ?: return
            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (!hasInternet) return
            serviceScope.launch {
                delay(2_000)
                if (wasConnectedBeforeInternetLoss && lastConnectedServerId != null) {
                    VpnRuntimeState.logDiagnostic("Internet restored — auto-reconnecting to ${lastConnectedServerId}")
                    startConnection(lastConnectedServerId, lastConnectedCountryCode, isFailover = true)
                } else if (wasConnectedBeforeInternetLoss && lastConnectedCountryCode != null) {
                    VpnRuntimeState.logDiagnostic("Internet restored — auto-reconnecting to ${lastConnectedCountryCode}")
                    startConnection(null, lastConnectedCountryCode, isFailover = true)
                }
            }
        }

        override fun onLost(network: Network) {
            val caps = connectivityManager?.getNetworkCapabilities(network) ?: return
            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (hasInternet) return
            val snapshot = VpnRuntimeState.state.value
            if (snapshot.status == VpnStatus.CONNECTED && forwarder != null) {
                wasConnectedBeforeInternetLoss = true
                lastConnectedServerId = activeServer?.id
                lastConnectedCountryCode = activeServer?.countryCode
                VpnRuntimeState.logDiagnostic("Internet lost — stopping VPN, will auto-reconnect when restored")
                disconnectAndStop(saveSession = true, error = "Internet connection lost")
            } else {
                wasConnectedBeforeInternetLoss = false
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        registerUnderlyingNetworkCallback()
        registerInternetCallback()
        acquireWakeLock()
        Thread.setDefaultUncaughtExceptionHandler { thread, exception ->
            VpnRuntimeState.logDiagnostic("Thread crashed: ${thread.name} — ${exception.javaClass.simpleName} — ${exception.message}")
        }
        serviceScope.launch {
            val repo = (application as NovaVpnApplication).repository
            val state = repo.getConnectedStateOnce()
            if (state != null && state.serverId != null) {
                VpnRuntimeState.logDiagnostic("Restoring persistent connection to ${state.serverId}")
                startConnection(state.serverId, state.countryCode, isFailover = true)
            } else if (state != null && state.countryCode != null) {
                VpnRuntimeState.logDiagnostic("Restoring persistent connection to ${state.countryCode}")
                startConnection(null, state.countryCode, isFailover = true)
            }
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NovaVpnService:wakeLock")
        wakeLock?.acquire()
    }

    private fun releaseWakeLock() {
        wakeLock?.release()
        wakeLock = null
    }

    private fun registerInternetCallback() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { cm.registerNetworkCallback(request, internetCallback) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        runCatching { startForegroundNotification("NOVA VPN") }
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                runCatching { startForegroundNotification("Disconnecting…") }
                disconnectAndStop(saveSession = true, error = null)
                return START_STICKY
            }
            ACTION_CONNECT -> {
                val serverId = intent.getStringExtra(EXTRA_SERVER_ID)
                val countryCode = intent.getStringExtra(EXTRA_COUNTRY_CODE)
                killSwitchEnabled = intent.getBooleanExtra(EXTRA_KILL_SWITCH, false)
                startConnection(serverId, countryCode)
            }
            else -> {
                if (VpnRuntimeState.state.value.status == VpnStatus.CONNECTED && forwarder != null) {
                    return START_STICKY
                }
                VpnRuntimeState.logDiagnostic("Stale connected state detected — cleaning up")
                disconnectAndStop(saveSession = false, error = null)
            }
        }
        return START_STICKY
    }

    private fun registerUnderlyingNetworkCallback() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        connectivityManager = cm
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        runCatching { cm.registerNetworkCallback(request, underlyingNetworkCallback) }
    }

    private fun onUnderlyingNetworkSwitched() {
        val snapshot = VpnRuntimeState.state.value
        if (snapshot.status != VpnStatus.CONNECTED || forwarder == null || relayPool == null) return
        val now = System.currentTimeMillis()
        synchronized(networkLock) {
            if (now - lastNetworkSwitchReconnectAtMs < 3_000L) return
            lastNetworkSwitchReconnectAtMs = now
        }
        val current = activeServer ?: return
        VpnRuntimeState.logDiagnostic("Network changed — rotating relay for ${current.displayName}…")
        serviceScope.launch {
            requestStandbyReplenish("network switch", force = true)
        }
    }

    private fun startConnection(
        serverId: String?,
        countryCode: String?,
        isFailover: Boolean = false,
        isNetworkSwitch: Boolean = false
    ) {
        connectJob?.cancel()
        val countryLabel = VpnCountryCatalog.findByCode(countryCode)?.name
        startForegroundNotification(
            when {
                isNetworkSwitch -> "Network changed — reconnecting…"
                isFailover -> "Reconnecting to fresh node…"
                countryLabel != null -> "Connecting to $countryLabel…"
                else -> "Connecting…"
            }
        )

        VpnRuntimeState.update {
            it.copy(
                status = VpnStatus.CONNECTING,
                statusMessage = when {
                    countryLabel != null -> "Finding live $countryLabel node…"
                    serverId != null -> "Preparing node…"
                    else -> "Finding fastest node…"
                },
                lastError = null
            )
        }

        socketProtector = { sock -> protect(sock) }
        patrolFailures = 0

        connectJob = serviceScope.launch {
            try {
                runConnectBody(
                    serverId = serverId,
                    countryCode = countryCode,
                    countryLabel = countryLabel,
                    isFailover = isFailover,
                    isNetworkSwitch = isNetworkSwitch
                )
            } catch (e: Exception) {
                VpnRuntimeState.logDiagnostic("Connect crash: ${e.javaClass.simpleName} — ${e.message}")
                cleanupConnectionState()
                VpnRuntimeState.update {
                    it.copy(status = VpnStatus.DISCONNECTED, lastError = "Connection error: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    private suspend fun runConnectBody(
        serverId: String?,
        countryCode: String?,
        countryLabel: String?,
        isFailover: Boolean,
        isNetworkSwitch: Boolean
    ) {
        val repo = (application as NovaVpnApplication).repository
        val settings = withContext(Dispatchers.IO) { repo.getSettingsOnce() }
        killSwitchEnabled = settings.killSwitch

        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val net = cm?.activeNetwork
        val caps = net?.let { cm.getNetworkCapabilities(it) }
        val transport = when {
            caps == null -> "offline/unknown"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> "Other"
        }
        if (!isFailover) {
            VpnRuntimeState.clearDiagnostics()
        }
        VpnRuntimeState.logDiagnostic(
            "${when { isNetworkSwitch -> "Reconnect · "; isFailover -> "Failover · "; else -> "" }}API ${Build.VERSION.SDK_INT} · Net: $transport · Target: ${countryLabel ?: serverId ?: "Auto"}"
        )

        var lastDiagSummary = ""
        val onProgress: (String) -> Unit = { msg ->
            VpnRuntimeState.update { cur ->
                if (cur.status == VpnStatus.CONNECTING || cur.status == VpnStatus.VERIFYING) {
                    cur.copy(statusMessage = msg)
                } else cur
            }
        }

        val cachedPreIp = VpnRuntimeState.state.value.originalIp
        if (cachedPreIp != null) {
            originalIpString = cachedPreIp.ip
        } else {
            serviceScope.launch {
                val fetched = withTimeoutOrNull(4_000L) {
                    PublicIpService.fetchCurrentPublicIp(
                        timeoutSec = 3L,
                        protectSocket = socketProtector
                    )
                }
                if (fetched != null) {
                    originalIpString = fetched.ip
                    VpnRuntimeState.setOriginalIp(fetched)
                }
            }
        }

        val boostActive = settings.isBoostActive || settings.adsRemoved
        val liveStats = com.example.data.VpnRepository.BatchStats()

        val discoveryResult = withTimeoutOrNull(45_000L) {
            var verifiedServer: VpnServerEntity? = null
            var verifiedExitInfo: PublicIpInfo? = null

            val now = System.currentTimeMillis()
            val onProgressInner: (String) -> Unit = { msg ->
                VpnRuntimeState.update { cur ->
                    if (cur.status == VpnStatus.CONNECTING || cur.status == VpnStatus.VERIFYING) {
                        cur.copy(statusMessage = msg)
                    } else cur
                }
            }

            val candidateServer = when {
                !serverId.isNullOrBlank() -> repo.getServerById(serverId)
                !countryCode.isNullOrBlank() -> repo.findBestVerifiedServerForCountry(
                    countryCode = countryCode,
                    protocolPreference = settings.protocolPreference,
                    boostMode = boostActive,
                    protectSocket = socketProtector,
                    onProgress = onProgressInner,
                    onDiagnostic = onProgressInner,
                    sharedStats = liveStats
                )
                else -> repo.findBestVerifiedServer(
                    protocolPreference = settings.protocolPreference,
                    boostMode = boostActive,
                    protectSocket = socketProtector,
                    onProgress = onProgressInner,
                    onDiagnostic = onProgressInner,
                    sharedStats = liveStats
                )
            }

            if (candidateServer != null) {
                if (candidateServer.isVerified &&
                    !candidateServer.lastExitIp.isNullOrBlank() &&
                    !isNetworkSwitch &&
                    (now - candidateServer.lastCheckedMs) < 300_000L
                ) {
                    verifiedServer = candidateServer
                    verifiedExitInfo = PublicIpInfo(
                        ip = candidateServer.lastExitIp,
                        countryCode = candidateServer.countryCode,
                        countryName = candidateServer.countryName,
                        city = candidateServer.city
                    )
                } else {
                    VpnRuntimeState.update {
                        it.copy(
                            status = VpnStatus.VERIFYING,
                            activeServer = candidateServer,
                            statusMessage = "Testing handshake…"
                        )
                    }
                    val probe = PublicIpService.probeProxyExitIp(
                        server = candidateServer,
                        timeoutMs = 6000,
                        protectSocket = socketProtector
                    )
                    if (probe is ProxyProbeResult.Success) {
                        val exitInfo = probe.info
                        val updated = candidateServer.copy(
                            protocol = probe.effectiveProtocol.name,
                            pingMs = probe.latencyMs,
                            isVerified = true,
                            lastCheckedMs = System.currentTimeMillis(),
                            lastExitIp = exitInfo.ip,
                            countryCode = exitInfo.countryCode.ifBlank { candidateServer.countryCode },
                            countryName = exitInfo.countryName.ifBlank { candidateServer.countryName },
                            city = exitInfo.city.ifBlank { candidateServer.city }
                        )
                        repo.addCustomServer(updated)
                        verifiedServer = updated
                        verifiedExitInfo = exitInfo
                    } else {
                        val reason = when (probe) {
                            is ProxyProbeResult.ProxyUnreachable -> probe.reason
                            is ProxyProbeResult.TunnelTargetFailed -> probe.reason
                            is ProxyProbeResult.Success -> "failed"
                        }
                        onProgressInner("Selected node failed: $reason")
                    }
                }
            }

            if (verifiedServer != null && verifiedExitInfo != null) {
                verifiedServer to verifiedExitInfo
            } else {
                null
            }
        }

        if (discoveryResult == null) {
            val targetName = countryLabel ?: "relay"
            val statsSummary = if (liveStats.tested > 0) {
                repo.formatFailureDiagnostic(liveStats, liveStats.tested)
            } else {
                lastDiagSummary.ifBlank { "discovery timed out" }
            }
            VpnRuntimeState.logDiagnostic("FAIL: $statsSummary")

            val anyServer = repo.getAllServersOnce().firstOrNull { !it.isCustom }
            if (anyServer != null) {
                VpnRuntimeState.logDiagnostic("Trying cached server as fallback: ${anyServer.addressLabel}")
                val retryResult = withTimeoutOrNull(45_000L) {
                    repo.findBestVerifiedServer(
                        protocolPreference = settings.protocolPreference,
                        boostMode = boostActive,
                        protectSocket = socketProtector,
                        onProgress = onProgress,
                        onDiagnostic = onProgress,
                        sharedStats = liveStats
                    )
                }
                if (retryResult != null) {
                    val retryServer = retryResult
                    val retryProbe = PublicIpService.probeProxyExitIp(
                        server = retryServer,
                        timeoutMs = 6000,
                        protectSocket = socketProtector
                    )
                    if (retryProbe is ProxyProbeResult.Success) {
                        val verifiedServer = retryServer
                        val verifiedExitInfo = retryProbe.info
                        VpnRuntimeState.logDiagnostic("OK: ${verifiedServer.host}:${verifiedServer.port} (${verifiedServer.pingMs} ms) -> ${verifiedExitInfo.ip}")
                        activeServer = verifiedServer
                        teardownTunnel()

                        val builder = Builder()
                            .setSession("NOVA VPN · ${verifiedServer.displayName}")
                            .setMtu(1400)
                            .addAddress("10.88.0.2", 32)
                            .addRoute("0.0.0.0", 0)
                            .addAddress("fd00:0:0:0:0:0:0:2", 64)
                            .addRoute("::", 0)
                            .addDnsServer("1.1.1.1")
                            .addDnsServer("8.8.8.8")
                            .setBlocking(true)

                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            builder.setMetered(false)
                        }

                        settings.excludedPackages.forEach { pkg ->
                            runCatching { builder.addDisallowedApplication(pkg) }
                        }

                        val pfd = try {
                            builder.establish()
                        } catch (e: Exception) {
                            cleanupConnectionState()
                            VpnRuntimeState.update {
                                it.copy(status = VpnStatus.DISCONNECTED, lastError = "TUN setup failed: ${e.message}")
                            }
                            return
                        }

                        if (pfd == null) {
                            cleanupConnectionState()
                            VpnRuntimeState.update {
                                it.copy(status = VpnStatus.DISCONNECTED, lastError = "VPN permission revoked or unavailable.")
                            }
                            return
                        }

                        vpnInterface = pfd
                        val pool = RelayPool(
                            initialRelay = verifiedServer,
                            initialStandbys = withContext(Dispatchers.IO) {
                                repo.getStandbyRelays(
                                    countryCode = verifiedServer.countryCode,
                                    protocolPreference = settings.protocolPreference,
                                    preferProtocol = settings.protocolPreference,
                                    excludeIds = emptyList(),
                                    limit = RelayPool.DEFAULT_MAX_STANDBYS,
                                    maxAgeMs = 5 * 60_000
                                )
                            }
                        )
                        relayPool = pool
                        val newForwarder = TunForwarder(
                            tunFd = pfd,
                            relayPool = pool,
                            protectSocket = { sock -> protect(sock) },
                            protectDatagram = { dg -> protect(dg) },
                            onRelayPromoted = ::handleRelayPromoted,
                            onRelayInvalidated = { failed, reason -> handleRelayInvalidated(failed, reason) },
                            onRelayCorrected = ::handleRelayCorrected,
                            onStandbysNeeded = { requestStandbyReplenish("forwarder standbys low", force = false) }
                        )
                        forwarder = newForwarder
                        newForwarder.start()
                        startHealthPatrol()
                        startSessionSaveJob()

                        sessionStartMs = System.currentTimeMillis()
                        VpnRuntimeState.update {
                            it.copy(
                                status = VpnStatus.CONNECTED,
                                statusMessage = "Connected",
                                activeServer = verifiedServer,
                                tunnelExitIp = verifiedExitInfo,
                                connectedSinceMs = sessionStartMs,
                                elapsedSeconds = 0L,
                                downloadBps = 0L,
                                uploadBps = 0L,
                                totalDownloadedBytes = 0L,
                                totalUploadedBytes = 0L,
                                peakDownloadBps = 0L,
                                peakUploadBps = 0L,
                                speedHistory = emptyList(),
                                lastError = null
                            )
                        }

                        repo.saveConnectedState(
                            serverId = verifiedServer.id,
                            countryCode = verifiedServer.countryCode,
                            exitIp = verifiedExitInfo.ip,
                            connectedSinceMs = sessionStartMs
                        )

                        updateNotification("${verifiedServer.countryName} · ${verifiedExitInfo.ip}")
                        startStatsTicker()
                        return
                    }
                }
            }

            val errorText = "No live $targetName connected ($statsSummary). See Settings → Diagnostics."
            if (killSwitchEnabled) {
                enterKillSwitchBlock("No live $targetName reachable. Kill Switch is blocking traffic.")
            } else {
                cleanupConnectionState()
                VpnRuntimeState.update {
                    it.copy(status = VpnStatus.DISCONNECTED, lastError = errorText)
                }
            }
            return
        }

        val (verifiedServer, verifiedExitInfo) = discoveryResult
        VpnRuntimeState.logDiagnostic("OK: ${verifiedServer.host}:${verifiedServer.port} (${verifiedServer.pingMs} ms) -> ${verifiedExitInfo.ip}")

        teardownTunnel()

        activeServer = verifiedServer

        val builder = Builder()
            .setSession("NOVA VPN · ${verifiedServer.displayName}")
            .setMtu(1400)
            .addAddress("10.88.0.2", 32)
            .addRoute("0.0.0.0", 0)
            .addAddress("fd00:0:0:0:0:0:0:2", 64)
            .addRoute("::", 0)
            .addDnsServer("1.1.1.1")
            .addDnsServer("8.8.8.8")
            .setBlocking(true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        settings.excludedPackages.forEach { pkg ->
            runCatching { builder.addDisallowedApplication(pkg) }
        }

        val pfd = try {
            builder.establish()
        } catch (e: Exception) {
            cleanupConnectionState()
            VpnRuntimeState.update {
                it.copy(status = VpnStatus.DISCONNECTED, lastError = "TUN setup failed: ${e.message}")
            }
            return
        }

        if (pfd == null) {
            cleanupConnectionState()
            VpnRuntimeState.update {
                it.copy(status = VpnStatus.DISCONNECTED, lastError = "VPN permission revoked or unavailable.")
            }
            return
        }

        vpnInterface = pfd
        val pool = RelayPool(
            initialRelay = verifiedServer,
            initialStandbys = withContext(Dispatchers.IO) {
                repo.getStandbyRelays(
                    countryCode = verifiedServer.countryCode,
                    protocolPreference = settings.protocolPreference,
                    preferProtocol = settings.protocolPreference,
                    excludeIds = emptyList(),
                    limit = RelayPool.DEFAULT_MAX_STANDBYS,
                    maxAgeMs = 5 * 60_000
                )
            }
        )
        relayPool = pool
        val newForwarder = TunForwarder(
            tunFd = pfd,
            relayPool = pool,
            protectSocket = { sock -> protect(sock) },
            protectDatagram = { dg -> protect(dg) },
            onRelayPromoted = ::handleRelayPromoted,
            onRelayInvalidated = { failed, reason -> handleRelayInvalidated(failed, reason) },
            onRelayCorrected = ::handleRelayCorrected,
            onStandbysNeeded = { requestStandbyReplenish("forwarder standbys low", force = false) }
        )
        forwarder = newForwarder
        newForwarder.start()
        startHealthPatrol()
        startSessionSaveJob()

        sessionStartMs = System.currentTimeMillis()
        VpnRuntimeState.update {
            it.copy(
                status = VpnStatus.CONNECTED,
                statusMessage = "Connected",
                activeServer = verifiedServer,
                tunnelExitIp = verifiedExitInfo,
                connectedSinceMs = sessionStartMs,
                elapsedSeconds = 0L,
                downloadBps = 0L,
                uploadBps = 0L,
                totalDownloadedBytes = 0L,
                totalUploadedBytes = 0L,
                peakDownloadBps = 0L,
                peakUploadBps = 0L,
                speedHistory = emptyList(),
                lastError = null
            )
        }

        repo.saveConnectedState(
            serverId = verifiedServer.id,
            countryCode = verifiedServer.countryCode,
            exitIp = verifiedExitInfo.ip,
            connectedSinceMs = sessionStartMs
        )

        updateNotification("${verifiedServer.countryName} · ${verifiedExitInfo.ip}")
        startStatsTicker()
    }

    private fun cleanupConnectionState() {
        activeServer = null
        relayPool = null
        forwarder = null
        vpnInterface = null
        sessionStartMs = 0L
    }

    private fun startSessionSaveJob() {
        sessionSaveJob?.cancel()
        sessionSaveJob = serviceScope.launch {
            while (isActive) {
                try {
                    delay(30_000)
                    val snap = VpnRuntimeState.state.value
                    if (snap.status == VpnStatus.CONNECTED && activeServer != null && sessionStartMs > 0L) {
                        val now = System.currentTimeMillis()
                        val duration = ((now - sessionStartMs) / 1000L).coerceAtLeast(0L)
                        val rx = forwarder?.bytesDownloaded?.get() ?: snap.totalDownloadedBytes
                        val tx = forwarder?.bytesUploaded?.get() ?: snap.totalUploadedBytes
                        val session = VpnSessionEntity(
                            serverId = activeServer!!.id,
                            serverName = activeServer!!.displayName,
                            countryCode = activeServer!!.countryCode,
                            protocol = activeServer!!.protocolEnum.label,
                            originalIp = originalIpString.ifBlank { snap.originalIp?.ip.orEmpty() },
                            exitIp = snap.tunnelExitIp?.ip.orEmpty(),
                            bytesDownloaded = rx,
                            bytesUploaded = tx,
                            peakDownloadBps = snap.peakDownloadBps,
                            peakUploadBps = snap.peakUploadBps,
                            startedAtMs = sessionStartMs,
                            endedAtMs = now,
                            durationSec = duration
                        )
                        runCatching {
                            val repo = (application as NovaVpnApplication).repository
                            serviceScope.launch {
                                repo.recordSession(session)
                            }
                        }
                    }
                } catch (e: Exception) {
                    VpnRuntimeState.logDiagnostic("Session save error: ${e.javaClass.simpleName} — ${e.message}")
                }
            }
        }
    }

    private fun enterKillSwitchBlock(reason: String) {
        teardownTunnel()
        val pfd = runCatching {
            Builder()
                .setSession("NOVA VPN Kill Switch")
                .setMtu(1400)
                .addAddress("10.88.0.2", 32)
                .addRoute("0.0.0.0", 0)
                .addAddress("fd00:0:0:0:0:0:0:2", 64)
                .addRoute("::", 0)
                .addDnsServer("1.1.1.1")
                .establish()
        }.getOrNull()
        vpnInterface = pfd
        VpnRuntimeState.update {
            it.copy(
                status = VpnStatus.KILL_SWITCH_BLOCKED,
                statusMessage = reason,
                lastError = reason
            )
        }
        updateNotification("Kill Switch active · Traffic blocked")
    }

    private fun startStatsTicker() {
        statsJob?.cancel()
        statsJob = serviceScope.launch {
            var prevRx = 0L
            var prevTx = 0L
            while (isActive) {
                try {
                    delay(1000L)
                    val f = forwarder ?: continue
                    val rx = f.bytesDownloaded.get()
                    val tx = f.bytesUploaded.get()
                    val dlSpeed = (rx - prevRx).coerceAtLeast(0L)
                    val ulSpeed = (tx - prevTx).coerceAtLeast(0L)
                    prevRx = rx
                    prevTx = tx

                    val elapsed = ((System.currentTimeMillis() - sessionStartMs) / 1000L).coerceAtLeast(0L)
                    val sample = SpeedSample(System.currentTimeMillis(), dlSpeed, ulSpeed)

                    VpnRuntimeState.update { cur ->
                        val history = (cur.speedHistory + sample).takeLast(30)
                        cur.copy(
                            downloadBps = dlSpeed,
                            uploadBps = ulSpeed,
                            totalDownloadedBytes = rx,
                            totalUploadedBytes = tx,
                            peakDownloadBps = maxOf(cur.peakDownloadBps, dlSpeed),
                            peakUploadBps = maxOf(cur.peakUploadBps, ulSpeed),
                            elapsedSeconds = elapsed,
                            speedHistory = history,
                            activeTcpFlows = f.activeFlowCount(),
                            dnsQueriesResolved = f.dnsQueries.get()
                        )
                    }

                    val srv = activeServer
                    if (srv != null) {
                        val (dlVal, dlUnit) = CountryUtils.formatSpeedMbpsOrKbps(dlSpeed)
                        val (ulVal, ulUnit) = CountryUtils.formatSpeedMbpsOrKbps(ulSpeed)
                        updateNotification("${srv.countryName} · ↓ $dlVal $dlUnit  ↑ $ulVal $ulUnit")
                    }
                } catch (e: Exception) {
                    VpnRuntimeState.logDiagnostic("Stats ticker error: ${e.javaClass.simpleName} — ${e.message}")
                }
            }
        }
    }

    private fun disconnectAndStop(saveSession: Boolean, error: String?) {
        if (disconnecting) return
        disconnecting = true

        connectJob?.cancel()
        statsJob?.cancel()
        sessionSaveJob?.cancel()

        val snap = VpnRuntimeState.state.value
        val srv = activeServer
        if (saveSession && srv != null && sessionStartMs > 0L) {
            val endMs = System.currentTimeMillis()
            val duration = ((endMs - sessionStartMs) / 1000L).coerceAtLeast(1L)
            val rx = forwarder?.bytesDownloaded?.get() ?: snap.totalDownloadedBytes
            val tx = forwarder?.bytesUploaded?.get() ?: snap.totalUploadedBytes
            val session = VpnSessionEntity(
                serverId = srv.id,
                serverName = srv.displayName,
                countryCode = srv.countryCode,
                protocol = srv.protocolEnum.label,
                originalIp = originalIpString.ifBlank { snap.originalIp?.ip.orEmpty() },
                exitIp = snap.tunnelExitIp?.ip.orEmpty(),
                bytesDownloaded = rx,
                bytesUploaded = tx,
                peakDownloadBps = snap.peakDownloadBps,
                peakUploadBps = snap.peakUploadBps,
                startedAtMs = sessionStartMs,
                endedAtMs = endMs,
                durationSec = duration
            )
            runCatching {
                val repo = (application as NovaVpnApplication).repository
                serviceScope.launch {
                    withTimeoutOrNull(2_500L) { repo.recordSession(session) }
                }
            }
        }

        teardownTunnel()
        sessionStartMs = 0L
        VpnRuntimeState.resetToDisconnected(error)
        serviceScope.launch {
            val repo = (application as NovaVpnApplication).repository
            repo.clearConnectedState()
        }
        if (error == null || error.isBlank()) {
            wasConnectedBeforeInternetLoss = false
            lastConnectedServerId = null
            lastConnectedCountryCode = null
        }
        releaseWakeLock()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        disconnecting = false
    }

    private fun startHealthPatrol() {
        healthJob?.cancel()
        healthJob = serviceScope.launch {
            while (isActive) {
                try {
                    delay(5_000)
                    val pool = relayPool ?: continue
                    val active = pool.activeRelay()
                    val probe = PublicIpService.probeProxyExitIp(
                        server = active,
                        timeoutMs = 6000,
                        protectSocket = socketProtector
                    )
                    when (probe) {
                        is ProxyProbeResult.Success -> {
                            patrolFailures = 0
                            pool.recordSuccess(active, probe.latencyMs)
                            handleRelayCorrected(active)
                            val slowLimit = pool.slowLimitMs()
                            if (probe.latencyMs > slowLimit) {
                                val promotion = pool.rotateForPerformance(probe.latencyMs, slowLimit)
                                if (promotion != null) {
                                    handleRelayPromoted(promotion)
                                }
                            }
                        }
                        else -> {
                            val promotion = pool.markActiveUnhealthy("health patrol probe failed")
                            if (promotion != null) {
                                handleRelayPromoted(promotion)
                            } else {
                                handleRelayInvalidated(active, "health patrol probe failed")
                            }
                            requestStandbyReplenish("patrol unhealthy", force = true)
                        }
                    }
                } catch (e: Exception) {
                    VpnRuntimeState.logDiagnostic("Health patrol error: ${e.javaClass.simpleName} — ${e.message}")
                }
            }
        }
    }

    private fun requestStandbyReplenish(reason: String, force: Boolean) {
        synchronized(replenishLock) {
            val now = System.currentTimeMillis()
            if (!force && now - lastReplenishAtMs < 15_000L) return
            lastReplenishAtMs = now
        }
        replenishJob?.cancel()
        replenishJob = serviceScope.launch {
            val repo = (application as NovaVpnApplication).repository
            val settings = repo.getSettingsOnce()
            val pool = relayPool ?: return@launch
            val active = pool.activeRelay()
            if (active.isCustom) return@launch
            val excludeIds = pool.knownIds()
            val cached = repo.getStandbyRelays(
                countryCode = active.countryCode,
                protocolPreference = settings.protocolPreference,
                preferProtocol = settings.protocolPreference,
                excludeIds = excludeIds,
                limit = RelayPool.DEFAULT_MAX_STANDBYS,
                maxAgeMs = 5 * 60_000
            )
            val first = pool.addStandbys(cached)
            if (first.promotion != null) handleRelayPromoted(first.promotion)
            if (pool.healthyStandbyCount() < RelayPool.MIN_HEALTHY_STANDBYS) {
                val discovered = repo.discoverStandbyRelays(
                    countryCode = active.countryCode,
                    protocolPreference = settings.protocolPreference,
                    preferProtocol = settings.protocolPreference,
                    excludeIds = pool.knownIds(),
                    needed = 4,
                    budgetMs = 20_000,
                    protectSocket = socketProtector,
                    onDiagnostic = { VpnRuntimeState.logDiagnostic(it) }
                )
                val second = pool.addStandbys(discovered)
                if (second.promotion != null) handleRelayPromoted(second.promotion)
            }
        }
    }

    private fun handleRelayPromoted(promotion: RelayPool.Promotion) {
        serviceScope.launch {
            VpnRuntimeState.logDiagnostic("Relay promoted: ${promotion.from.addressLabel} -> ${promotion.to.addressLabel} (${promotion.reason})")
            activeServer = promotion.to
            if (promotion.to.lastExitIp.isNullOrBlank().not()) {
                VpnRuntimeState.update { it.copy(tunnelExitIp = PublicIpInfo(ip = promotion.to.lastExitIp, countryCode = promotion.to.countryCode, countryName = promotion.to.countryName, city = promotion.to.city)) }
            }
            requestStandbyReplenish("after promotion", force = false)
        }
    }

    private fun handleRelayInvalidated(failed: VpnServerEntity, reason: String) {
        serviceScope.launch {
            VpnRuntimeState.logDiagnostic("Relay invalidated: ${failed.addressLabel} ($reason)")
            requestStandbyReplenish("invalidation ${failed.addressLabel}", force = true)
        }
    }

    private fun handleRelayCorrected(server: VpnServerEntity) {
        serviceScope.launch {
            val repo = (application as NovaVpnApplication).repository
            repo.recordRelayHealth(server)
            VpnRuntimeState.logDiagnostic("Relay healthy: ${server.addressLabel}")
        }
    }

    private fun teardownTunnel() {
        healthJob?.cancel()
        healthJob = null
        replenishJob?.cancel()
        replenishJob = null
        sessionSaveJob?.cancel()
        sessionSaveJob = null
        relayPool = null
        runCatching { forwarder?.stop() }
        forwarder = null
        runCatching { vpnInterface?.close() }
        vpnInterface = null
        activeServer = null
    }

    override fun onRevoke() {
        disconnectAndStop(saveSession = true, error = "VPN disconnected by Android")
        super.onRevoke()
    }

    override fun onDestroy() {
        statsJob?.cancel()
        connectJob?.cancel()
        healthJob?.cancel()
        replenishJob?.cancel()
        sessionSaveJob?.cancel()
        runCatching { connectivityManager?.unregisterNetworkCallback(underlyingNetworkCallback) }
        runCatching { connectivityManager?.unregisterNetworkCallback(internetCallback) }
        connectivityManager = null
        teardownTunnel()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.vpn_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.vpn_channel_desc)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val disconnectIntent = Intent(this, NovaVpnService::class.java).apply {
            action = ACTION_DISCONNECT
        }
        val disconnectPending = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(
                this,
                1,
                disconnectIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            PendingIntent.getService(
                this,
                1,
                disconnectIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setContentTitle("NOVA VPN")
            .setContentText(text)
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setColor(0xFFFF6A1A.toInt())
            .addAction(0, getString(R.string.btn_disconnect), disconnectPending)
            .build()
    }

    private fun startForegroundNotification(text: String) {
        val notification = buildNotification(text)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }
    }

    private fun updateNotification(text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(text))
        }
    }

    companion object {
        const val ACTION_CONNECT = "com.example.vpn.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.example.vpn.ACTION_DISCONNECT"
        const val EXTRA_SERVER_ID = "extra_server_id"
        const val EXTRA_COUNTRY_CODE = "extra_country_code"
        const val EXTRA_KILL_SWITCH = "extra_kill_switch"
        private const val CHANNEL_ID = "nova_vpn_channel"
        private const val NOTIFICATION_ID = 4201

        fun startConnect(
            context: Context,
            serverId: String?,
            countryCode: String? = null,
            killSwitch: Boolean
        ) {
            val intent = Intent(context, NovaVpnService::class.java).apply {
                action = ACTION_CONNECT
                if (serverId != null) putExtra(EXTRA_SERVER_ID, serverId)
                if (countryCode != null) putExtra(EXTRA_COUNTRY_CODE, countryCode)
                putExtra(EXTRA_KILL_SWITCH, killSwitch)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun startDisconnect(context: Context) {
            val intent = Intent(context, NovaVpnService::class.java).apply {
                action = ACTION_DISCONNECT
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun requestBatteryOptimizationExemption(activity: android.app.Activity) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
            val pm = activity.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(activity.packageName)) {
                val intent = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(android.net.Uri.parse("package:${activity.packageName}"))
                activity.startActivity(intent)
            }
        }
    }
}
