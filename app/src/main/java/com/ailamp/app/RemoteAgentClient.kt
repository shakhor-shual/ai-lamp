package com.ailamp.app

import android.content.Context
import java.security.MessageDigest
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal class RemoteAgentClient(private val context: Context, private val transport: OkHttpClient? = null) {
    data class Device(val id: String, val name: String, val origin: HttpUrl)
    data class Agent(val id: String, val name: String, val active: Boolean, val running: Boolean = active)

    data class Source(val device: Device, val archivePort: Int)

    class ApiError(val status: Int) : IOException("Remote AI-Lamp returned HTTP $status")
    class PairingRejected : IOException("Pairing PIN expired or was rejected")
    class IdentityChanged : IOException("Remote AI-Lamp identity changed")
    class GroupExcluded : IOException("This device was excluded from the group")
    class GatewayNotReady : IOException("Remote NanoBot WebUI did not become ready")

    private val preferences = context.getSharedPreferences("remote_chat_devices", Context.MODE_PRIVATE)

    fun devices(): List<Device> {
        val records = JSONArray(preferences.getString("devices", "[]"))
        return (0 until records.length()).mapNotNull { index ->
            val item = records.getJSONObject(index)
            val url = parseAddress(item.optString("origin")) ?: return@mapNotNull null
            Device(item.getString("id"), item.getString("name"), url)
        }
    }

    fun displayName(id: String, name: String): String =
        preferences.getString("alias:$id", null) ?: name.ifBlank { id }

    fun setDisplayName(id: String, alias: String) {
        preferences.edit().putString("alias:$id", alias.ifBlank { null }).apply()
    }

    fun save(device: Device) = synchronized(deviceLock) {
        saveDevices(devices().filterNot { it.id == device.id } + device)
    }

    fun forget(device: Device) = synchronized(deviceLock) {
        saveDevices(devices().filterNot { it.id == device.id })
        preferences.edit().remove("roster:${device.id}").putBoolean("forgotten:${device.id}", true).apply()
    }

    fun clearForgotten(id: String) {
        preferences.edit().remove("forgotten:$id").apply()
    }

    fun wasForgotten(id: String): Boolean = preferences.getBoolean("forgotten:$id", false)

    fun cachedAgents(device: Device): List<Agent> {
        val records = JSONArray(preferences.getString("roster:${device.id}", "[]"))
        return List(records.length()) { index ->
            val record = records.getJSONObject(index)
            Agent(record.getString("id"), record.getString("name"), false)
        }
    }

    fun saveAgents(device: Device, agents: List<Agent>) {
        val records = JSONArray()
        agents.forEach { records.put(JSONObject().put("id", it.id).put("name", it.name)) }
        preferences.edit().putString("roster:${device.id}", records.toString()).apply()
    }

    private fun saveDevices(devices: List<Device>) {
        val records = JSONArray()
        for (device in devices) records.put(JSONObject()
            .put("id", device.id).put("name", device.name).put("origin", device.origin.toString()))
        preferences.edit().putString("devices", records.toString()).apply()
    }

    fun savedPage(device: Device, agent: Agent): String? =
        preferences.getString("page:${device.id}:${agent.id}", null)

    fun savePage(device: Device, agent: Agent, url: String) {
        val page = url.toHttpUrlOrNull()?.newBuilder()?.removeAllQueryParameters("alamp_remote_reload")
            ?.build()?.toString() ?: return
        preferences.edit().putString("page:${device.id}:${agent.id}", page).apply()
    }

    fun pair(origin: HttpUrl, name: String, code: String, previous: Device? = null): Session {
        val session = try {
            authenticate(origin, name, previous?.id, code, verifyServer = true)
        } catch (error: ApiError) {
            if (error.status == 401) throw PairingRejected()
            throw error
        }
        (context.applicationContext as AiLampApplication).groupRegistry.admit(session.device, session.publicKey)
        preferences.edit().remove("forgotten:${session.device.id}").apply()
        save(session.device)
        return session
    }

    fun connect(device: Device, verifyServer: Boolean = false, exchangeFamily: Boolean = true): Session =
        authenticate(device.origin, device.name, device.id, null, exchangeFamily, verifyServer)

    private fun authenticate(origin: HttpUrl, name: String, expectedId: String?, code: String?,
                             exchangeFamily: Boolean = true, verifyServer: Boolean = false): Session {
        val challenge = request(origin, "POST", "/challenge", JSONObject().put("device_id", LanAgentTransfer.id())
            .apply { if (verifyServer) put("prove_server", true) })
        val id = challenge.getString("device_id")
        if (expectedId != null && id != expectedId) throw IdentityChanged()
        if (challenge.getString("domain") != "ailamp-remote-v1") throw IOException("Unsupported remote AI-Lamp")
        val nonce = challenge.getString("nonce")
        if (verifyServer) {
            val peer = LanAgentTransfer.Peer(origin.host, name, id)
            LanAgentTransfer.verifyPairResponse(peer, nonce, challenge)
        }
        if (verifyServer && code == null && challenge.has("exclusion_proof")) {
            val ownId = LanAgentTransfer.id()
            val message = "ailamp-group-excluded-v1:$nonce:$ownId"
            val digest = MessageDigest.getInstance("SHA-256").digest(message.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }.take(48)
            val evidence = JSONObject().put("key", challenge.getString("key"))
                .put("proof", challenge.getString("exclusion_proof"))
            LanAgentTransfer.verifyPairResponse(LanAgentTransfer.Peer(origin.host, name, id), digest, evidence)
            (context.applicationContext as AiLampApplication).groupRegistry.leave(id)
            throw GroupExcluded()
        }
        val proof = JSONObject().put("nonce", nonce).put("proof", LanAgentTransfer.signManagementChallenge(id, nonce))
        if (code != null) {
            proof.put("pairing_code", code)
                .put("name", android.os.Build.MODEL.take(80).ifBlank { "AI-Lamp" })
                .put("public_key", LanAgentTransfer.publicKey())
        }
        val login = request(origin, "POST", "/session", proof)
        val session = Session(Device(id, name.ifBlank { id }, origin), login.getString("token"),
            if (verifyServer) challenge.getString("key") else null)
        if (exchangeFamily) session.exchangeFamily(nonce)
        return session
    }

    inner class Session(val device: Device, @Volatile private var token: String, val publicKey: String?) {
        private var closed = false

        @Synchronized
        private fun call(method: String, path: String, body: JSONObject? = null, name: String? = null): JSONObject {
            check(!closed) { "Remote session is closed" }
            try {
                return request(device.origin, method, path, body, token, name)
            } catch (error: ApiError) {
                if (error.status != 401) throw error
            }
            // Authentication is checked before performing the operation on the receiver.
            token = authenticate(device.origin, device.name, device.id, null, exchangeFamily = false).token
            return request(device.origin, method, path, body, token, name)
        }

        fun exchangeFamily(nonce: String) {
            try {
                val result = call("POST", "/family", UserFamily.request(context, nonce))
                UserFamily.accept(context, LanAgentTransfer.Peer(device.origin.host, device.name, device.id), nonce, result)
            } catch (error: ApiError) {
                if (error.status != 404) android.util.Log.w("AI-Lamp", "Could not synchronize user identity", error)
            } catch (error: Exception) {
                android.util.Log.w("AI-Lamp", "Could not synchronize user identity", error)
            }
        }

        fun membership(snapshot: JSONObject): JSONObject = call("POST", "/membership", snapshot)

        var archivePort: Int = 0
            private set

        fun agents(): List<Agent> = readRoster(call("GET", "/agents"))

        fun wireGuardKey(): String = call("POST", "/wireguard/key", JSONObject()).getString("public_key")

        fun installWireGuardProfile(profile: JSONObject) {
            check(call("POST", "/wireguard/profile", profile).getBoolean("saved"))
        }

        fun presence(announcement: JSONObject): List<Agent> = try {
            readRoster(call("POST", "/presence", announcement))
        } catch (error: ApiError) {
            if (error.status != 404) throw error
            agents()
        }

        private fun readRoster(result: JSONObject): List<Agent> {
            if (result.getString("device_id") != device.id) throw IdentityChanged()
            archivePort = result.optInt("archive_port")
            return parseAgents(result.getJSONArray("agents"))
        }

        fun activate(agentId: String, source: Source? = null) {
            val payload = JSONObject()
            if (source != null) payload.put("source_id", source.device.id)
                .put("source_address", source.device.origin.host).put("archive_port", source.archivePort)
            if (call("POST", "/agents/$agentId/activate", payload).optString("active") != agentId) {
                throw IOException("Remote assistant did not activate")
            }
        }

        fun transferProgress(agentId: String): Int? =
            request(device.origin, "GET", "/agents/$agentId/transfer-progress", token = token)
                .optInt("percent", -1).takeIf { it in 0..100 }

        fun activate(agent: Agent) = activate(agent.id)

        fun settings(agent: Agent, section: String, changes: JSONObject? = null, name: String? = null): JSONObject =
            call(if (changes == null) "GET" else "PATCH", "/agents/${agent.id}/$section", changes, name)

        fun create(name: String): String = call("POST", "/agents", JSONObject().put("name", name)).getString("id")

        fun delete(agent: Agent) {
            call("DELETE", "/agents/${agent.id}")
        }

        suspend fun webToken(agent: Agent): String {
            for (attempt in 0..4) {
                try {
                    return call("POST", "/agents/${agent.id}/web-session", JSONObject())
                        .getString("token").also { require(TOKEN.matches(it)) }
                } catch (error: ApiError) {
                    if (error.status != 503 || attempt == 4) throw error
                    delay(2_000L * (attempt + 1))
                }
            }
            error("Unreachable retry state")
        }

        fun webUiReady(token: String, requireValidSession: Boolean = false): Boolean {
            val request = Request.Builder()
                .url(device.origin.newBuilder().encodedPath("/webui/bootstrap").build())
                .header("Cookie", "$WEB_COOKIE=$token")
                .header("Cache-Control", "no-cache")
                .build()
            return try {
                readinessHttp.newCall(request).execute().use { response ->
                    if (requireValidSession && response.code in setOf(401, 403, 409)) throw ApiError(response.code)
                    if (!response.isSuccessful) false else {
                        val bootstrap = JSONObject(response.body?.string().orEmpty())
                        bootstrap.optString("token").isNotBlank() &&
                            bootstrap.optString("ws_path").startsWith("/")
                    }
                }
            } catch (error: ApiError) {
                throw error
            } catch (_: IOException) {
                false
            } catch (_: org.json.JSONException) {
                false
            }
        }

        suspend fun awaitWebUi(token: String) {
            val ready = withTimeoutOrNull(60_000L) {
                while (!webUiReady(token, requireValidSession = true)) delay(1_000)
                true
            }
            if (ready != true) throw GatewayNotReady()
        }

        @Synchronized
        fun releaseMicrophone() {
            if (!closed) request(device.origin, "DELETE", "/microphone-lease", token = token)
        }

        fun holdMicrophone(): Boolean = try {
            call("POST", "/microphone-lease", JSONObject()).getBoolean("held")
        } catch (error: ApiError) {
            if (error.status == 404) false else throw error
        }

        @Synchronized
        fun close() {
            if (closed) return
            closed = true
            request(device.origin, "DELETE", "/session", token = token)
        }
    }

    private fun request(
        origin: HttpUrl, method: String, path: String, body: JSONObject? = null,
        token: String? = null, name: String? = null,
    ): JSONObject {
        val app = context.applicationContext as AiLampApplication
        if (transport == null && !app.trustedWifi.allowsCurrent() &&
            app.lanWebAccess.discoveryNetworks().none { it.contains(origin.host) }) {
            throw IOException("No trusted network route to the device")
        }
        return executeRequest(origin, method, path, body, token, name, transport)
    }

    companion object {
        const val WEB_COOKIE = "ailamp_remote_session"
        private val deviceLock = Any()
        private val TOKEN = Regex("[A-Za-z0-9_-]{32,100}")
        private val AGENT_ID = Regex("AMI-[a-f0-9-]{36}")
        private val json = "application/json; charset=utf-8".toMediaType()
        private val http = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()

        private val archiveHttp = http.newBuilder().readTimeout(10, TimeUnit.MINUTES).build()
        private val readinessHttp = http.newBuilder().callTimeout(4, TimeUnit.SECONDS).build()

        fun parseAddress(value: String): HttpUrl? {
            val clean = value.trim()
            val url = (if ("://" in clean) clean else "http://$clean").toHttpUrlOrNull() ?: return null
            if (url.scheme != "http" || url.username.isNotEmpty() || url.password.isNotEmpty() ||
                url.query != null || url.fragment != null || url.encodedPath !in setOf("/", "/webui", "/webui/")) return null
            val parts = url.host.split('.').mapNotNull(String::toIntOrNull)
            if (parts.size != 4 || parts.any { it !in 0..255 }) return null
            if (parts[0] != 10 && !(parts[0] == 172 && parts[1] in 16..31) &&
                !(parts[0] == 192 && parts[1] == 168)) return null
            return url.newBuilder().encodedPath("/")
                .port(if (!clean.substringAfter("://", clean).substringBefore('/').contains(':')) 8768 else url.port)
                .build()
        }

        fun parseAgents(list: JSONArray): List<Agent> = List(list.length()) { index ->
            val row = list.getJSONObject(index)
            val id = row.getString("id")
            require(AGENT_ID.matches(id))
            val label = (row.opt("name") as? String).orEmpty().trim()
            val active = row.getBoolean("active")
            Agent(id, label, active, row.optBoolean("running", active))
        }

        private fun executeRequest(
            origin: HttpUrl, method: String, path: String, body: JSONObject?,
            token: String?, name: String?, transport: OkHttpClient?,
        ): JSONObject {
            val builder = Request.Builder().url(origin.newBuilder().encodedPath("/_ailamp/api/v1$path").apply {
                name?.let { addQueryParameter("name", it) }
            }.build())
                .method(method, body?.toString()?.toRequestBody(json))
            if (token != null) builder.header("Authorization", "Bearer $token")
            val client = transport ?: when {
                path.endsWith("/transfer-progress") -> readinessHttp
                method == "POST" && path.endsWith("/activate") && body?.has("source_id") == true -> archiveHttp
                else -> http
            }
            client.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) throw ApiError(response.code)
                if (response.peekBody(1024L * 1024 + 1).contentLength() > 1024L * 1024) {
                    throw IOException("Remote AI-Lamp response is too large")
                }
                return JSONObject(response.body?.string() ?: throw IOException("Empty remote response"))
            }
        }
    }
}
