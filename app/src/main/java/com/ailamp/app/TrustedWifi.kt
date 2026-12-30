package com.ailamp.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address

internal class TrustedWifi(context: Context) {
    data class Current(val connected: Boolean = false, val ssid: String? = null, val trusted: Boolean = false)

    private val currentState = MutableStateFlow(Current())
    val current = currentState.asStateFlow()

    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("trusted_wifi", Context.MODE_PRIVATE)
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private data class Connection(val network: Network, val address: Inet4Address)
    private data class Snapshot(val ssid: String, val address: Inet4Address)

    private var lastAttempt: Connection? = null
    private var lastTrusted: Snapshot? = null
    private var knownNetwork: Network? = null
    private var knownSsid: String? = null
    private var lastDiagnostic: String? = null

    init {
        connectivity.registerNetworkCallback(
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),
            object : ConnectivityManager.NetworkCallback() {
                override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                    refreshSsid(retry = false)
                    if (app is AiLampApplication) app.refreshLanAccess()
                }

                override fun onLost(network: Network) {
                    android.util.Log.i("AILampWifi", "Wi-Fi network lost: network=$network")
                    forget(network)
                    if (app is AiLampApplication) app.refreshLanAccess()
                }
            },
        )
    }

    private fun wifiNetwork(): Network? = connectivity.allNetworks.singleOrNull { network ->
        connectivity.getNetworkCapabilities(network)?.let {
            it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        } == true
    }

    private fun connection(network: Network): Connection? =
        connectivity.getLinkProperties(network)?.linkAddresses
            ?.firstNotNullOfOrNull { it.address as? Inet4Address }
            ?.let { Connection(network, it) }

    @Synchronized
    fun refreshSsid(retry: Boolean = true) {
        val network = wifiNetwork()
        if (network != null) refreshSsidFor(network, retry)
        else logState("No unique Wi-Fi network in Android connectivity snapshot")
        publishCurrent()
    }

    @Suppress("DEPRECATION")
    private fun refreshSsidFor(network: Network, retry: Boolean) {
        val current = connection(network) ?: return
        lastTrusted?.takeIf { it.address != current.address }?.let {
            android.util.Log.i("AILampWifi", "Trust snapshot cleared: IPv4 changed from ${it.address.hostAddress} to ${current.address.hostAddress}")
            lastTrusted = null
        }
        if (!retry && lastAttempt == current) return
        val previousSsid = knownSsid.takeIf { knownNetwork == network && lastAttempt == current }
        val read = runCatching { app.getSystemService(WifiManager::class.java)?.connectionInfo?.ssid }
        val ssid = read.getOrNull()?.takeUnless { it == WifiManager.UNKNOWN_SSID }
            ?.removeSurrounding("\"")?.takeIf { it.isNotBlank() }
        if (wifiNetwork() != network || connection(network) != current) return

        lastAttempt = current
        knownNetwork = network
        knownSsid = ssid ?: previousSsid
        if (knownSsid != null) rememberTrust(knownSsid, current.address)
        val result = read.exceptionOrNull()?.javaClass?.simpleName ?: if (ssid == null) "unavailable" else "available"
        val source = when {
            ssid != null -> "live"
            previousSsid != null -> "connection-cache"
            ssidFor(network) != null -> "ipv4-snapshot"
            else -> "none"
        }
        logState("network=$network ipv4=${current.address.hostAddress} ssidRead=$result source=$source trusted=${allows(network)}")
    }

    private fun logState(message: String) {
        if (message == lastDiagnostic) return
        lastDiagnostic = message
        android.util.Log.i("AILampWifi", message)
    }

    private fun rememberTrust(ssid: String?, address: Inet4Address) {
        lastTrusted = ssid?.takeIf { it in names() }?.let { Snapshot(it, address) }
    }

    @Synchronized
    private fun forget(network: Network) {
        if (lastAttempt?.network == network) lastAttempt = null
        if (knownNetwork == network) {
            knownNetwork = null
            knownSsid = null
        }
        publishCurrent()
    }

    private fun publishCurrent() {
        val network = wifiNetwork()
        val ssid = network?.let(::ssidFor)
        currentState.value = Current(network != null, ssid, ssid != null && ssid in names())
    }

    @Synchronized
    fun currentSsid(): String? {
        val network = wifiNetwork() ?: return null
        return ssidFor(network)
    }

    private fun ssidFor(network: Network): String? {
        val current = connection(network) ?: return null
        val cachedSsid = knownSsid.takeIf { knownNetwork == network && lastAttempt == current }
        // Android can replace its Network object before we can read the SSID again.
        return cachedSsid ?: lastTrusted?.takeIf { it.address == current.address }?.ssid
    }

    fun names(): Set<String> = preferences.getStringSet("ssids", emptySet()).orEmpty().toSet()

    @Synchronized
    fun allows(network: Network): Boolean =
        network == wifiNetwork() && ssidFor(network)?.let { it in names() } == true

    fun allowsCurrent(): Boolean = currentSsid()?.let { it in names() } == true

    @Synchronized
    fun setCurrentTrusted(ssid: String, trusted: Boolean) {
        refreshSsid()
        if (currentSsid() != ssid) return
        val saved = names()
        preferences.edit().putStringSet("ssids", if (trusted) saved + ssid else saved - ssid).apply()
        if (!trusted && lastTrusted?.ssid == ssid) lastTrusted = null
        if (trusted && knownSsid == ssid && knownNetwork == wifiNetwork()) {
            knownNetwork?.let(::connection)?.let { rememberTrust(ssid, it.address) }
        }
        android.util.Log.i("AILampWifi", "User changed current Wi-Fi trust: trusted=$trusted")
        publishCurrent()
    }
}
