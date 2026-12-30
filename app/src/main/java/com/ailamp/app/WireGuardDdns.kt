package com.ailamp.app

import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.os.Build
import android.os.CancellationSignal
import androidx.annotation.RequiresApi
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executor
import kotlin.coroutines.resume

internal class WireGuardDdns(private val app: AiLampApplication, wireGuard: AgentWireGuard) {
    enum class Provider(val label: String) { DUCKDNS("DuckDNS"), NO_IP("No-IP"), DESEC("deSEC") }

    data class Settings(val provider: Provider, val host: String, val user: String)
    data class Profile(val id: String, val settings: Settings)
    data class RecordStatus(
        val updatedAt: Long = 0, val error: Int? = null,
        val providerReply: String? = null,
    )
    data class Status(
        val ipv4: RecordStatus? = null, val ipv6: RecordStatus? = null,
    )
    private class UpdateSchedule {
        var nextAttempt = 0L
        var blocked = false
        var lastNetwork: Network? = null
        var published: String? = null
    }
    data class PublishedAddresses(val ipv4: List<String>?, val ipv6: List<String>?)
    private data class StoredProfile(val profile: Profile, val secret: String)
    private data class Catalog(val profiles: List<StoredProfile>, val activeId: String?)
    private class UpdateError(val messageId: Int, val retry: Boolean, val reply: String? = null) : Exception()

    private val preferences = app.getSharedPreferences("wireguard_ddns", 0)
    private val codec = RemoteCredentialCodec()
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val changes = MutableStateFlow(0)
    val revision = changes.asStateFlow()
    private val mutableStatus = MutableStateFlow(readUpdateTimes())
    val status = mutableStatus.asStateFlow()
    private val lock = Mutex()
    private var ipv4Schedule = UpdateSchedule()
    private var ipv6Schedule = UpdateSchedule()
    private val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
        .followRedirects(false).followSslRedirects(false)
        .callTimeout(12, TimeUnit.SECONDS).build()

    init {
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            combine(wireGuard.activeMode, changes) { mode, revision -> mode to revision }
                .collectLatest { (mode, _) ->
                    if (mode != AgentWireGuard.Mode.LISTEN || settings() == null) return@collectLatest
                    while (true) {
                        update(force = false)
                        delay(60_000)
                    }
                }
        }
    }

    suspend fun publishedAddresses(host: String): PublishedAddresses = withContext(Dispatchers.IO) {
        val network = upstream() ?: return@withContext PublishedAddresses(null, null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val ipv4 = withTimeoutOrNull(5_000) { query(network, host, DnsResolver.TYPE_A) }
            val ipv6 = withTimeoutOrNull(5_000) { query(network, host, DnsResolver.TYPE_AAAA) }
            PublishedAddresses(ipv4?.mapNotNull { it.hostAddress }?.distinct(),
                ipv6?.mapNotNull { it.hostAddress }?.distinct())
        } else {
            val addresses = runCatching { network.getAllByName(host).toList() }.getOrNull()
            PublishedAddresses(addresses?.filterIsInstance<Inet4Address>()?.mapNotNull { it.hostAddress }?.distinct(),
                addresses?.filterIsInstance<Inet6Address>()?.mapNotNull { it.hostAddress }?.distinct())
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun query(network: Network, host: String, type: Int): List<InetAddress>? =
        suspendCancellableCoroutine { continuation ->
            val cancel = CancellationSignal()
            continuation.invokeOnCancellation { cancel.cancel() }
            DnsResolver.getInstance().query(network, host, type, DnsResolver.FLAG_NO_CACHE_LOOKUP,
                Executor { it.run() }, cancel, object : DnsResolver.Callback<List<InetAddress>> {
                    override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                        continuation.resume(if (rcode == 0 || rcode == 3) answer else null)
                    }

                    override fun onError(error: DnsResolver.DnsException) {
                        continuation.resume(null)
                    }
                })
        }

    private fun catalog(): Catalog {
        val raw = preferences.getString("catalog", null)
        if (raw != null) {
            val root = JSONObject(raw)
            val rows = root.getJSONArray("profiles")
            return Catalog(List(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                StoredProfile(Profile(row.getString("id"), Settings(Provider.valueOf(row.getString("provider")),
                    row.getString("host"), row.getString("user"))), row.getString("secret"))
            }, root.optString("active").ifBlank { null })
        }
        // Keep the legacy ciphertext and its existing Keystore binding until the first catalog write.
        val provider = preferences.getString("provider", null) ?: return Catalog(emptyList(), null)
        val secret = preferences.getString("secret", null) ?: return Catalog(emptyList(), null)
        val settings = Settings(Provider.valueOf(provider), preferences.getString("host", "").orEmpty(),
            preferences.getString("user", "").orEmpty())
        return Catalog(listOf(StoredProfile(Profile("legacy", settings), secret)), "legacy")
    }

    private fun store(catalog: Catalog, resetUpdateTimes: Boolean = false) {
        val rows = JSONArray()
        catalog.profiles.forEach { (profile, secret) ->
            val settings = profile.settings
            rows.put(JSONObject().put("id", profile.id).put("provider", settings.provider.name)
                .put("host", settings.host).put("user", settings.user).put("secret", secret))
        }
        val value = JSONObject().put("active", catalog.activeId.orEmpty()).put("profiles", rows)
        val edit = preferences.edit().remove("provider").remove("host").remove("ipv6").remove("user").remove("secret")
            .putString("catalog", value.toString())
        if (resetUpdateTimes) edit.remove("last_ipv4").remove("last_ipv6")
        check(edit.commit())
    }

    private fun readUpdateTimes(): Status {
        val ipv4 = preferences.getLong("last_ipv4", 0L)
        val ipv6 = preferences.getLong("last_ipv6", 0L)
        return Status(ipv4.takeIf { it > 0 }?.let { RecordStatus(updatedAt = it) },
            ipv6.takeIf { it > 0 }?.let { RecordStatus(updatedAt = it) })
    }

    private fun rememberUpdateTimes(previous: Status, updated: Status) {
        val ipv4 = updated.ipv4?.updatedAt
        val ipv6 = updated.ipv6?.updatedAt
        if (ipv4 == previous.ipv4?.updatedAt && ipv6 == previous.ipv6?.updatedAt) return
        val edit = preferences.edit()
        if (ipv4 != null && ipv4 > 0) edit.putLong("last_ipv4", ipv4)
        if (ipv6 != null && ipv6 > 0) edit.putLong("last_ipv6", ipv6)
        edit.apply()
    }

    fun profiles(): List<Profile> = catalog().profiles.map { it.profile }
    fun activeProfileId(): String? = catalog().activeId
    fun settings(): Settings? = catalog().let { catalog ->
        catalog.profiles.firstOrNull { it.profile.id == catalog.activeId }?.profile?.settings
    }

    private fun credential(stored: StoredProfile): String =
        codec.open(Base64.decode(stored.secret, Base64.NO_WRAP), binding(stored.profile.settings))
            .toString(Charsets.UTF_8)

    suspend fun savedCredential(profile: Profile): String? = withContext(Dispatchers.IO) {
        lock.withLock {
            catalog().profiles.firstOrNull { it.profile == profile }?.let(::credential)
        }
    }

    private fun restartAutomaticUpdate() {
        ipv4Schedule = UpdateSchedule()
        ipv6Schedule = UpdateSchedule()
    }

    suspend fun save(id: String?, settings: Settings, secret: String): Profile = withContext(Dispatchers.IO) {
        lock.withLock {
            require(settings.host.length <= 253 && settings.host.contains('.') &&
                settings.host.split('.').all { HOST_LABEL.matches(it) })
            if (settings.provider == Provider.DUCKDNS) {
                require(settings.host.endsWith(".duckdns.org") && settings.host.count { it == '.' } == 2)
            }
            if (settings.provider == Provider.NO_IP) require(settings.user.isNotBlank())
            val old = catalog()
            val previous = id?.let { existing -> old.profiles.firstOrNull { it.profile.id == existing } }
            require(id == null || previous != null)
            val encrypted = if (secret.isNotBlank()) {
                require(secret.all { it in '!'..'~' })
                Base64.encodeToString(codec.seal(secret.toByteArray(Charsets.UTF_8), binding(settings)), Base64.NO_WRAP)
            } else {
                require(previous != null && binding(previous.profile.settings) == binding(settings))
                previous.secret
            }
            val profile = Profile(id ?: UUID.randomUUID().toString(), settings)
            val row = StoredProfile(profile, encrypted)
            val active = profile.id.takeIf { old.profiles.isEmpty() } ?: old.activeId
            val resetStatus = active == profile.id && previous?.profile?.settings != settings
            store(Catalog(if (id == null) old.profiles + row
                else old.profiles.map { if (it.profile.id == id) row else it }, active),
                resetUpdateTimes = resetStatus)
            if (active == profile.id) restartAutomaticUpdate()
            if (resetStatus) mutableStatus.value = Status()
            changes.value++
            profile
        }
    }

    suspend fun select(id: String?) = withContext(Dispatchers.IO) {
        lock.withLock {
            val old = catalog()
            require(id == null || old.profiles.any { it.profile.id == id })
            if (id == old.activeId) return@withLock
            store(old.copy(activeId = id), resetUpdateTimes = true)
            mutableStatus.value = Status()
            restartAutomaticUpdate()
            changes.value++
        }
    }

    suspend fun remove(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val old = catalog()
            val wasActive = old.activeId == id
            store(Catalog(old.profiles.filterNot { it.profile.id == id }, old.activeId?.takeUnless { wasActive }),
                resetUpdateTimes = wasActive)
            if (wasActive) {
                mutableStatus.value = Status()
                restartAutomaticUpdate()
            }
            changes.value++
        }
    }

    suspend fun updateNow(id: String) = update(force = true, id = id)

    private suspend fun update(force: Boolean, id: String? = null) = withContext(Dispatchers.IO) {
        lock.withLock {
            val catalog = catalog()
            if (id != null && id != catalog.activeId) return@withLock
            val stored = catalog.profiles.firstOrNull { it.profile.id == catalog.activeId } ?: return@withLock
            var status = mutableStatus.value
            fun report(value: Status) {
                rememberUpdateTimes(status, value)
                status = value
                mutableStatus.value = value
            }
            val network = upstream()
            if (network == null) {
                val error = R.string.wireguard_ddns_no_address
                report(status.copy(ipv4 = (status.ipv4 ?: RecordStatus()).copy(error = error, providerReply = null)))
                return@withLock
            }
            val ipv6 = ipv6Address(network)?.hostAddress?.substringBefore('%')
            if (ipv6 == null) ipv6Schedule.published = null
            updateRecord(stored, network, null, ipv4Schedule,
                status.ipv4, force)?.let { report(status.copy(ipv4 = it)) }
            if (ipv6 != null) {
                updateRecord(stored, network, ipv6, ipv6Schedule,
                    status.ipv6, force)?.let { report(status.copy(ipv6 = it)) }
            }
        }
    }

    private fun updateRecord(
        stored: StoredProfile, network: Network, ipv6: String?, schedule: UpdateSchedule,
        previous: RecordStatus?, force: Boolean,
    ): RecordStatus? {
        val settings = stored.profile.settings
        val now = SystemClock.elapsedRealtime()
        val networkChanged = schedule.lastNetwork != network
        if (!force && (schedule.blocked || (!networkChanged && now < schedule.nextAttempt))) return null
        if (!force && !networkChanged && ipv6 != null && schedule.published == ipv6) return null

        schedule.lastNetwork = network
        schedule.nextAttempt = now + when {
            ipv6 != null -> 0L
            settings.provider == Provider.NO_IP -> 3_600_000L
            else -> 300_000L
        }
        try {
            val routeClient = http.newBuilder().socketFactory(network.socketFactory)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        val addresses = network.getAllByName(hostname).toList()
                        return if (ipv6 == null) addresses.filterIsInstance<Inet4Address>() else addresses
                    }
                }).build()
            val response = fetch(routeClient, request(settings, credential(stored), ipv6))
            val code = response.substringBefore(' ').substringBefore('\n').trim()
            return when (code) {
                "OK", "good", "nochg" -> {
                    schedule.published = ipv6
                    schedule.blocked = false
                    RecordStatus(updatedAt = System.currentTimeMillis())
                }
                "911" -> throw UpdateError(R.string.wireguard_ddns_failed, true, code)
                "KO", "badauth", "nohost", "badagent", "abuse", "!donator" ->
                    throw UpdateError(R.string.wireguard_ddns_rejected, false, code)
                else -> throw UpdateError(R.string.wireguard_ddns_rejected, false)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: UpdateError) {
            schedule.blocked = !error.retry
            schedule.nextAttempt = now + 30 * 60_000
            return (previous ?: RecordStatus()).copy(error = error.messageId, providerReply = error.reply)
        } catch (_: Exception) {
            return (previous ?: RecordStatus()).copy(error = R.string.wireguard_ddns_failed, providerReply = null)
        }
    }

    fun hasPublicIpv6(): Boolean = upstream()?.let(::ipv6Address) != null

    private fun upstream(): Network? {
        val active = connectivity.activeNetwork
        return (listOfNotNull(active) + connectivity.allNetworks).distinct()
            .mapNotNull { network ->
                val caps = connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) null
                else network to caps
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

    private fun ipv6Address(network: Network): Inet6Address? =
        connectivity.getLinkProperties(network)?.linkAddresses.orEmpty().firstNotNullOfOrNull { link ->
            (link.address as? Inet6Address)?.takeIf {
                (it.address[0].toInt() and 0xe0) == 0x20 && link.flags and (0x01 or 0x08 or 0x20 or 0x40) == 0
            }
        }

    private fun fetch(client: OkHttpClient, request: Request): String = client.newCall(request).execute().use {
        if (it.code == 429 || it.code >= 500) throw UpdateError(R.string.wireguard_ddns_failed, true, "HTTP ${it.code}")
        if (!it.isSuccessful) throw UpdateError(R.string.wireguard_ddns_rejected, false, "HTTP ${it.code}")
        it.peekBody(1024).string().trim()
    }

    private fun binding(settings: Settings) =
        "wireguard-ddns:${settings.provider.name}:${settings.host}:${settings.user}"

    companion object {
        private val HOST_LABEL = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")


        internal fun request(settings: Settings, secret: String, address: String?): Request {
            val builder = Request.Builder().header("User-Agent", "AI-Lamp DDNS Android")
            val url = when (settings.provider) {
                Provider.DUCKDNS -> "https://www.duckdns.org/update".toHttpUrl().newBuilder()
                    .addQueryParameter("domains", settings.host.removeSuffix(".duckdns.org"))
                    .addQueryParameter("token", secret)
                    .addQueryParameter("verbose", "true")
                    .apply { if (address != null) addQueryParameter("ipv6", address) }
                Provider.NO_IP -> {
                    builder.header("Authorization", Credentials.basic(settings.user, secret))
                    "https://dynupdate.no-ip.com/nic/update".toHttpUrl().newBuilder()
                        .addQueryParameter("hostname", settings.host)
                        .apply { if (address != null) addQueryParameter("myip", address) }
                }
                Provider.DESEC -> {
                    builder.header("Authorization", "Token $secret")
                    "https://update.dedyn.io/".toHttpUrl().newBuilder()
                        .addQueryParameter("hostname", settings.host)
                        .apply { if (address != null) addQueryParameter("myipv4", "preserve") }
                        .addQueryParameter("myipv6", address ?: "preserve")
                }
            }
            return builder.url(url.build()).build()
        }
    }
}
