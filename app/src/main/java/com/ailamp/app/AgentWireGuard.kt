package com.ailamp.app

import android.util.AtomicFile
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.config.InetEndpoint
import com.wireguard.crypto.Key
import com.wireguard.crypto.KeyPair
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal class AgentWireGuard(private val app: AiLampApplication) {
    enum class Mode { CONNECT, LISTEN }

    data class Device(val name: String, val octet: Int, val privateKey: String) {
        val publicKey: String get() = KeyPair(Key.fromBase64(privateKey)).publicKey.toBase64()
    }

    data class ListenerProfile(
        val privateKey: String,
        val port: Int = 51820,
        val endpoint: String = "",
        val webAccess: Boolean = false,
        val devices: List<Device> = emptyList(),
    ) {
        fun withDevice(name: String): ListenerProfile {
            val used = devices.mapTo(mutableSetOf(), Device::octet)
            val octet = (2..254).first { it !in used }
            return copy(devices = devices + Device(name, octet, KeyPair().privateKey.toBase64()))
        }

        fun serverConfig(): Config = parse(buildString {
            appendLine("[Interface]")
            appendLine("PrivateKey = $privateKey")
            appendLine("Address = $SERVER_IP/24")
            appendLine("ListenPort = $port")
            for (device in devices) {
                appendLine()
                appendLine("[Peer]")
                appendLine("PublicKey = ${device.publicKey}")
                appendLine("AllowedIPs = $SUBNET.${device.octet}/32")
            }
        })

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
    private val preferences = app.getSharedPreferences("wireguard_ui", 0)
    private val backend by lazy { GoBackend(app) }
    private val lock = Mutex()
    private val mutableMode = MutableStateFlow<Mode?>(null)
    val activeMode = mutableMode.asStateFlow()

    @Volatile private var startingMode = Mode.CONNECT
    @Volatile private var serveWeb = false

    private val tunnel = object : Tunnel {
        override fun getName() = "AI-Lamp"
        override fun onStateChange(newState: Tunnel.State) {
            val connected = newState == Tunnel.State.UP
            mutableMode.value = startingMode.takeIf { connected }
            app.lanWebAccess.setWireGuardAccess(connected && startingMode == Mode.LISTEN && serveWeb)
        }
    }

    var selectedMode: Mode
        get() = if (preferences.getBoolean("listen", false)) Mode.LISTEN else Mode.CONNECT
        set(value) { preferences.edit().putBoolean("listen", value == Mode.LISTEN).apply() }

    fun readClient(): Config? = if (clientFile.baseFile.exists()) parse(String(clientFile.readFully(), Charsets.UTF_8)) else null

    fun saveClient(config: Config) {
        write(clientFile, config.toWgQuickString())
    }

    fun readListener(): ListenerProfile {
        if (!listenerFile.baseFile.exists()) return ListenerProfile(KeyPair().privateKey.toBase64()).also(::saveListener)
        val data = JSONObject(String(listenerFile.readFully(), Charsets.UTF_8))
        val devices = data.getJSONArray("devices")
        return ListenerProfile(
            data.getString("privateKey"), data.getInt("port"), data.getString("endpoint"),
            data.optBoolean("webAccess"),
            List(devices.length()) {
                val item = devices.getJSONObject(it)
                Device(item.getString("name"), item.getInt("octet"), item.getString("privateKey"))
            },
        )
    }

    fun saveListener(profile: ListenerProfile) {
        val devices = JSONArray()
        for (device in profile.devices) devices.put(JSONObject()
            .put("name", device.name).put("octet", device.octet).put("privateKey", device.privateKey))
        write(listenerFile, JSONObject().put("privateKey", profile.privateKey)
            .put("port", profile.port).put("endpoint", profile.endpoint)
            .put("webAccess", profile.webAccess).put("devices", devices).toString())
    }

    suspend fun start(mode: Mode, config: Config, exposeWeb: Boolean) = withContext(Dispatchers.IO) {
        lock.withLock {
            check(!AgentVpn.active)
            if (mutableMode.value != null) return@withLock
            startingMode = mode
            serveWeb = exposeWeb
            check(backend.setState(tunnel, Tunnel.State.UP, config) == Tunnel.State.UP)
        }
    }

    suspend fun stop() = withContext(Dispatchers.IO) {
        lock.withLock {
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
        private const val SUBNET = "10.77.31"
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
