package com.ailamp.app

import android.util.AtomicFile
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Network
import android.os.SystemClock
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.config.InetEndpoint
import com.wireguard.config.InetAddresses
import com.wireguard.config.Peer
import com.wireguard.crypto.Key
import com.wireguard.crypto.KeyPair
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.Inet6Address

internal class AgentWireGuard(private val app: AiLampApplication) {
    enum class Mode { CONNECT, LISTEN }

    data class Device(val name: String, val octet: Int, val privateKey: String,
                      val deviceId: String = "", val peerKey: String = "") {
        val publicKey: String get() = peerKey.ifBlank { KeyPair(Key.fromBase64(privateKey)).publicKey.toBase64() }
    }

    data class ListenerProfile(
        val privateKey: String,
        val port: Int = 51820,
        val endpoint: String = "",
        val devices: List<Device> = emptyList(),
    ) {
        fun withPeer(id: String, name: String, key: String): ListenerProfile {
            Key.fromBase64(key)
            require(devices.none { it.deviceId != id && it.publicKey == key })
            val current = devices.firstOrNull { it.deviceId == id }
            val used = devices.mapTo(mutableSetOf(), Device::octet)
            val peer = Device(name, current?.octet ?: (2..254).first { it !in used }, "", id, key)
            return copy(devices = devices.filterNot { it.deviceId == id } + peer)
        }

        fun serverConfig(): Config = Config.parse(buildString {
            appendLine("[Interface]")
            appendLine("PrivateKey = $privateKey")
            appendLine("Address = $SERVER_IP/$SUBNET_PREFIX")
            appendLine("ListenPort = $port")
            for (device in devices) {
                appendLine()
                appendLine("[Peer]")
                appendLine("PublicKey = ${device.publicKey}")
                appendLine("AllowedIPs = $SUBNET.${device.octet}/32")
            }
        }.byteInputStream())

        fun deviceConfig(device: Device): String {
            val normalizedEndpoint = InetEndpoint.parse(endpoint.trim())
            val serverPublicKey = KeyPair(Key.fromBase64(privateKey)).publicKey.toBase64()
            return """
                [Interface]
                PrivateKey = ${device.privateKey}
                Address = $SUBNET.${device.octet}/32

                [Peer]
                PublicKey = $serverPublicKey
                AllowedIPs = $SERVER_IP/32
                Endpoint = $normalizedEndpoint
                PersistentKeepalive = 25
            """.trimIndent() + "\n"
        }
    }

    private val listenerFile = AtomicFile(File(app.noBackupFilesDir, "wireguard-listener.json"))
    private val clientFile = AtomicFile(File(app.noBackupFilesDir, "wireguard-client.conf"))
    private val managedClients = File(app.noBackupFilesDir, "wireguard-clients")
    private val backend by lazy { GoBackend(app) }
    private val lock = Mutex()
    private val mutableMode = MutableStateFlow<Mode?>(null)
    val activeMode = mutableMode.asStateFlow()
    val ddns = WireGuardDdns(app, this)
    private val mutableHandshake = MutableStateFlow(false)
    val handshake = mutableHandshake.asStateFlow()
    private val mutableError = MutableStateFlow<String?>(null)
    val error = mutableError.asStateFlow()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var handshakeMonitor: Job? = null
    private var endpointMonitor: Job? = null
    private val mutableClientRevision = MutableStateFlow(0)
    val clientRevision = mutableClientRevision.asStateFlow()

    @Volatile private var startingMode = Mode.CONNECT
    @Volatile private var tunnelAddress: String? = null

    private val tunnel: Tunnel = object : Tunnel {
        override fun getName() = "AI-Lamp"
        override fun onStateChange(newState: Tunnel.State) {
            val connected = newState == Tunnel.State.UP
            mutableMode.value = startingMode.takeIf { connected }
            app.lanWebAccess.setWireGuardAccess(tunnelAddress.takeIf { connected },
                startingMode == Mode.LISTEN)
            handshakeMonitor?.cancel()
            mutableHandshake.value = false
            val currentTunnel = this
            handshakeMonitor = if (connected) scope.launch {
                while (isActive) {
                    val ready = lock.withLock {
                        if (mutableMode.value == null) false else runCatching {
                            val stats = backend.getStatistics(currentTunnel)
                            val now = System.currentTimeMillis()
                            stats.peers().any { key ->
                                val latest = stats.peer(key)?.latestHandshakeEpochMillis() ?: 0L
                                latest > 0 && now - latest in 0..180_000
                            }
                        }.getOrDefault(false)
                    }
                    mutableHandshake.value = ready
                    delay(2_000)
                }
            } else null
        }
    }

    fun readClient(): Config? = if (clientFile.baseFile.exists()) parse(String(clientFile.readFully(), Charsets.UTF_8)) else null

    fun saveClient(config: Config) {
        write(clientFile, config.toWgQuickString())
    }

    data class ClientProfile(val id: String, val name: String, val endpoint: String, val config: Config)

    private fun peerFile(id: String): AtomicFile {
        require(id.matches(Regex("[a-f0-9]{64}")))
        managedClients.mkdirs()
        return AtomicFile(File(managedClients, "$id.json"))
    }

    @Synchronized
    fun managedPeer(id: String, action: String, payload: JSONObject): JSONObject {
        val file = peerFile(id)
        val record = if (file.baseFile.exists()) JSONObject(String(file.readFully(), Charsets.UTF_8))
            else JSONObject()
        val key = record.optString("privateKey").takeIf { it.isNotEmpty() }?.let { KeyPair(Key.fromBase64(it)) }
            ?: KeyPair()
        if (action == "key") {
            record.put("privateKey", key.privateKey.toBase64())
            write(file, record.toString())
            return JSONObject().put("public_key", key.publicKey.toBase64())
        }
        require(record.has("privateKey") && payload.getString("client_key") == key.publicKey.toBase64())
        val ip = payload.getInt("octet").also { require(it in 2..254) }
        val serverKey = Key.fromBase64(payload.getString("public_key")).toBase64()
        val endpoint = InetEndpoint.parse(payload.getString("endpoint")).toString()
        val name = payload.getString("name").trim().also { require(it.isNotBlank() && it.length <= 120) }
        val config = parse("""
            [Interface]
            PrivateKey = ${key.privateKey.toBase64()}
            Address = $SUBNET.$ip/32

            [Peer]
            PublicKey = $serverKey
            AllowedIPs = $SERVER_IP/32
            Endpoint = $endpoint
            PersistentKeepalive = 25
        """.trimIndent())
        record.put("name", name).put("endpoint", endpoint).put("config", config.toWgQuickString())
        write(file, record.toString())
        mutableClientRevision.value++
        return JSONObject().put("saved", true)
    }

    @Synchronized
    fun clientProfiles(): List<ClientProfile> = managedClients.listFiles().orEmpty().filter {
        it.name.matches(Regex("[a-f0-9]{64}\\.json"))
    }.mapNotNull { file ->
        runCatching {
            val record = JSONObject(String(AtomicFile(file).readFully(), Charsets.UTF_8))
            if (!record.has("config")) null else ClientProfile(file.nameWithoutExtension,
                record.optString("label").ifBlank { record.getString("name") },
                record.getString("endpoint"), parse(record.getString("config")))
        }.getOrNull()
    }.sortedBy { it.name.lowercase() }

    @Synchronized
    fun renameClient(id: String, label: String) {
        val file = peerFile(id)
        val record = JSONObject(String(file.readFully(), Charsets.UTF_8))
        write(file, record.put("label", label).toString())
        mutableClientRevision.value++
    }

    @Synchronized
    fun removeClient(id: String) {
        peerFile(id).delete()
        mutableClientRevision.value++
    }

    @Synchronized
    fun readListener(): ListenerProfile {
        if (!hasListener()) return ListenerProfile(KeyPair().privateKey.toBase64())
        val data = JSONObject(String(listenerFile.readFully(), Charsets.UTF_8))
        val devices = data.getJSONArray("devices")
        return ListenerProfile(
            data.getString("privateKey"), data.getInt("port"), data.getString("endpoint"),
            List(devices.length()) {
                val item = devices.getJSONObject(it)
                Device(item.getString("name"), item.getInt("octet"), item.optString("privateKey"),
                    item.optString("deviceId"), item.optString("peerKey"))
            },
        )
    }

    fun hasListener(): Boolean = listenerFile.baseFile.exists()

    suspend fun removeListener() = lock.withLock {
        check(activeMode.value != Mode.LISTEN)
        listenerFile.delete()
    }

    data class StartProfile(val mode: Mode, val config: Config)

    fun startProfile(id: String): StartProfile? = when (id) {
        SERVER_PROFILE -> if (hasListener()) readListener().let {
            StartProfile(Mode.LISTEN, it.serverConfig())
        } else null
        "wg:import" -> readClient()?.let { StartProfile(Mode.CONNECT, it) }
        else -> clientProfiles().firstOrNull { "wg:${it.id}" == id }?.let { StartProfile(Mode.CONNECT, it.config) }
    }

    @Synchronized
    fun saveListener(profile: ListenerProfile) {
        val devices = JSONArray()
        for (device in profile.devices) devices.put(JSONObject()
            .put("name", device.name).put("octet", device.octet).put("privateKey", device.privateKey)
            .put("deviceId", device.deviceId).put("peerKey", device.peerKey))
        write(listenerFile, JSONObject().put("privateKey", profile.privateKey)
            .put("port", profile.port).put("endpoint", profile.endpoint)
            .put("devices", devices).toString())
    }

    suspend fun applyListener(profile: ListenerProfile) = withContext(Dispatchers.IO) {
        lock.withLock {
            val previous = readListener()
            val running = activeMode.value == Mode.LISTEN
            saveListener(profile)
            if (running) {
                try {
                    check(backend.setState(tunnel, Tunnel.State.UP, profile.serverConfig()) == Tunnel.State.UP)
                } catch (error: Exception) {
                    saveListener(previous)
                    throw error
                }
            }
        }
    }

    suspend fun revokeDevices(ids: Set<String>) = withContext(Dispatchers.IO) {
        if (!listenerFile.baseFile.exists()) return@withContext
        val profile = readListener()
        val remaining = profile.devices.filterNot { it.deviceId in ids }
        if (remaining.size != profile.devices.size) applyListener(profile.copy(devices = remaining))
    }

    suspend fun start(mode: Mode, config: Config) = withContext(Dispatchers.IO) {
        lock.withLock {
            mutableError.value = null
            check(!AgentVpn.active)
            if (mutableMode.value != null) return@withLock
            startingMode = mode
            tunnelAddress = config.`interface`.addresses.firstNotNullOfOrNull {
                it.address.hostAddress?.takeIf { host -> host.startsWith("$SUBNET.") }
            }
            try {
                val peer = config.peers.singleOrNull()
                val host = peer?.endpoint?.orElse(null)
                val canRetry = mode == Mode.CONNECT && peer != null && host != null &&
                    runCatching { InetAddresses.parse(host.host) }.isFailure
                val network = if (canRetry) upstreamNetwork() else null
                val candidates = if (network != null) resolveEndpoints(network, checkNotNull(host)) else emptyList()
                val first = candidates.firstOrNull()
                val initial = if (first != null) withEndpoint(config, checkNotNull(peer), first) else config
                check(backend.setState(tunnel, Tunnel.State.UP, initial) == Tunnel.State.UP)
                if (canRetry) {
                    endpointMonitor?.cancel()
                    endpointMonitor = scope.launch {
                        recoverEndpoint(config, checkNotNull(peer), checkNotNull(host), network, first)
                    }
                }
            } catch (error: Exception) {
                mutableError.value = error.javaClass.simpleName
                throw error
            }
        }
    }

    private fun upstreamNetwork(): Network? {
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val active = manager.activeNetwork
        return (listOfNotNull(active) + manager.allNetworks).distinct()
            .mapNotNull { network ->
                val caps = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) null else network to caps
            }.maxByOrNull { (network, caps) ->
                when {
                    network == active -> 3
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> 1
                    else -> 0
                }
            }?.first
    }

    private fun resolveEndpoints(network: Network, host: InetEndpoint): List<InetEndpoint> = runCatching {
        val addresses = network.getAllByName(host.host).distinct()
        val preferred = addresses.firstOrNull() is Inet6Address
        val (firstFamily, secondFamily) = addresses.partition { (it is Inet6Address) == preferred }
        buildList {
            repeat(maxOf(firstFamily.size, secondFamily.size)) { index ->
                listOfNotNull(firstFamily.getOrNull(index), secondFamily.getOrNull(index)).forEach { address ->
                    val ip = address.hostAddress
                    add(InetEndpoint.parse(if (address is Inet6Address) "[$ip]:${host.port}" else "$ip:${host.port}"))
                }
            }
        }
    }.getOrDefault(emptyList())

    private fun withEndpoint(config: Config, peer: Peer, endpoint: InetEndpoint): Config {
        val replacement = Peer.Builder().setPublicKey(peer.publicKey)
            .addAllowedIps(peer.allowedIps).setEndpoint(endpoint)
        peer.preSharedKey.ifPresent { replacement.setPreSharedKey(it) }
        // Probe hostname endpoints even if an imported profile omitted a keepalive.
        replacement.setPersistentKeepalive(peer.persistentKeepalive.orElse(25).takeIf { it > 0 } ?: 25)
        return Config.Builder().setInterface(config.`interface`).addPeer(replacement.build()).build()
    }

    private suspend fun recoverEndpoint(
        config: Config, peer: Peer, host: InetEndpoint, initialNetwork: Network?, initialEndpoint: InetEndpoint?,
    ) {
        var network = initialNetwork
        var current = initialEndpoint
        val tried = listOfNotNull(current).toMutableSet()
        var attemptStarted = SystemClock.elapsedRealtime()
        var hadHandshake = false
        while (true) {
            delay(2_000)
            val newNetwork = upstreamNetwork()
            val networkChanged = newNetwork != network
            network = newNetwork
            val state = lock.withLock {
                if (mutableMode.value != Mode.CONNECT) return
                val lastHandshake = runCatching {
                    backend.getStatistics(tunnel).peer(peer.publicKey)?.latestHandshakeEpochMillis()
                }.getOrNull() ?: 0L
                lastHandshake > 0 && System.currentTimeMillis() - lastHandshake in 0..180_000
            }
            if (state && !networkChanged) {
                hadHandshake = true
                continue
            }
            val now = SystemClock.elapsedRealtime()
            if (!networkChanged && !hadHandshake && now - attemptStarted < 12_000) continue
            if (networkChanged || hadHandshake) tried.clear()
            hadHandshake = false
            attemptStarted = now
            val candidates = newNetwork?.let { resolveEndpoints(it, host) }.orEmpty()
            if (candidates.isEmpty() || (state && current in candidates)) continue
            val alternatives = candidates.filter { it != current }
            if (alternatives.isEmpty()) continue
            val fallback = alternatives.firstOrNull { it !in tried } ?: alternatives.first().also { tried.clear() }
            lock.withLock {
                if (mutableMode.value != Mode.CONNECT) return
                try {
                    check(backend.setState(tunnel, Tunnel.State.UP, withEndpoint(config, peer, fallback)) == Tunnel.State.UP)
                    current = fallback
                    tried.add(fallback)
                    mutableError.value = null
                } catch (_: Exception) {
                    tried.add(fallback)
                    if (mutableMode.value == null) mutableError.value = "EndpointUnavailable"
                }
            }
        }
    }

    suspend fun stop() = withContext(Dispatchers.IO) {
        lock.withLock {
            endpointMonitor?.cancel()
            endpointMonitor = null
            backend.setState(tunnel, Tunnel.State.DOWN, null)
        }
    }

    private fun write(file: AtomicFile, data: String) {
        val stream = file.startWrite()
        try {
            stream.write(data.toByteArray(Charsets.UTF_8))
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
    }

    companion object {
        const val SERVER_PROFILE = "wg:server"
        private const val SUBNET = "10.77.31"
        const val SUBNET_PREFIX = 24
        const val SERVER_IP = "$SUBNET.1"
        const val MAX_CONFIG_SIZE = 65_536

        fun parse(source: String): Config {
            require(source.length <= MAX_CONFIG_SIZE)
            return Config.parse(source.trimStart('\uFEFF').byteInputStream()).also {
                require(it.`interface`.addresses.isNotEmpty())
                require(it.peers.isNotEmpty())
            }
        }
    }
}
