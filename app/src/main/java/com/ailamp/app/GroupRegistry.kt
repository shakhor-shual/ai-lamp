package com.ailamp.app

import android.os.SystemClock
import android.util.Log
import com.chaquo.python.Python
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

internal class GroupRegistry(private val app: AiLampApplication) {
    data class Member(
        val device: RemoteAgentClient.Device,
        val agents: List<RemoteAgentClient.Agent>,
        val reachable: Boolean,
        val archivePort: Int = 0,
        val lastSeen: Long = SystemClock.elapsedRealtime(),
        val rosterKnown: Boolean = true,
    )

    private val discovery = RemoteDiscovery()
    private val client = RemoteAgentClient(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshLock = Mutex()
    private val mutableMembers = MutableStateFlow(emptyList<Member>())
    val members = mutableMembers.asStateFlow()
    private val mutableExclusions = MutableSharedFlow<Set<String>>(extraBufferCapacity = 8)
    val exclusions = mutableExclusions.asSharedFlow()
    @Volatile private var networkScopes = emptyList<RemoteDiscovery.Scope>()
    private var announcementJob: Job? = null
    @Volatile private var membershipEpoch = 0
    @Volatile private var lastRefresh = -10_000L

    @Synchronized
    fun networkChanged(scopes: List<RemoteDiscovery.Scope>) {
        if (scopes == networkScopes) return
        networkScopes = scopes
        lastRefresh = -10_000L
        mutableMembers.value = emptyList()
        announce()
    }

    @Synchronized
    fun announce() {
        announcementJob?.cancel()
        announcementJob = scope.launch {
            delay(350)
            try {
                refresh(announce = true)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("AI-Lamp", "Group update failed", error)
            }
        }
    }

    suspend fun find(): List<RemoteDiscovery.Found> {
        val scopes = app.lanWebAccess.discoveryNetworks()
        val ownId = LanAgentTransfer.id()
        return discovery.find(scopes).filter { it.device.id != ownId }
    }

    fun admit(device: RemoteAgentClient.Device, key: String?) {
        checkNotNull(key)
        app.remoteAgentManagement.initialize()
        membershipModule().callAttr("local_admit", device.id, key, device.name)
        announce()
    }

    suspend fun exclude(id: String) = withContext(Dispatchers.IO) {
        app.remoteAgentManagement.initialize()
        membershipModule().callAttr("local_revoke", id)
        discard(setOf(id))
        announce()
    }

    fun leave(issuer: String) {
        app.remoteAgentManagement.initialize()
        // The signed response is acted on only when its issuer was an admitted member.
        if (issuer !in allowed()) return
        membershipModule().callAttr("local_leave", issuer)
        discard(client.devices().mapTo(mutableSetOf()) { it.id })
    }

    fun membershipRemoved(payload: String) {
        val removed = JSONArray(payload)
        val ids = (0 until removed.length()).mapTo(mutableSetOf()) { removed.getString(it) }
        if (LanAgentTransfer.id() in ids) ids.addAll(client.devices().map { it.id })
        discard(ids)
    }

    private fun discard(ids: Set<String>) {
        if (ids.isEmpty()) return
        synchronized(this) { membershipEpoch++ }
        client.devices().filter { it.id in ids }.forEach(client::forget)
        mutableMembers.update { rows -> rows.filterNot { it.device.id in ids } }
        mutableExclusions.tryEmit(ids)
        scope.launch {
            try {
                app.wireGuard.revokeDevices(ids)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("AI-Lamp", "Could not revoke WireGuard access", error)
            }
        }
    }

    private fun membershipModule() = Python.getInstance().getModule("remote_management")

    private fun exchangeMembership(session: RemoteAgentClient.Session) {
        try {
            val local = JSONObject(membershipModule().callAttr("local_membership").toString())
            val incoming = session.membership(local)
            if (incoming.optString("group") != local.getString("group")) return
            membershipModule().callAttr("local_merge_membership", incoming.getJSONArray("events").toString())
        } catch (_: RemoteAgentClient.ApiError) {
            // Previous releases do not support membership exchange.
        }
    }

    suspend fun registeredNames(): Map<String, String> = withContext(Dispatchers.IO) { allowed() }

    fun receive(deviceId: String, name: String, address: String, payload: String) {
        val origin = RemoteAgentClient.parseAddress(address) ?: return
        if (client.wasForgotten(deviceId) || !app.lanWebAccess.discoveryNetworks().any { it.contains(origin.host) }) return
        val body = JSONObject(payload)
        val device = RemoteAgentClient.Device(deviceId, name, origin)
        val agents = RemoteAgentClient.parseAgents(body.getJSONArray("agents"))
        publish(Member(device, agents, true, body.getInt("archive_port")))
    }

    suspend fun refresh(
        discovered: List<RemoteDiscovery.Found>? = null,
        announce: Boolean = false,
        force: Boolean = false,
    ): List<Member> = withContext(Dispatchers.IO) {
        refreshLock.withLock {
            val scopes = app.lanWebAccess.discoveryNetworks()
            if (scopes.isEmpty()) {
                mutableMembers.value = emptyList()
                return@withLock emptyList()
            }
            if (!force && !announce && discovered == null && networkScopes == scopes &&
                SystemClock.elapsedRealtime() - lastRefresh < 1500) return@withLock members.value
            val epoch = membershipEpoch
            val before = members.value.associateBy { it.device.id }
            val ownId = LanAgentTransfer.id()
            val linked = client.devices().filter { it.id != ownId }
            val admitted = allowed()
            val names = (linked.associate { it.id to it.name } + admitted).filterKeys { it != ownId }.toMutableMap()
            val missing = names.keys.filter { it in admitted || !client.wasForgotten(it) }.toMutableSet()
            val payload = if (announce || app.lanWebAccess.status.value.url != null) announcement() else null
            val current = linked.associate { device ->
                val recent = before[device.id]?.takeIf {
                    it.reachable && it.device.origin == device.origin &&
                        scopes.any { scope -> scope.contains(device.origin.host) } &&
                        SystemClock.elapsedRealtime() - it.lastSeen < 12_000
                }
                device.id to (recent ?: offline(device))
            }.toMutableMap()
            val deadline = SystemClock.elapsedRealtime() + 60_000

            suspend fun query(device: RemoteAgentClient.Device): Member? {
                val route = scopes.firstOrNull { it.contains(device.origin.host) } ?: return null
                val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).apply { if (!route.isVpn) socketFactory(route.network.socketFactory) }
                    .followRedirects(false).retryOnConnectionFailure(false)
                    .connectTimeout(if (route.isVpn) 6 else 1, TimeUnit.SECONDS)
                    .callTimeout(if (route.isVpn) 15 else 3, TimeUnit.SECONDS).build()
                val peer = RemoteAgentClient(app, http)
                val outbound = payload.takeIf {
                    val localHost = app.lanWebAccess.status.value.url?.let(RemoteAgentClient::parseAddress)?.host
                    localHost != null && route.contains(localHost)
                }
                return try {
                    val session = peer.connect(device, verifyServer = true, exchangeFamily = false)
                    try {
                        val agents = try {
                            if (outbound == null) session.agents() else try {
                                session.presence(outbound)
                            } catch (_: java.io.IOException) {
                                session.agents()
                            }
                        } catch (error: java.io.IOException) {
                            if (error is RemoteAgentClient.ApiError && error.status in setOf(401, 403)) throw error
                            Log.d("AI-Lamp", "Device reachable but assistant roster unavailable", error)
                            return Member(device, emptyList(), true, rosterKnown = false)
                        }
                        try {
                            if (device.id in allowed()) exchangeMembership(session)
                        } catch (error: java.io.IOException) {
                            Log.d("AI-Lamp", "Could not refresh group membership", error)
                        }
                        if (client.wasForgotten(device.id)) {
                            if (device.id !in allowed()) return null
                            client.clearForgotten(device.id)
                        }
                        Member(device, agents, true, session.archivePort)
                    } finally {
                        runCatching { session.close() }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: RemoteAgentClient.IdentityChanged) {
                    offline(device)
                } catch (_: RemoteAgentClient.GroupExcluded) {
                    offline(device)
                } catch (error: RemoteAgentClient.ApiError) {
                    if (error.status in setOf(401, 403)) offline(device) else null
                } catch (error: Exception) {
                    Log.d("AI-Lamp", "Group connection failed via ${if (route.isVpn) "VPN" else "LAN"}: ${error.javaClass.simpleName}")
                    null
                } finally {
                    http.connectionPool.evictAll()
                }
            }

            val known = coroutineScope { linked.map { device -> async { query(device) } }.awaitAll() }
            for (member in known.filterNotNull()) {
                current[member.device.id] = member
                if (!member.reachable) continue
                missing.remove(member.device.id)
                if (scopes == app.lanWebAccess.discoveryNetworks()) publish(member)
            }
            for ((id, name) in allowed()) {
                if (id != ownId && id !in names) {
                    names[id] = name
                    missing.add(id)
                }
            }
            suspend fun exchange(found: RemoteDiscovery.Found) {
                if (found.device.id !in missing || SystemClock.elapsedRealtime() > deadline ||
                    scopes != app.lanWebAccess.discoveryNetworks()) return
                val device = found.device.copy(name = names.getValue(found.device.id))
                val member = query(device) ?: return
                if (!member.reachable) return
                missing.remove(device.id)
                current[device.id] = member
                publish(member)
            }
            if (missing.isNotEmpty()) {
                if (discovered != null) discovered.forEach { exchange(it) }
                else discovery.find(scopes) { exchange(it) }
            }
            if (scopes != app.lanWebAccess.discoveryNetworks() || epoch != membershipEpoch)
                return@withLock members.value
            lastRefresh = SystemClock.elapsedRealtime()
            mutableMembers.update { latest ->
                val concurrentUpdates = latest.filter { member ->
                    member.reachable && current[member.device.id]?.reachable != true &&
                        member !== before[member.device.id]
                }
                (current.values.associateBy { it.device.id } + concurrentUpdates.associateBy { it.device.id }).values.toList()
            }
            members.value
        }
    }

    private fun publish(member: Member) {
        if (client.wasForgotten(member.device.id)) return
        client.save(member.device)
        if (member.rosterKnown) client.saveAgents(member.device, member.agents)
        mutableMembers.update { rows -> rows.filterNot { it.device.id == member.device.id } + member }
    }

    private fun offline(device: RemoteAgentClient.Device) = Member(device, client.cachedAgents(device), false)

    private fun allowed(): Map<String, String> = runCatching {
        if (!Python.isStarted()) return@runCatching emptyMap()
        val rows = JSONArray(Python.getInstance().getModule("remote_management")
            .callAttr("local_devices").toString())
        (0 until rows.length()).associate { index ->
            rows.getJSONObject(index).let { it.getString("id") to it.getString("name") }
        }
    }.getOrDefault(emptyMap())

    private fun announcement(): JSONObject? = runCatching {
        if (!Python.isStarted()) return@runCatching null
        val profiles = Python.getInstance().getModule("start_gateway")
            .callAttr("list_agent_profiles", app.filesDir.absolutePath).toString()
        JSONObject().put("agents", JSONArray(profiles)).put("archive_port", app.remoteAgentManagement.archivePort())
    }.getOrNull()
}
