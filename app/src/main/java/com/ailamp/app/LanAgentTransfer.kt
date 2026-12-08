package com.ailamp.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Proxy
import java.net.URL
import java.security.KeyPairGenerator
import java.security.KeyFactory
import java.security.spec.X509EncodedKeySpec
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import java.security.Signature
import java.security.spec.ECGenParameterSpec

internal object LanAgentTransfer {
    private const val DEFAULT_PORT = 54321
    private const val PROTOCOL = "ailamp-transfer-v1"
    private const val ALIAS = "alamp-lan-transfer-v1"
    private const val MAX_BYTES = 16L * 1024 * 1024 * 1024

    data class Wifi(val network: Network, val address: String, val prefix: Int, val port: Int)
    data class Peer(val address: String, val name: String, val id: String = "")

    fun wifi(context: Context): Wifi? {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        return manager.allNetworks.firstNotNullOfOrNull { network ->
            val caps = manager.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@firstNotNullOfOrNull null
            val link = manager.getLinkProperties(network)?.linkAddresses?.firstOrNull {
                it.address is Inet4Address && !it.address.isLoopbackAddress && !it.address.isLinkLocalAddress
            } ?: return@firstNotNullOfOrNull null
            val port = (PortableAgentSettings.readConfig(context).opt("lan_transfer_port") as? Int)
                ?.takeIf { it in 1024..65535 } ?: DEFAULT_PORT
            Wifi(network, link.address.hostAddress ?: return@firstNotNullOfOrNull null, link.prefixLength, port)
        }
    }

    private const val HOME_NETWORKS = "home_wifi_ssids"
    private const val HOME_ONLY = "home_wifi_only"

    @Suppress("DEPRECATION")
    fun ssid(context: Context, wifi: Wifi): String? = try {
        val info = context.applicationContext.getSystemService(android.net.wifi.WifiManager::class.java).connectionInfo
        val ip = (0..3).joinToString(".") { ((info.ipAddress ushr (8 * it)) and 255).toString() }
        val name = info.ssid?.removeSurrounding("\"")
        name?.takeIf { ip == wifi.address && it.isNotBlank() && it != android.net.wifi.WifiManager.UNKNOWN_SSID }
    } catch (_: SecurityException) {
        null
    }

    fun homeNetworks(context: Context): List<String> {
        val array = PortableAgentSettings.read(context).optJSONArray(HOME_NETWORKS) ?: return emptyList()
        return (0 until array.length()).mapNotNull { array.opt(it) as? String }
            .filter { it.isNotBlank() }.distinct()
    }

    fun saveHomeNetworks(context: Context, names: List<String>) =
        PortableAgentSettings.update(context) { it.put(HOME_NETWORKS, org.json.JSONArray(names.distinct())) }

    fun isAllowed(context: Context, wifi: Wifi): Boolean =
        ssid(context, wifi) in homeNetworks(context)

    private fun candidates(wifi: Wifi): List<String> {
        val prefix = wifi.prefix.coerceIn(24, 32)
        val address = wifi.address.split('.').fold(0L) { acc, part -> (acc shl 8) or part.toLong() }
        val hostMask = (1L shl (32 - prefix)) - 1
        val base = address and hostMask.inv()
        val first = if (prefix < 31) 1L else 0L
        val last = if (prefix < 31) hostMask - 1 else hostMask
        return (first..last).map { base + it }.filter { it != address }.map { ip ->
            listOf(24, 16, 8, 0).joinToString(".") { ((ip shr it) and 255).toString() }
        }
    }

    suspend fun discover(wifi: Wifi): List<Peer> = coroutineScope {
        candidates(wifi).chunked(32).flatMap { batch ->
            batch.map { address ->
                async(Dispatchers.IO) {
                    try {
                        request(wifi, address, "/info", timeout = 400) { connection ->
                            val info = json(connection)
                            if (info.optString("protocol") == PROTOCOL)
                                Peer(address, info.optString("name").take(80).ifBlank { address }, info.optString("id")) else null
                        }
                    } catch (_: IOException) {
                        null
                    } catch (_: org.json.JSONException) {
                        null
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }

    private fun <T> request(
        wifi: Wifi,
        address: String,
        path: String,
        data: JSONObject? = null,
        timeout: Int = 2000,
        readTimeout: Int = timeout,
        consume: (HttpURLConnection) -> T,
    ): T {
        val url = URL("http://$address:${wifi.port}$path")
        val connection = wifi.network.openConnection(url, Proxy.NO_PROXY) as HttpURLConnection
        try {
            connection.connectTimeout = timeout
            connection.readTimeout = readTimeout
            connection.instanceFollowRedirects = false
            connection.useCaches = false
        connection.setRequestProperty("Connection", "close")
            if (data != null) {
                val body = data.toString().toByteArray(Charsets.UTF_8)
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            return consume(connection)
        } finally {
            connection.disconnect()
        }
    }

    private fun json(connection: HttpURLConnection): JSONObject =
        connection.inputStream.use {
            val result = java.io.ByteArrayOutputStream()
            val block = ByteArray(1024)
            while (true) {
                val count = it.read(block)
                if (count < 0) break
                if (result.size() + count > 4096) throw IOException("Invalid response size")
                result.write(block, 0, count)
            }
            JSONObject(result.toString("UTF-8"))
        }

    @Synchronized
    private fun identity(): KeyStore.PrivateKeyEntry {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getEntry(ALIAS, null) as? KeyStore.PrivateKeyEntry
        if (existing != null) return existing
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
            initialize(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256).build())
            generateKeyPair()
        }
        return store.getEntry(ALIAS, null) as KeyStore.PrivateKeyEntry
    }

    private fun fingerprint(key: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(key).joinToString("") { "%02x".format(it.toInt() and 255) }

    fun id(): String = fingerprint(identity().certificate.publicKey.encoded)

    fun publicKey(): String = Base64.encodeToString(identity().certificate.publicKey.encoded, Base64.NO_WRAP)

    fun signPairResponse(nonce: String): String {
        require(nonce.matches(Regex("[a-f0-9]{48}")))
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(identity().privateKey)
            update("$PROTOCOL:pair-response:$nonce".toByteArray(Charsets.UTF_8))
            sign()
        }
        return Base64.encodeToString(signature, Base64.NO_WRAP)
    }

    private fun verifyPairResponse(peer: Peer, nonce: String, data: JSONObject) {
        val key = Base64.decode(data.getString("key"), Base64.NO_WRAP)
        if (fingerprint(key) != peer.id) throw IOException("Pairing identity changed")
        val verified = Signature.getInstance("SHA256withECDSA").run {
            initVerify(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(key)))
            update("$PROTOCOL:pair-response:$nonce".toByteArray(Charsets.UTF_8))
            verify(Base64.decode(data.getString("proof"), Base64.NO_WRAP))
        }
        if (!verified) throw IOException("Pairing identity could not be verified")
    }

    fun probe(wifi: Wifi, address: String, timeout: Int = 700): Peer? {
        if (address !in candidates(wifi)) return null
        return try {
            request(wifi, address, "/info", timeout = timeout) {
                val info = json(it)
                if (info.optString("protocol") != PROTOCOL) null else
                    Peer(address, info.optString("name").take(80).ifBlank { address }, info.optString("id"))
            }
        } catch (_: IOException) {
            null
        } catch (_: org.json.JSONException) {
            null
        }
    }

    private fun signed(wifi: Wifi, peer: Peer, path: String, requestId: String = ""): JSONObject {
        val nonce = request(wifi, peer.address, "/challenge") { json(it).getString("nonce") }
        if (!nonce.matches(Regex("[a-f0-9]{48}"))) throw IOException("Invalid challenge")
        val identity = identity()
        val signed = Signature.getInstance("SHA256withECDSA").run {
            initSign(identity.privateKey)
            val challenge = "$PROTOCOL:$path:$nonce" + if (requestId.isEmpty()) "" else ":$requestId"
            update(challenge.toByteArray(Charsets.UTF_8))
            sign()
        }
        return JSONObject().put("nonce", nonce).put("name", Build.MODEL)
            .put("key", Base64.encodeToString(identity.certificate.publicKey.encoded, Base64.NO_WRAP))
            .put("signature", Base64.encodeToString(signed, Base64.NO_WRAP)).put("request", requestId)
    }

    fun unpair(wifi: Wifi, peer: Peer) {
        val data = signed(wifi, peer, "/unpair", peer.id)
        request(wifi, peer.address, "/unpair", data) { connection ->
            if (connection.responseCode != 200) throw IOException("Unpairing rejected")
            verifyPairResponse(peer, data.getString("nonce"), json(connection))
        }
    }

    suspend fun pair(wifi: Wifi, peer: Peer, stillOnWifi: () -> Boolean) {
        repeat(50) {
            if (!stillOnWifi()) throw IOException("Wi-Fi changed")
            val data = signed(wifi, peer, "/pair")
            val result = request(wifi, peer.address, "/pair", data) { connection ->
                val code = connection.responseCode
                if (code == 200) verifyPairResponse(peer, data.getString("nonce"), json(connection))
                code
            }
            if (result == 200) return
            if (result != 202) throw IOException("Pairing rejected ($result)")
            delay(1800)
        }
        throw IOException("Pairing timed out")
    }

    suspend fun offer(wifi: Wifi, peer: Peer, stillOnWifi: () -> Boolean, accepted: () -> Unit): String {
        val requestId = UUID.randomUUID().toString().replace("-", "")
        fun state(path: String) = request(wifi, peer.address, path, signed(wifi, peer, path, requestId)) {
            json(it).getString("status")
        }
        var announced = false
        try {
            var result = state("/offer")
            repeat(210) {
                if (!stillOnWifi()) throw IOException("Wi-Fi changed")
                if (result != "pending" && result != "accepted") return result
                if (result == "accepted" && !announced) {
                    announced = true
                    accepted()
                }
                delay(1800)
                result = state("/offer-status")
            }
            return "unknown"
        } catch (error: CancellationException) {
            if (!announced && stillOnWifi()) withContext(NonCancellable + Dispatchers.IO) {
                runCatching { state("/offer-cancel") }
            }
            throw error
        }
    }

    fun download(wifi: Wifi, peer: Peer, output: File, stillOnWifi: () -> Boolean, progress: (Int) -> Unit) {
        request(wifi, peer.address, "/bundle", signed(wifi, peer, "/bundle"), readTimeout = 240000) { connection ->
            if (connection.responseCode != 200) throw IOException("Transfer unavailable (${connection.responseCode})")
            val size = connection.getHeaderField("Content-Length")?.toLongOrNull() ?: -1
            if (size !in 1..MAX_BYTES || size > output.parentFile!!.usableSpace) throw IOException("Insufficient space or invalid size")
            connection.inputStream.use { input ->
                output.outputStream().buffered().use { target ->
                    val buffer = ByteArray(256 * 1024)
                    var received = 0L
                    var previous = -1
                    while (received < size) {
                        if (!stillOnWifi()) throw IOException("Wi-Fi changed")
                        val count = input.read(buffer, 0, minOf(size - received, buffer.size.toLong()).toInt())
                        if (count < 0) throw IOException("Incomplete archive")
                        target.write(buffer, 0, count)
                        received += count
                        val percent = (received * 100 / size).toInt()
                        if (percent != previous) {
                            progress(percent)
                            previous = percent
                        }
                    }
                }
            }
        }
    }
}


/** Bridge from the Python listener to Android device identity and transfer lifecycle. */
class LanSigningIdentity(private val onSendingChanged: (Boolean) -> Unit) {
    fun publicKey(): String = LanAgentTransfer.publicKey()
    fun signPairResponse(nonce: String): String = LanAgentTransfer.signPairResponse(nonce)
    fun setSending(sending: Boolean) = onSendingChanged(sending)
}
