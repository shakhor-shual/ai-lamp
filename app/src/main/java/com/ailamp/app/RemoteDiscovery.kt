package com.ailamp.app

import android.net.Network
import android.os.SystemClock
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

internal class RemoteDiscovery {
    data class Scope(val network: Network, val address: String, val prefix: Int, val isVpn: Boolean = false) {
        private fun number(host: String): Int =
            host.split('.').fold(0) { total, part -> (total shl 8) or part.toInt() }

        private val mask = -1 shl (32 - prefix.coerceIn(1, 32))
        private val base = number(address) and mask

        fun contains(host: String): Boolean = (number(host) and mask) == base

        fun candidates(): List<String> {
            // Bound broad home routes to the local /24. Explicit VPN routes may be /32s.
            val scanPrefix = prefix.coerceIn(24, 32)
            val hostMask = (1 shl (32 - scanPrefix)) - 1
            val start = number(address) and hostMask.inv()
            val offsets = if (scanPrefix < 31) 1 until hostMask else 0..hostMask
            return offsets.map { offset ->
                (start + offset).let { ip ->
                    listOf(24, 16, 8, 0).joinToString(".") { ((ip ushr it) and 255).toString() }
                }
            }.filter { isVpn || it != address }
        }
    }

    data class Found(val device: RemoteAgentClient.Device, val family: String?, val agents: List<RemoteAgentClient.Agent>)

    private val scanLock = Mutex()
    private var cachedScopes = emptyList<Scope>()
    private var cachedAt = -10_000L
    private var cached = emptyList<Found>()

    suspend fun find(scopes: List<Scope>, seen: suspend (Found) -> Unit = {}): List<Found> =
        withContext(Dispatchers.IO) {
            scanLock.withLock {
                if (scopes == cachedScopes && SystemClock.elapsedRealtime() - cachedAt < 2000) {
                    cached.forEach { seen(it) }
                    return@withLock cached
                }
                val results = linkedMapOf<String, Found>()
                val deadline = SystemClock.elapsedRealtime() + 60_000
                for (scope in scopes) {
                    val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                        .apply { if (!scope.isVpn) socketFactory(scope.network.socketFactory) }.followRedirects(false)
                        .retryOnConnectionFailure(false)
                        .connectTimeout(if (scope.isVpn) 5_000 else 300, TimeUnit.MILLISECONDS)
                        .callTimeout(if (scope.isVpn) 8_000 else 650, TimeUnit.MILLISECONDS).build()
                    try {
                        for (batch in scope.candidates().chunked(if (scope.isVpn) 64 else 32)) {
                            if (SystemClock.elapsedRealtime() >= deadline) break
                            val found = coroutineScope {
                                batch.map { address ->
                                    async {
                                        val origin = RemoteAgentClient.parseAddress("$address:${LanWebAccess.PORT}")
                                            ?: return@async null
                                        runCatching { roster(http, origin) }.getOrNull()
                                    }
                                }.awaitAll().filterNotNull()
                            }
                            for (device in found) {
                                if (results.putIfAbsent(device.device.id, device) == null) seen(device)
                            }
                        }
                    } finally {
                        http.connectionPool.evictAll()
                    }
                }
                cached = results.values.toList()
                cachedScopes = scopes
                cachedAt = SystemClock.elapsedRealtime()
                cached
            }
        }

    private fun roster(http: OkHttpClient, origin: HttpUrl): Found? {
        val url = origin.newBuilder().encodedPath("/_ailamp/api/v1/discovery").build()
        http.newCall(Request.Builder().url(url).build()).execute().use { result ->
            if (!result.isSuccessful) return null
            val body = result.peekBody(128 * 1024 + 1L).string()
            if (body.length > 128 * 1024) return null
            val response = JSONObject(body)
            val id = response.getString("device_id").takeIf { it.matches(Regex("[a-f0-9]{64}")) } ?: return null
            val device = RemoteAgentClient.Device(id, response.optString("device_name").take(80).ifBlank { origin.host }, origin)
            return Found(device, response.optString("family_uuid").takeIf { it.isNotBlank() },
                RemoteAgentClient.parseAgents(response.getJSONArray("agents")))
        }
    }
}
