package com.example.ui

import android.app.Activity
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.NovaVpnApplication
import com.example.data.VpnCountryCatalog
import com.example.data.model.AppearanceMode
import com.example.data.model.ProtocolPreference
import com.example.data.model.ProxyProtocol
import com.example.data.model.UserSettings
import com.example.data.model.VpnServerEntity
import com.example.data.model.VpnSessionEntity
import com.example.data.remote.LiveServerFetcher
import com.example.monetization.MonetagAdKind
import com.example.monetization.MonetagAdManager
import com.example.monetization.MonetagAdRequest
import com.example.monetization.MonetagAdResult
import com.example.update.AppUpdateManager
import com.example.update.UpdateState
import com.example.vpn.NovaVpnService
import com.example.vpn.VpnRuntimeSnapshot
import com.example.vpn.VpnRuntimeState
import com.example.vpn.VpnStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

enum class AppScreen {
    SPLASH,
    ONBOARDING,
    MAIN,
    ABOUT,
    SPLIT_TUNNEL,
    DIAGNOSTICS
}

enum class MainTab {
    HOME,
    SERVERS,
    STATS,
    SETTINGS
}

enum class ServerFilter {
    ALL,
    FAST,
    CUSTOM
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val novaApp = application as NovaVpnApplication
    private val repo = novaApp.repository
    val monetagAdManager: MonetagAdManager = novaApp.monetagAdManager
    private val updateManager: AppUpdateManager = novaApp.appUpdateManager

    val runtimeState: StateFlow<VpnRuntimeSnapshot> = VpnRuntimeState.state
    val activeAdRequest: StateFlow<MonetagAdRequest?> = monetagAdManager.activeRequest
    val updateState: StateFlow<UpdateState> = updateManager.state

    private val _rewardAdLoading = MutableStateFlow(false)
    val rewardAdLoading: StateFlow<Boolean> = _rewardAdLoading.asStateFlow()

    // Ad frequency gates / cooldowns (all placements are also gated by UserSettings.areAdsSuppressed)
    private val connectAdGate = AtomicBoolean(false)
    private val disconnectAdGate = AtomicBoolean(false)
    private val rewardAdGate = AtomicBoolean(false)
    private val sponsoredAdGate = AtomicBoolean(false)
    @Volatile
    private var lastInterstitialShownAtMs: Long = 0L

    val servers: StateFlow<List<VpnServerEntity>> = repo.serversFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )
    val sessions: StateFlow<List<VpnSessionEntity>> = repo.sessionsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )
    val settings: StateFlow<UserSettings> = repo.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = UserSettings()
    )

    private val _currentScreen = MutableStateFlow(AppScreen.SPLASH)
    val currentScreen: StateFlow<AppScreen> = _currentScreen.asStateFlow()

    private val _currentTab = MutableStateFlow(MainTab.HOME)
    val currentTab: StateFlow<MainTab> = _currentTab.asStateFlow()

    private val _serverFilter = MutableStateFlow(ServerFilter.ALL)
    val serverFilter: StateFlow<ServerFilter> = _serverFilter.asStateFlow()

    private val _serverSearchQuery = MutableStateFlow("")
    val serverSearchQuery: StateFlow<String> = _serverSearchQuery.asStateFlow()

    private val _isRefreshingServers = MutableStateFlow(false)
    val isRefreshingServers: StateFlow<Boolean> = _isRefreshingServers.asStateFlow()

    private val _fetchingCountryCode = MutableStateFlow<String?>(null)
    val fetchingCountryCode: StateFlow<String?> = _fetchingCountryCode.asStateFlow()

    private val _isCheckingIp = MutableStateFlow(false)
    val isCheckingIp: StateFlow<Boolean> = _isCheckingIp.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private val _probingServerId = MutableStateFlow<String?>(null)
    val probingServerId: StateFlow<String?> = _probingServerId.asStateFlow()

    private val _isScanningFast = MutableStateFlow(false)
    val isScanningFast: StateFlow<Boolean> = _isScanningFast.asStateFlow()

    private val _fastScanStatus = MutableStateFlow("")
    val fastScanStatus: StateFlow<String> = _fastScanStatus.asStateFlow()

    init {
        viewModelScope.launch {
            refreshPublicIp()
        }
        viewModelScope.launch {
            refreshServers(showMessage = false)
        }
        // Restore persistent VPN connection state on app launch.
        // If the app was closed while connected, auto-reconnect to the same location.
        viewModelScope.launch {
            val state = repo.getConnectedStateOnce()
            if (state != null && state.serverId != null) {
                VpnRuntimeState.logDiagnostic("Restoring persistent connection on app launch to ${state.serverId}")
                NovaVpnService.startConnect(
                    context = getApplication<Application>(),
                    serverId = state.serverId,
                    countryCode = state.countryCode,
                    killSwitch = settings.value.killSwitch
                )
            } else if (state != null && state.countryCode != null) {
                VpnRuntimeState.logDiagnostic("Restoring persistent connection on app launch to ${state.countryCode}")
                NovaVpnService.startConnect(
                    context = getApplication<Application>(),
                    serverId = null,
                    countryCode = state.countryCode,
                    killSwitch = settings.value.killSwitch
                )
            }
        }
    }

    fun checkForUpdate() = updateManager.checkForUpdate()

    fun downloadUpdate() = updateManager.downloadUpdate()

    fun cancelUpdate() = updateManager.cancelDownload()

    fun installUpdate(activity: Activity): Boolean = updateManager.install(activity)

    /**
     * Placement 1 — pre-connect Monetag interstitial.
     * Skipped when ads are suppressed (Pro / active boost), when Monetag is not configured,
     * when the activity is going away, or when another interstitial ran within the last 40s.
     * Never blocks connecting: the callback always fires exactly once (fail-open).
     */
    fun showInterstitialBeforeConnect(activity: Activity, onProceed: () -> Unit) {
        var proceeded = false
        val proceedOnce: () -> Unit = {
            if (!proceeded) {
                proceeded = true
                onProceed()
            }
        }
        if (!connectAdGate.compareAndSet(false, true)) return
        viewModelScope.launch {
            var allowProceed = true
            try {
                val saved = repo.getSettingsOnce()
                val now = System.currentTimeMillis()
                val eligible = !saved.areAdsSuppressed &&
                    !activity.isFinishing &&
                    !activity.isDestroyed &&
                    monetagAdManager.isConfigured &&
                    (now - lastInterstitialShownAtMs) >= CONNECT_INTERSTITIAL_COOLDOWN_MS
                if (eligible) {
                    lastInterstitialShownAtMs = System.currentTimeMillis()
                    monetagAdManager.showAd(
                        kind = MonetagAdKind.INTERSTITIAL,
                        requestVar = "connect",
                        timeoutMs = 25_000L
                    )
                }
            } catch (e: CancellationException) {
                allowProceed = false
                throw e
            } finally {
                connectAdGate.set(false)
                if (allowProceed) proceedOnce()
            }
        }
    }

    /**
     * Placement 2 — opt-in rewarded "2h Ad-Free Boost" video on Home while disconnected.
     * The boost is granted only when Monetag reports the reward as valued.
     */
    fun showRewardedAd(activity: Activity) {
        if (!rewardAdGate.compareAndSet(false, true)) return
        if (runtimeState.value.status != VpnStatus.DISCONNECTED) {
            rewardAdGate.set(false)
            _snackbarMessage.value = "Disconnect first to watch a rewarded boost ad."
            return
        }
        viewModelScope.launch {
            try {
                val saved = repo.getSettingsOnce()
                if (saved.adsRemoved) {
                    _snackbarMessage.value = "Ads are already disabled on this device."
                    return@launch
                }
                if (activity.isFinishing || activity.isDestroyed) return@launch
                if (!monetagAdManager.isConfigured) {
                    _snackbarMessage.value = "Rewarded ads are not configured yet."
                    return@launch
                }
                _rewardAdLoading.value = true
                val result = monetagAdManager.showAd(
                    kind = MonetagAdKind.REWARDED,
                    requestVar = "reward",
                    timeoutMs = 45_000L
                )
                when (result) {
                    is MonetagAdResult.Rewarded -> {
                        val expiry = System.currentTimeMillis() + 2L * 60L * 60L * 1000L
                        repo.setBoostExpiresAt(expiry)
                        lastInterstitialShownAtMs = System.currentTimeMillis()
                        _snackbarMessage.value = "2h Ad-Free Boost unlocked! Ads paused for 2 hours."
                    }
                    is MonetagAdResult.Completed -> {
                        _snackbarMessage.value = "Watch the full ad to unlock the 2h Ad-Free Boost."
                    }
                    is MonetagAdResult.Failed -> {
                        val reason = result.reason
                        if (reason.isNotBlank() && reason != "Ad closed" && reason != "Ad dismissed") {
                            _snackbarMessage.value = "Rewarded ad unavailable: $reason"
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                _rewardAdLoading.value = false
                rewardAdGate.set(false)
            }
        }
    }

    /**
     * Placement 3 — user-tapped "Sponsored" card in Locations lists opens a Monetag ad.
     */
    fun showSponsoredAd(activity: Activity) {
        if (!sponsoredAdGate.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                val saved = repo.getSettingsOnce()
                if (saved.areAdsSuppressed) return@launch
                if (activity.isFinishing || activity.isDestroyed) return@launch
                if (!monetagAdManager.isConfigured) {
                    _snackbarMessage.value = "Sponsored placements are not configured yet."
                    return@launch
                }
                lastInterstitialShownAtMs = System.currentTimeMillis()
                val result = monetagAdManager.showAd(
                    kind = MonetagAdKind.SPONSORED,
                    requestVar = "sponsored",
                    timeoutMs = 25_000L
                )
                if (result is MonetagAdResult.Failed && result.reason.startsWith("Timed out")) {
                    _snackbarMessage.value = "Sponsored ad took too long — try again later."
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                sponsoredAdGate.set(false)
            }
        }
    }

    fun finishSplash() {
        viewModelScope.launch {
            val saved = repo.getSettingsOnce()
            _currentScreen.value = if (saved.onboardingCompleted) AppScreen.MAIN else AppScreen.ONBOARDING
        }
    }

    fun completeOnboarding() {
        viewModelScope.launch {
            repo.setOnboardingCompleted(true)
            _currentScreen.value = AppScreen.MAIN
        }
    }

    fun navigateTo(screen: AppScreen) {
        _currentScreen.value = screen
    }

    fun selectTab(tab: MainTab) {
        _currentTab.value = tab
    }

    fun setServerFilter(filter: ServerFilter) {
        _serverFilter.value = filter
    }

    fun setServerSearchQuery(query: String) {
        _serverSearchQuery.value = query
    }

    fun clearSnackbar() {
        _snackbarMessage.value = null
    }

    fun showMessage(msg: String) {
        _snackbarMessage.value = msg
    }

    fun refreshPublicIp() {
        viewModelScope.launch {
            _isCheckingIp.value = true
            val info = repo.fetchCurrentPublicIp()
            if (info != null) {
                val snap = VpnRuntimeState.state.value
                if (snap.status == VpnStatus.CONNECTED) {
                    VpnRuntimeState.update { it.copy(tunnelExitIp = info) }
                } else {
                    VpnRuntimeState.setOriginalIp(info)
                }
            }
            _isCheckingIp.value = false
        }
    }

    fun refreshServers(showMessage: Boolean = true) {
        if (_isRefreshingServers.value) return
        viewModelScope.launch {
            _isRefreshingServers.value = true
            val result = repo.refreshLiveServers()
            _isRefreshingServers.value = false
            if (showMessage) {
                result.onSuccess { count ->
                    _snackbarMessage.value = "Synced $count live relay nodes across countries"
                }.onFailure { err ->
                    _snackbarMessage.value = err.message ?: "Could not fetch live servers"
                }
            }
        }
    }

    fun updateAllFromHome() {
        refreshPublicIp()
        refreshServers(showMessage = true)
    }

    fun scanFastNodes() {
        if (_isScanningFast.value) return
        viewModelScope.launch {
            _isScanningFast.value = true
            _fastScanStatus.value = "Starting fast relay scan…"
            val found = repo.scanFastVerifiedServers(
                protocolPreference = settings.value.protocolPreference,
                maxCandidates = 72,
                targetVerifiedCount = 10,
                onProgress = { msg -> _fastScanStatus.value = msg }
            )
            _isScanningFast.value = false
            _fastScanStatus.value = ""
            _snackbarMessage.value = if (found > 0) {
                "Verified $found fast working relays"
            } else {
                "No public relays responded — try Refresh or add a proxy"
            }
        }
    }

    fun clearDiagnostics() {
        VpnRuntimeState.clearDiagnostics()
        _snackbarMessage.value = "Diagnostics log cleared"
    }

    fun selectAutoLocation() {
        viewModelScope.launch {
            repo.setSelectedCountry(null)
            _snackbarMessage.value = "Auto Location enabled — picks fastest verified country"
        }
    }

    fun selectCountry(countryCode: String, autoFetchIfEmpty: Boolean = true) {
        val cc = countryCode.trim().uppercase()
        val countryName = VpnCountryCatalog.findByCode(cc)?.name ?: cc
        viewModelScope.launch {
            repo.setSelectedCountry(cc)
            if (autoFetchIfEmpty) {
                val hasNodes = servers.value.any { it.countryCode.equals(cc, ignoreCase = true) }
                if (!hasNodes) {
                    _fetchingCountryCode.value = cc
                    val found = repo.fetchAndProbeCountry(cc)
                    _fetchingCountryCode.value = null
                    if (found.isNotEmpty()) {
                        _snackbarMessage.value = "Found ${found.size} live nodes in $countryName"
                    } else {
                        _snackbarMessage.value = "No public relays online in $countryName right now — tap Connect to retry"
                    }
                }
            }
        }
    }

    fun selectServer(server: VpnServerEntity) {
        viewModelScope.launch {
            repo.setSelectedServer(serverId = server.id, autoLocation = false)
        }
    }

    fun verifySingleServer(server: VpnServerEntity) {
        viewModelScope.launch {
            _probingServerId.value = server.id
            val updated = repo.verifyAndUpdateServer(server)
            _probingServerId.value = null
            if (updated != null) {
                _snackbarMessage.value = "Verified ${updated.countryName} · ${updated.pingMs} ms (IP: ${updated.lastExitIp ?: "ok"})"
            } else {
                _snackbarMessage.value = "Node ${server.host}:${server.port} did not respond to tunnel test"
            }
        }
    }

    fun addCustomServerFromInput(
        uriOrHost: String,
        portText: String,
        label: String,
        protocol: ProxyProtocol,
        username: String,
        password: String
    ): Boolean {
        val trimmed = uriOrHost.trim()
        val parsed = if (trimmed.contains("://") || trimmed.contains("t.me/socks", ignoreCase = true) || trimmed.contains(":")) {
            LiveServerFetcher.parseProxyUri(trimmed, protocol)
        } else {
            val port = portText.trim().toIntOrNull()
            if (trimmed.isEmpty() || port == null || port !in 1..65535) {
                null
            } else {
                VpnServerEntity(
                    id = "custom_${protocol.name.lowercase()}_${trimmed}_$port",
                    host = trimmed,
                    port = port,
                    protocol = protocol.name,
                    countryCode = "XX",
                    countryName = label.ifBlank { "Custom ${protocol.label}" },
                    city = "",
                    displayName = label.ifBlank { "${protocol.label} Relay" },
                    username = username.trim().takeIf { it.isNotEmpty() },
                    password = password.trim().takeIf { it.isNotEmpty() },
                    isCustom = true,
                    source = "Custom"
                )
            }
        }

        if (parsed == null) {
            _snackbarMessage.value = "Enter a valid proxy URI, tg://socks link, or host and port"
            return false
        }

        val finalEntity = parsed.copy(
            displayName = if (label.isNotBlank()) label.trim() else parsed.displayName,
            username = username.trim().takeIf { it.isNotEmpty() } ?: parsed.username,
            password = password.trim().takeIf { it.isNotEmpty() } ?: parsed.password
        )

        viewModelScope.launch {
            repo.addCustomServer(finalEntity)
            repo.setSelectedServer(finalEntity.id, autoLocation = false)
            _snackbarMessage.value = "Added ${finalEntity.displayName}. Testing connection…"
            _probingServerId.value = finalEntity.id
            val verified = repo.verifyAndUpdateServer(finalEntity)
            _probingServerId.value = null
            if (verified != null) {
                _snackbarMessage.value = "Verified! Exit IP: ${verified.lastExitIp ?: "active"} (${verified.pingMs} ms)"
            } else {
                _snackbarMessage.value = "Saved ${finalEntity.host}:${finalEntity.port} (handshake unreachable right now)"
            }
        }
        return true
    }

    fun deleteCustomServer(server: VpnServerEntity) {
        viewModelScope.launch {
            repo.deleteServer(server.id)
            if (settings.value.selectedServerId == server.id) {
                repo.setSelectedServer(null, autoLocation = true)
            }
            _snackbarMessage.value = "Removed ${server.displayName}"
        }
    }

    fun startVpnConnection(serverIdOverride: String? = null, countryCodeOverride: String? = null) {
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            // Read persisted settings once instead of the StateFlow's initial default:
            // a freshly created ViewModel otherwise connects with stale autoLocation/killSwitch.
            val st = repo.getSettingsOnce()
            val resolvedServerId = serverIdOverride
                ?: if (countryCodeOverride == null && !st.autoLocation) st.selectedServerId else null
            val resolvedCountry = countryCodeOverride
                ?: if (!st.autoLocation && resolvedServerId == null) st.selectedCountryCode else null
            NovaVpnService.startConnect(
                context = ctx,
                serverId = resolvedServerId,
                countryCode = resolvedCountry,
                killSwitch = st.killSwitch
            )
        }
    }

    /**
     * Placement 4 — post-disconnect Monetag interstitial for sessions that lasted at least
     * 60 seconds. The disconnect itself is requested immediately; the ad only opens after the
     * tunnel has begun tearing down, and only when ads are not suppressed and no other
     * interstitial ran within the last 60 seconds.
     */
    fun disconnectVpn() {
        val ctx = getApplication<Application>()
        val snapshot = runtimeState.value
        NovaVpnService.startDisconnect(ctx)
        if (snapshot.status != VpnStatus.CONNECTED) return
        if (snapshot.elapsedSeconds < DISCONNECT_AD_MIN_SESSION_SECONDS) return
        if (!disconnectAdGate.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                val saved = repo.getSettingsOnce()
                val now = System.currentTimeMillis()
                val eligible = !saved.areAdsSuppressed &&
                    monetagAdManager.isConfigured &&
                    snapshot.connectedSinceMs > 0L &&
                    (now - lastInterstitialShownAtMs) >= DISCONNECT_AD_COOLDOWN_MS
                if (!eligible) return@launch
                // Let the tunnel teardown begin so the ad never overlaps a live session.
                delay(350L)
                if (runtimeState.value.status == VpnStatus.CONNECTED) return@launch
                lastInterstitialShownAtMs = System.currentTimeMillis()
                monetagAdManager.showAd(
                    kind = MonetagAdKind.INTERSTITIAL,
                    requestVar = "disconnect",
                    timeoutMs = 25_000L
                )
            } catch (e: CancellationException) {
                throw e
            } finally {
                disconnectAdGate.set(false)
            }
        }
    }

    fun clearSessionHistory() {
        viewModelScope.launch {
            repo.clearSessions()
            _snackbarMessage.value = "Session history cleared"
        }
    }

    fun setAutoConnect(enabled: Boolean) {
        viewModelScope.launch { repo.setAutoConnect(enabled) }
    }

    fun setKillSwitch(enabled: Boolean) {
        viewModelScope.launch { repo.setKillSwitch(enabled) }
    }

    fun setProtocolPreference(pref: ProtocolPreference) {
        viewModelScope.launch { repo.setProtocolPreference(pref) }
    }

    fun setAppearanceMode(mode: AppearanceMode) {
        viewModelScope.launch { repo.setAppearanceMode(mode) }
    }

    fun setNotificationsEnabled(enabled: Boolean) {
        viewModelScope.launch { repo.setNotificationsEnabled(enabled) }
    }

    fun toggleExcludedPackage(packageName: String) {
        viewModelScope.launch { repo.toggleExcludedPackage(packageName) }
    }

    companion object {
        private const val CONNECT_INTERSTITIAL_COOLDOWN_MS = 40_000L
        private const val DISCONNECT_AD_MIN_SESSION_SECONDS = 60L
        private const val DISCONNECT_AD_COOLDOWN_MS = 60_000L
    }
}
