package com.example.data

import com.example.data.local.NovaDao
import com.example.data.local.SettingsDataStore
import com.example.data.model.AppearanceMode
import com.example.data.model.ProtocolPreference
import com.example.data.model.ProxyProtocol
import com.example.data.model.PublicIpInfo
import com.example.data.model.UserSettings
import com.example.data.model.VpnServerEntity
import com.example.data.model.VpnSessionEntity
import com.example.data.remote.LiveServerFetcher
import com.example.data.remote.PublicIpService
import com.example.data.remote.PublicIpService.ProxyProbeResult
import com.example.vpn.ProxyConnector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Socket
import java.util.concurrent.TimeUnit

class VpnRepository(
    private val dao: NovaDao,
    private val settingsStore: SettingsDataStore
) {
    private val refreshMutex = Mutex()

    val serversFlow: Flow<List<VpnServerEntity>> = dao.observeServers()
    val sessionsFlow: Flow<List<VpnSessionEntity>> = dao.observeSessions()
    val settingsFlow: Flow<UserSettings> = settingsStore.settingsFlow

    suspend fun getSettingsOnce(): UserSettings = settingsStore.getSettingsOnce()
    suspend fun getServerById(id: String): VpnServerEntity? = dao.getServerById(id)
    suspend fun getAllServersOnce(): List<VpnServerEntity> = dao.getAllServersOnce()

    suspend fun fetchCurrentPublicIp(): PublicIpInfo? = PublicIpService.fetchCurrentPublicIp()

    @Volatile
    private var lastPoolRefreshMs: Long = 0L

    @Volatile
    private var lastSourceSummary: String = ""

    @Volatile
    var socketProtector: ((Socket) -> Boolean)? = null

    suspend fun refreshLiveServers(
        protectSocket: ((Socket) -> Boolean)? = null,
        skipPrePing: Boolean = false
    ): Result<Int> = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            try {
                val (fetched, summary) = LiveServerFetcher.fetchLivePublicServersWithSummary(
                    protectSocket = protectSocket
                )
                lastSourceSummary = summary
                if (fetched.isEmpty()) {
                    return@withLock Result.failure(
                        IllegalStateException(
                            "Unable to reach live server directories ($summary). Check internet or add a custom proxy."
                        )
                    )
                }
                dao.replacePublicServers(fetched)
                lastPoolRefreshMs = System.currentTimeMillis()

                if (!skipPrePing) {
                    prePingServers(fetched, protectSocket)
                }
                Result.success(fetched.size)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    private suspend fun prePingServers(
        servers: List<VpnServerEntity>,
        protectSocket: ((Socket) -> Boolean)?
    ) = withContext(Dispatchers.IO) {
        coroutineScope {
            servers.map { server ->
                async {
                    val ping = ProxyConnector.measureTcpPingMs(
                        host = server.host,
                        port = server.port,
                        timeoutMs = 3000,
                        protectSocket = protectSocket
                    )
                    if (ping > 0) {
                        dao.updateServerProbeResult(
                            id = server.id,
                            pingMs = ping,
                            verified = false,
                            checkedAt = System.currentTimeMillis(),
                            exitIp = null,
                            countryCode = "",
                            countryName = "",
                            city = ""
                        )
                    }
                }
            }.awaitAll()
        }
    }

    suspend fun fetchAndProbeCountry(
        countryCode: String,
        protectSocket: ((Socket) -> Boolean)? = null,
        skipPrePing: Boolean = false
    ): List<VpnServerEntity> = withContext(Dispatchers.IO) {
        val cc = countryCode.trim().uppercase()
        val fetched = LiveServerFetcher.fetchLiveServersForCountry(cc, protectSocket = protectSocket)
        if (fetched.isNotEmpty()) {
            dao.upsertServers(fetched)
            if (!skipPrePing) {
                prePingServers(fetched, protectSocket)
            }
            dao.getAllServersOnce().filter { it.countryCode.equals(cc, ignoreCase = true) }
        } else {
            emptyList()
        }
    }

    class BatchStats {
        private val testedCount = java.util.concurrent.atomic.AtomicInteger(0)
        private val unreachableCount = java.util.concurrent.atomic.AtomicInteger(0)
        private val targetFailedCount = java.util.concurrent.atomic.AtomicInteger(0)
        @Volatile var unreachableSampleError: String = ""
        @Volatile var targetSampleError: String = ""

        val tested: Int get() = testedCount.get()
        val unreachable: Int get() = unreachableCount.get()
        val targetFailed: Int get() = targetFailedCount.get()

        fun incTested() = testedCount.incrementAndGet()
        fun recordUnreachable(reason: String) {
            unreachableCount.incrementAndGet()
            if (unreachableSampleError.isBlank()) unreachableSampleError = reason
        }
        fun recordTargetFailed(reason: String) {
            targetFailedCount.incrementAndGet()
            if (targetSampleError.isBlank()) targetSampleError = reason
        }
    }

    private suspend fun raceCandidatesSlidingWindow(
        candidates: List<VpnServerEntity>,
        preferredCountryCode: String?,
        timeoutMs: Int,
        workerCount: Int,
        protectSocket: ((Socket) -> Boolean)?,
        stats: BatchStats,
        onProgress: ((String) -> Unit)?
    ): VpnServerEntity? = coroutineScope {
        if (candidates.isEmpty()) return@coroutineScope null
        val queue = Channel<VpnServerEntity>(capacity = Channel.UNLIMITED)
        candidates.forEach { queue.trySend(it) }
        queue.close()

        val resultChannel = Channel<VpnServerEntity>(capacity = Channel.UNLIMITED)
        val winnerFound = java.util.concurrent.atomic.AtomicBoolean(false)
        val probeSockets = java.util.concurrent.CopyOnWriteArrayList<Socket>()
        val trackingProtector: (Socket) -> Boolean = { sock ->
            probeSockets.add(sock)
            protectSocket?.invoke(sock) ?: true
        }

        val actualWorkers = minOf(workerCount, candidates.size)
        val doneCount = java.util.concurrent.atomic.AtomicInteger(0)
        val workers = (0 until actualWorkers).map {
            launch {
                for (server in queue) {
                    if (winnerFound.get()) break
                    val (entity, result) = try {
                        verifyWithOutcome(
                            server = server,
                            timeoutMs = timeoutMs,
                            protectSocket = trackingProtector,
                            persistFailures = false
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null to ProxyProbeResult.ProxyUnreachable(e.javaClass.simpleName)
                    }
                    val finished = doneCount.incrementAndGet()
                    stats.incTested()
                    if (entity != null) {
                        val exactMatch = preferredCountryCode == null ||
                            entity.countryCode.equals(preferredCountryCode, ignoreCase = true)
                        if (exactMatch) {
                            resultChannel.trySend(entity)
                            if (entity.pingMs <= 1200) {
                                winnerFound.set(true)
                                break
                            }
                        } else {
                            stats.recordTargetFailed("wrong country (${entity.countryCode})")
                        }
                    } else {
                        when (result) {
                            is ProxyProbeResult.ProxyUnreachable -> stats.recordUnreachable(result.reason)
                            is ProxyProbeResult.TunnelTargetFailed -> stats.recordTargetFailed(result.reason)
                            is ProxyProbeResult.Success -> Unit
                        }
                    }
                    if (finished % 6 == 0 && !winnerFound.get()) {
                        onProgress?.invoke("Testing relays ($finished/${candidates.size})…")
                    }
                }
            }
        }

        launch {
            workers.forEach { it.join() }
            resultChannel.close()
        }

        var best: VpnServerEntity? = null
        try {
            val first = resultChannel.receiveCatching().getOrNull() ?: return@coroutineScope null
            best = first
            if (first.pingMs <= 1200) {
                winnerFound.set(true)
                return@coroutineScope first
            }
            val faster = withTimeoutOrNull(350L) {
                var candidate = first
                while (true) {
                    val next = resultChannel.receiveCatching().getOrNull() ?: break
                    if (next.pingMs < candidate.pingMs) {
                        candidate = next
                    }
                    if (candidate.pingMs <= 1000) break
                }
                candidate
            }
            winnerFound.set(true)
            faster ?: best
        } finally {
            winnerFound.set(true)
            workers.forEach { it.cancel() }
            probeSockets.forEach { sock -> runCatching { sock.close() } }
        }
    }

    private fun interleaveBySource(list: List<VpnServerEntity>): List<VpnServerEntity> {
        val customs = list.filter { it.isCustom }
        val recentlyVerified = list.filter {
            !it.isCustom && it.isVerified && (System.currentTimeMillis() - it.lastCheckedMs) < 5 * 60_000L
        }.sortedBy { if (it.pingMs > 0) it.pingMs else 99999 }
        val usedIds = HashSet<String>().apply {
            customs.forEach { add(it.id) }
            recentlyVerified.forEach { add(it.id) }
        }
        val remainingGroups = list
            .filter { it.id !in usedIds }
            .groupBy { it.source }
            .values
            .map { group ->
                group.sortedWith(
                    compareByDescending<VpnServerEntity> { it.protocolEnum == ProxyProtocol.SOCKS5 }
                        .thenBy { if (it.pingMs > 0) it.pingMs else 99999 }
                )
            }
        val result = ArrayList<VpnServerEntity>(list.size)
        result.addAll(customs)
        result.addAll(recentlyVerified)
        val maxLen = remainingGroups.maxOfOrNull { it.size } ?: 0
        for (i in 0 until maxLen) {
            for (group in remainingGroups) {
                if (i < group.size) result.add(group[i])
            }
        }
        return result
    }

    suspend fun findBestVerifiedServerForCountry(
        countryCode: String,
        protocolPreference: ProtocolPreference,
        boostMode: Boolean = false,
        protectSocket: ((Socket) -> Boolean)? = null,
        onProgress: ((String) -> Unit)? = null,
        onDiagnostic: ((String) -> Unit)? = null,
        sharedStats: BatchStats = BatchStats()
    ): VpnServerEntity? = withContext(Dispatchers.IO) {
        val cc = countryCode.trim().uppercase()
        val countryName = VpnCountryCatalog.findByCode(cc)?.name ?: cc
        var candidates = dao.getAllServersOnce()
            .filter { it.countryCode.equals(cc, ignoreCase = true) }
            .filterByProtocol(protocolPreference)

        var refreshed = false
        if (candidates.size < 8) {
            onProgress?.invoke("Fetching live $countryName nodes…")
            fetchAndProbeCountry(cc, protectSocket = protectSocket, skipPrePing = true)
            refreshed = true
            candidates = dao.getAllServersOnce()
                .filter { it.countryCode.equals(cc, ignoreCase = true) }
                .filterByProtocol(protocolPreference)
        }

        if (candidates.isEmpty()) {
            candidates = dao.getAllServersOnce().filter { it.countryCode.equals(cc, ignoreCase = true) }
        }
        onDiagnostic?.invoke("$countryName pool: ${candidates.size} nodes")

        val prioritized = interleaveBySource(candidates)
        onProgress?.invoke("Testing ${prioritized.size} $countryName relays…")
        raceCandidatesSlidingWindow(
            candidates = prioritized,
            preferredCountryCode = cc,
            timeoutMs = 2600,
            workerCount = 16,
            protectSocket = socketProtector,
            stats = sharedStats,
            onProgress = onProgress
        )?.let { return@withContext it }

        if (!refreshed) {
            onProgress?.invoke("Refreshing $countryName list…")
            val fresh = fetchAndProbeCountry(cc, protectSocket = protectSocket, skipPrePing = true)
            if (fresh.isNotEmpty()) {
                val freshFiltered = interleaveBySource(
                    fresh.filterByProtocol(protocolPreference).ifEmpty { fresh }.toList()
                )
                onDiagnostic?.invoke("Refreshed $countryName pool: ${fresh.size} nodes")
                raceCandidatesSlidingWindow(
                    candidates = freshFiltered,
                    preferredCountryCode = cc,
                    timeoutMs = 2600,
                    workerCount = 16,
                    protectSocket = socketProtector,
                    stats = sharedStats,
                    onProgress = onProgress
                )?.let { return@withContext it }
            }
        }

        onDiagnostic?.invoke(formatFailureDiagnostic(sharedStats, candidates.size))
        null
    }

    suspend fun findBestVerifiedServer(
        protocolPreference: ProtocolPreference,
        boostMode: Boolean = false,
        protectSocket: ((Socket) -> Boolean)? = null,
        onProgress: ((String) -> Unit)? = null,
        onDiagnostic: ((String) -> Unit)? = null,
        sharedStats: BatchStats = BatchStats()
    ): VpnServerEntity? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        var all = dao.getAllServersOnce()
        val hasFreshCustomOrVerified = all.any {
            it.isCustom || (it.isVerified && (now - it.lastCheckedMs) < 3 * 60_000L)
        }
        val poolStale = lastPoolRefreshMs == 0L || (now - lastPoolRefreshMs) > 4 * 60_000L
        var refreshed = false

        if (all.isEmpty() || (poolStale && !hasFreshCustomOrVerified)) {
            onProgress?.invoke("Syncing live relays…")
            val res = refreshLiveServers(protectSocket = protectSocket, skipPrePing = true)
            refreshed = true
            all = dao.getAllServersOnce()
            if (lastSourceSummary.isNotBlank()) {
                onDiagnostic?.invoke("Sources: $lastSourceSummary (${if (res.isSuccess) "ok" else "err"})")
            }
        }
        if (all.isEmpty()) {
            onDiagnostic?.invoke("Directory unreachable (0 nodes loaded · $lastSourceSummary)")
            return@withContext null
        }
        onDiagnostic?.invoke("Loaded pool: ${all.size} nodes")

        suspend fun runPool(pool: List<VpnServerEntity>, maxNodes: Int): VpnServerEntity? {
            val filtered = pool.filterByProtocol(protocolPreference).ifEmpty { pool }.toList()
            val prioritized = interleaveBySource(filtered)

            val customs = prioritized.filter { it.isCustom }
            if (customs.isNotEmpty()) {
                onProgress?.invoke("Testing saved proxy…")
                for (custom in customs) {
                    val res = verifyAndUpdateServer(custom, timeoutMs = 4000, protectSocket = protectSocket)
                    if (res != null) return res
                }
            }

            val publicNodes = prioritized.filter { !it.isCustom }
            onProgress?.invoke("Racing ${publicNodes.size} live relays…")
            return raceCandidatesSlidingWindow(
                candidates = publicNodes,
                preferredCountryCode = null,
                timeoutMs = 2600,
                workerCount = 18,
                protectSocket = protectSocket,
                stats = sharedStats,
                onProgress = onProgress
            )
        }

        runPool(all, all.size)?.let { return@withContext it }

        if (!refreshed) {
            onProgress?.invoke("Refreshing relay directory…")
            val res = refreshLiveServers(protectSocket = protectSocket, skipPrePing = true)
            val freshAll = dao.getAllServersOnce()
            onDiagnostic?.invoke("Refreshed pool: ${freshAll.size} nodes · $lastSourceSummary (${if (res.isSuccess) "ok" else "err"})")
            if (freshAll.isNotEmpty()) {
                runPool(freshAll, freshAll.size)?.let { return@withContext it }
            }
        }

        onDiagnostic?.invoke(formatFailureDiagnostic(sharedStats, all.size))
        null
    }

    fun formatFailureDiagnostic(stats: BatchStats, poolSize: Int): String = when {
        poolSize == 0 -> "Directory unreachable (0 nodes loaded)"
        stats.tested == 0 -> "Loaded $poolSize nodes, none eligible to probe"
        stats.targetFailed > 0 -> "TCP/handshake ok on ${stats.targetFailed}/${stats.tested}, exit check failed (${stats.targetSampleError.ifBlank { "blocked" }})"
        else -> "0/${stats.tested} reachable on TCP (${stats.unreachableSampleError.ifBlank { "timeout/firewall" }})"
    }

    private fun List<VpnServerEntity>.filterByProtocol(pref: ProtocolPreference): List<VpnServerEntity> =
        filter {
            when (pref) {
                ProtocolPreference.AUTO -> true
                ProtocolPreference.SOCKS5 -> it.protocolEnum == ProxyProtocol.SOCKS5
                ProtocolPreference.HTTP_CONNECT -> it.protocolEnum == ProxyProtocol.HTTP_CONNECT
            }
        }

    private fun preferredProtocol(pref: ProtocolPreference): ProxyProtocol? = when (pref) {
        ProtocolPreference.AUTO -> null
        ProtocolPreference.SOCKS5 -> ProxyProtocol.SOCKS5
        ProtocolPreference.HTTP_CONNECT -> ProxyProtocol.HTTP_CONNECT
    }

    suspend fun getStandbyRelays(
        countryCode: String,
        protocolPreference: ProtocolPreference,
        preferProtocol: ProtocolPreference,
        excludeIds: Collection<String> = emptyList(),
        limit: Int = 6,
        maxAgeMs: Long = 5 * 60_000L
    ): List<VpnServerEntity> = withContext(Dispatchers.IO) {
        val cc = countryCode.trim().uppercase()
        if (cc.isBlank() || cc == "XX") return@withContext emptyList()
        val now = System.currentTimeMillis()
        val excluded = excludeIds.toHashSet()
        dao.getAllServersOnce()
            .filter { !it.isCustom }
            .filter { it.id !in excluded }
            .filter { it.countryCode.equals(cc, ignoreCase = true) }
            .filter { it.isVerified }
            .filter { it.lastExitIp.isNullOrBlank().not() }
            .filter { it.pingMs >= -1 && it.pingMs <= 5000 }
            .filter { now - it.lastCheckedMs <= maxAgeMs }
            .filterByProtocol(protocolPreference)
            .sortedWith(
                compareBy<VpnServerEntity> {
                    preferredProtocol(preferProtocol) != null && it.protocolEnum != preferredProtocol(preferProtocol)!!
                }
                    .thenBy { if (it.pingMs > 0) it.pingMs else Int.MAX_VALUE }
                    .thenByDescending { it.lastCheckedMs }
            )
            .take(limit)
    }

    suspend fun markServerUnverified(serverId: String) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        dao.updateServerProbeResult(
            id = serverId,
            pingMs = -1,
            verified = false,
            checkedAt = now,
            exitIp = null,
            countryCode = "",
            countryName = "",
            city = ""
        )
    }

    suspend fun recordRelayHealth(server: VpnServerEntity) = withContext(Dispatchers.IO) {
        dao.upsertServer(
            server.copy(isVerified = true, lastCheckedMs = System.currentTimeMillis())
        )
    }

    suspend fun discoverStandbyRelays(
        countryCode: String,
        protocolPreference: ProtocolPreference,
        preferProtocol: ProtocolPreference,
        excludeIds: Collection<String> = emptyList(),
        needed: Int = 4,
        budgetMs: Long = 20_000L,
        protectSocket: ((Socket) -> Boolean)? = null,
        onDiagnostic: ((String) -> Unit)? = null
    ): List<VpnServerEntity> = withContext(Dispatchers.IO) {
        val cc = countryCode.trim().uppercase()
        if (cc.isBlank() || cc == "XX") return@withContext emptyList()
        val now = System.currentTimeMillis()
        val excluded = excludeIds.toHashSet()
        val verified = mutableListOf<VpnServerEntity>()

        val cached = dao.getAllServersOnce()
            .filter { !it.isCustom }
            .filter { it.id !in excluded }
            .filter { it.countryCode.equals(cc, ignoreCase = true) }
            .filter { it.isVerified }
            .filter { it.lastExitIp.isNullOrBlank().not() }
            .filter { now - it.lastCheckedMs <= 10 * 60_000L }
            .filterByProtocol(protocolPreference)
        verified += cached

        val fetched = LiveServerFetcher.fetchLiveServersForCountry(cc, protectSocket = protectSocket)
            .filter { it.countryCode.equals(cc, ignoreCase = true) }
            .filter { !it.isCustom }
            .filter { it.id !in excluded }
            .filter { it.id !in verified.map { it.id }.toSet() }
            .filter { it.host.isNotBlank() && it.port in 1..65535 }
            .filterByProtocol(protocolPreference)
            .distinctBy { it.id }

        val toVerify = fetched.take(needed * 8)
        val checked = java.util.concurrent.atomic.AtomicInteger(0)
        withTimeoutOrNull(budgetMs) {
            coroutineScope {
                val queue = Channel<VpnServerEntity>(capacity = Channel.UNLIMITED)
                toVerify.forEach { queue.trySend(it) }
                queue.close()
                val workerCount = minOf(16, toVerify.size)
                val workers = (0 until workerCount).map {
                    launch {
                        for (server in queue) {
                            if (verified.size >= needed * 2) return@launch
                            val (entity, _) = try {
                                verifyWithOutcome(
                                    server = server,
                                    timeoutMs = 2400,
                                    protectSocket = protectSocket,
                                    persistFailures = false
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null to null
                            }
                            if (entity != null) verified.add(entity)
                            val c = checked.incrementAndGet()
                            if (c % 5 == 0) {
                                onDiagnostic?.invoke("Standby discovery $c/${toVerify.size}…")
                            }
                        }
                    }
                }
                workers.forEach { it.join() }
            }
        }
        return@withContext verified
            .distinctBy { it.id }
            .sortedWith(
                compareBy<VpnServerEntity> { if (it.pingMs > 0) it.pingMs else Int.MAX_VALUE }
                    .thenByDescending { it.lastCheckedMs }
            )
            .take(needed)
    }

    suspend fun scanFastVerifiedServers(
        protocolPreference: ProtocolPreference = ProtocolPreference.AUTO,
        maxCandidates: Int = 72,
        targetVerifiedCount: Int = 10,
        protectSocket: ((Socket) -> Boolean)? = null,
        onProgress: ((String) -> Unit)? = null
    ): Int = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        var all = dao.getAllServersOnce()
        if (all.isEmpty() || (now - lastPoolRefreshMs) > 4 * 60_000L) {
            onProgress?.invoke("Refreshing live relay pool…")
            refreshLiveServers(protectSocket = protectSocket, skipPrePing = true)
            all = dao.getAllServersOnce()
        }
        if (all.isEmpty()) return@withContext 0

        val filtered = all.filterByProtocol(protocolPreference).ifEmpty { all }.toList()
        val candidates = interleaveBySource(filtered).filter { !it.isCustom }.take(maxCandidates)
        if (candidates.isEmpty()) return@withContext 0

        val queue = Channel<VpnServerEntity>(capacity = Channel.UNLIMITED)
        candidates.forEach { queue.trySend(it) }
        queue.close()

        val foundCount = java.util.concurrent.atomic.AtomicInteger(0)
        val doneCount = java.util.concurrent.atomic.AtomicInteger(0)
        val workerCount = minOf(18, candidates.size)

        coroutineScope {
            val workers = (0 until workerCount).map {
                launch {
                    for (server in queue) {
                        if (foundCount.get() >= targetVerifiedCount) return@launch
                        val (entity, _) = try {
                            verifyWithOutcome(
                                server = server,
                                timeoutMs = 2600,
                                protectSocket = protectSocket,
                                persistFailures = false
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null to ProxyProbeResult.ProxyUnreachable("err")
                        }
                        val done = doneCount.incrementAndGet()
                        if (entity != null) {
                            val found = foundCount.incrementAndGet()
                            onProgress?.invoke("Found $found fast relays ($done/${candidates.size})…")
                        } else if (done % 8 == 0) {
                            onProgress?.invoke("Scanning $done/${candidates.size}…")
                        }
                    }
                }
            }
            workers.forEach { it.join() }
        }
        foundCount.get()
    }

    private suspend fun verifyWithOutcome(
        server: VpnServerEntity,
        timeoutMs: Int,
        protectSocket: ((Socket) -> Boolean)?,
        persistFailures: Boolean = true
    ): Pair<VpnServerEntity?, ProxyProbeResult> = withContext(Dispatchers.IO) {
        val result = PublicIpService.probeProxyExitIp(
            server = server,
            timeoutMs = timeoutMs,
            protectSocket = protectSocket
        )
        val now = System.currentTimeMillis()
        when (result) {
            is ProxyProbeResult.Success -> {
                val exitInfo = result.info
                val updated = server.copy(
                    protocol = result.effectiveProtocol.name,
                    pingMs = result.latencyMs,
                    isVerified = true,
                    lastCheckedMs = now,
                    lastExitIp = exitInfo.ip,
                    countryCode = exitInfo.countryCode.ifBlank { server.countryCode },
                    countryName = exitInfo.countryName.ifBlank { server.countryName },
                    city = exitInfo.city.ifBlank { server.city }
                )
                dao.upsertServer(updated)
                updated to result
            }
            else -> {
                if (persistFailures || server.isVerified) {
                    dao.updateServerProbeResult(
                        id = server.id,
                        pingMs = -1,
                        verified = false,
                        checkedAt = now,
                        exitIp = null,
                        countryCode = "",
                        countryName = "",
                        city = ""
                    )
                }
                null to result
            }
        }
    }

    suspend fun verifyAndUpdateServer(
        server: VpnServerEntity,
        timeoutMs: Int = 3800,
        protectSocket: ((Socket) -> Boolean)? = null
    ): VpnServerEntity? = verifyWithOutcome(server, timeoutMs, protectSocket, persistFailures = true).first

    suspend fun addCustomServer(server: VpnServerEntity) = withContext(Dispatchers.IO) {
        dao.upsertServer(server)
    }

    suspend fun deleteServer(serverId: String) = withContext(Dispatchers.IO) {
        dao.deleteServerById(serverId)
    }

    suspend fun recordSession(session: VpnSessionEntity) = withContext(Dispatchers.IO) {
        dao.insertSession(session)
    }

    suspend fun clearSessions() = withContext(Dispatchers.IO) {
        dao.clearSessions()
    }

    suspend fun setOnboardingCompleted(completed: Boolean) = settingsStore.setOnboardingCompleted(completed)
    suspend fun setAutoConnect(enabled: Boolean) = settingsStore.setAutoConnect(enabled)
    suspend fun setKillSwitch(enabled: Boolean) = settingsStore.setKillSwitch(enabled)
    suspend fun setProtocolPreference(pref: ProtocolPreference) = settingsStore.setProtocolPreference(pref)
    suspend fun setAppearanceMode(mode: AppearanceMode) = settingsStore.setAppearanceMode(mode)
    suspend fun setNotificationsEnabled(enabled: Boolean) = settingsStore.setNotificationsEnabled(enabled)
    suspend fun setSelectedServer(serverId: String?, autoLocation: Boolean) =
        settingsStore.setSelectedServer(serverId, autoLocation)
    suspend fun setSelectedCountry(countryCode: String?) = settingsStore.setSelectedCountry(countryCode)
    suspend fun setBoostExpiresAt(epochMs: Long) = settingsStore.setBoostExpiresAt(epochMs)
    suspend fun toggleExcludedPackage(packageName: String) = settingsStore.toggleExcludedPackage(packageName)

    suspend fun saveConnectedState(
        serverId: String?,
        countryCode: String?,
        exitIp: String?,
        connectedSinceMs: Long
    ) = settingsStore.saveConnectedState(serverId, countryCode, exitIp, connectedSinceMs)

    suspend fun clearConnectedState() = settingsStore.clearConnectedState()

    suspend fun getConnectedStateOnce(): SettingsDataStore.ConnectedState? =
        settingsStore.getConnectedStateOnce()
}