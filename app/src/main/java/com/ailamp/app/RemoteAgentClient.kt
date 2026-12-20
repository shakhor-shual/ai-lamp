package com.ailamp.app

import android.content.Context
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal class RemoteAgentClient(context: Context) {
    data class Device(val id: String, val name: String, val origin: HttpUrl)
    data class Agent(val id: String, val name: String, val active: Boolean)

    class ApiError(val status: Int) : IOException("Remote AI-Lamp returned HTTP $status")
    class PairingRejected : IOException("Pairing PIN expired or was rejected")
    class IdentityChanged : IOException("Remote AI-Lamp identity changed")

    private val preferences = context.getSharedPreferences("remote_chat_devices", Context.MODE_PRIVATE)

    fun devices(): List<Device> {
        val records = JSONArray(preferences.getString("devices", "[]"))
        return (0 until records.length()).mapNotNull { index ->
            val item = records.getJSONObject(index)
            val url = parseAddress(item.optString("origin")) ?: return@mapNotNull null
            Device(item.getString("id"), item.getString("name"), url)
        }
    }

    fun save(device: Device) = saveDevices(devices().filterNot { it.id == device.id } + device)

    fun forget(device: Device) = saveDevices(devices().filterNot { it.id == device.id })

    private fun saveDevices(devices: List<Device>) {
        val records = JSONArray()
        for (device in devices) records.put(JSONObject()
            .put("id", device.id).put("name", device.name).put("origin", device.origin.toString()))
        preferences.edit().putString("devices", records.toString()).apply()
    }

    fun savedPage(device: Device, agent: Agent): String? =
        preferences.getString("page:${device.id}:${agent.id}", null)

    fun savePage(device: Device, agent: Agent, url: String) {
        preferences.edit().putString("page:${device.id}:${agent.id}", url).apply()
    }

    fun pair(origin: HttpUrl, name: String, code: String, previous: Device? = null): Session {
        val session = try {
            authenticate(origin, name, previous?.id, code)
        } catch (error: ApiError) {
            if (error.status == 401) throw PairingRejected()
            throw error
        }
        save(session.device)
        return session
    }

    fun connect(device: Device): Session = authenticate(device.origin, device.name, device.id, null)

    private fun authenticate(origin: HttpUrl, name: String, expectedId: String?, code: String?): Session {
        val challenge = request(origin, "POST", "/challenge", JSONObject().put("device_id", LanAgentTransfer.id()))
        val id = challenge.getString("device_id")
        if (expectedId != null && id != expectedId) throw IdentityChanged()
        if (challenge.getString("domain") != "ailamp-remote-v1") throw IOException("Unsupported remote AI-Lamp")
        val nonce = challenge.getString("nonce")
        val proof = JSONObject().put("nonce", nonce).put("proof", LanAgentTransfer.signManagementChallenge(id, nonce))
        if (code != null) {
            proof.put("pairing_code", code)
                .put("name", android.os.Build.MODEL.take(80).ifBlank { "AI-Lamp" })
                .put("public_key", LanAgentTransfer.publicKey())
        }
        val login = request(origin, "POST", "/session", proof)
        return Session(Device(id, name, origin), login.getString("token"))
    }

    inner class Session(val device: Device, private var token: String) {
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
            token = connect(device).token
            return request(device.origin, method, path, body, token, name)
        }

        fun agents(): List<Agent> {
            val result = call("GET", "/agents")
            if (result.getString("device_id") != device.id) throw IdentityChanged()
            val list = result.getJSONArray("agents")
            return List(list.length()) { index ->
                val row = list.getJSONObject(index)
                val id = row.getString("id")
                require(AGENT_ID.matches(id))
                val label = (row.opt("name") as? String).orEmpty().trim()
                Agent(id, label, row.getBoolean("active"))
            }
        }

        fun activate(agent: Agent) {
            if (call("POST", "/agents/${agent.id}/activate", JSONObject()).optString("active") != agent.id) {
                throw IOException("Remote assistant did not activate")
            }
        }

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

    companion object {
        const val WEB_COOKIE = "ailamp_remote_session"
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

        private fun request(
            origin: HttpUrl, method: String, path: String, body: JSONObject? = null, token: String? = null, name: String? = null,
        ): JSONObject {
            val builder = Request.Builder().url(origin.newBuilder().encodedPath("/_ailamp/api/v1$path").apply {
                name?.let { addQueryParameter("name", it) }
            }.build())
                .method(method, body?.toString()?.toRequestBody(json))
            if (token != null) builder.header("Authorization", "Bearer $token")
            http.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) throw ApiError(response.code)
                if (response.peekBody(1024L * 1024 + 1).contentLength() > 1024L * 1024) {
                    throw IOException("Remote AI-Lamp response is too large")
                }
                return JSONObject(response.body?.string() ?: throw IOException("Empty remote response"))
            }
        }
    }
}
