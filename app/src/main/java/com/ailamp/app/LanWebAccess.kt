package com.ailamp.app

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.chaquo.python.Python
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.net.Inet4Address
import vn.unlimit.softether.SoftEtherVpnService

internal class LanWebAccess(private val app: AiLampApplication) {
    data class Status(val url: String? = null, val failed: Boolean = false, val browserUrl: String? = null, val wireGuardUrl: String? = null)
    private data class Binding(
        val network: Network?, val address: String, val prefixLength: Int, val upstreamPort: Int,
        val allowBrowser: Boolean,
    )
    private data class WireGuardBinding(val address: String, val server: Boolean)

    private val preferences = app.getSharedPreferences("lan_web_access", 0)
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val updates = Channel<Unit>(Channel.CONFLATED)
    private val mutableStatus = MutableStateFlow(Status())
    val status = mutableStatus.asStateFlow()
    fun localAddress(): String? = privateBindings(requireTrustedWifi = false).firstOrNull()?.address

    fun discoveryNetworks(): List<RemoteDiscovery.Scope> {
        val manager = connectivity ?: return emptyList()
        val local = privateBindings().mapNotNull { binding ->
            binding.network?.let { RemoteDiscovery.Scope(it, binding.address, binding.prefixLength) }
        }
        val softEther = softEtherBinding()
        val vpn = wireGuardBinding()?.network ?: softEther?.network ?: manager.activeNetwork?.takeIf {
            manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
        val vpnScopes = if (vpn == null) emptyList() else {
            manager.getLinkProperties(vpn)?.routes.orEmpty().mapNotNull { route ->
                val destination = route.destination
                val address = destination.address as? Inet4Address ?: return@mapNotNull null
                val host = address.hostAddress ?: return@mapNotNull null
                if (destination.prefixLength < 24 || RemoteAgentClient.parseAddress(host) == null)
                    return@mapNotNull null
                RemoteDiscovery.Scope(vpn, host, destination.prefixLength, isVpn = true)
            }.distinct()
        }
        val connectedSubnet = softEther?.let { binding ->
            binding.network?.let { RemoteDiscovery.Scope(it, binding.address, binding.prefixLength, isVpn = true) }
        }
        return listOfNotNull(connectedSubnet) + local + vpnScopes.filterNot { route ->
            connectedSubnet?.let { it.prefix == route.prefix && it.contains(route.address) } == true
        }
    }
    @Volatile private var wireGuardAccess: WireGuardBinding? = null
    @Volatile private var softEtherAddress: String? = null
    private fun networkCallback() = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = refresh()
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = refresh()
    }

    init {
        preferences.edit().remove("password").remove("enabled").remove("allow_browser").apply()
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            var bound = emptyList<Binding>()
            for (event in updates) {
                try {
                    app.groupRegistry.networkChanged(discoveryNetworks())
                    val target = desiredBindings()
                    if (target == bound && !mutableStatus.value.failed) continue
                    android.util.Log.i("AILampLanWeb", "Updating WebUI listener port=$PORT " +
                        "previous=${bound.map { it.address }} target=${target.map { it.address }}")
                    mutableStatus.value = Status()
                    if (target.isEmpty()) {
                        if (Python.isStarted()) Python.getInstance().getModule("lan_web_proxy").callAttr("configure")
                        bound = emptyList()
                    } else {
                        AgentBackgroundService.initializePython(app)
                        app.remoteAgentManagement.initialize()
                        val url = Python.getInstance().getModule("lan_web_proxy").callAttr(
                            "configure_json", org.json.JSONArray().apply {
                                target.forEach { put(org.json.JSONArray().put(it.address).put(it.prefixLength).put(it.allowBrowser)) }
                            }.toString(), target.first().upstreamPort, PORT,
                        ).toString()
                        android.util.Log.i("AILampLanWeb", "WebUI listening: port=$PORT addresses=${target.map { it.address }}")
                        bound = target
                        if (desiredBindings() == target) {
                            val browserUrl = target.firstOrNull { it.allowBrowser }?.let {
                                "http://${it.address}:$PORT/webui/"
                            }
                            val wireGuardUrl = target.firstOrNull { isWireGuardAddress(it.address) }?.let {
                                "http://${it.address}:$PORT/webui/"
                            }
                            mutableStatus.value = Status(url = url, browserUrl = browserUrl, wireGuardUrl = wireGuardUrl)
                            app.groupRegistry.announce()
                        } else refresh()
                    }
                } catch (error: Exception) {
                    android.util.Log.w("AILampLanWeb", "Could not configure LAN WebUI", error)
                    bound = emptyList()
                    mutableStatus.value = Status(failed = true)
                }
            }
        }
        connectivity?.registerDefaultNetworkCallback(networkCallback())
        connectivity?.registerNetworkCallback(
            NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN).build(),
            networkCallback(),
        )
        SoftEtherVpnService.addStateListener { state, address ->
            softEtherAddress = address.takeIf {
                state == SoftEtherVpnService.STATE_CONNECTED && it.isNotBlank()
            }
            refresh()
        }
        refresh()
    }

    fun isWireGuardAddress(address: String): Boolean = wireGuardAccess?.address == address

    fun setWireGuardAccess(address: String?, server: Boolean) {
        wireGuardAccess = address?.let { WireGuardBinding(it, server) }
        refresh()
    }

    private fun desiredBindings(): List<Binding> {
        val tunnel = wireGuardBinding()
        return (privateBindings() + listOfNotNull(tunnel, softEtherBinding()))
            .distinctBy { it.address }
    }

    private fun wireGuardBinding(profile: WireGuardBinding? = wireGuardAccess): Binding? {
        val address = profile?.address ?: return null
        val manager = connectivity ?: return null
        val networks = listOfNotNull(manager.activeNetwork) + manager.allNetworks
        val network = networks.firstOrNull {
            manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true &&
                manager.getLinkProperties(it)?.linkAddresses?.any { link -> link.address.hostAddress == address } == true
        } ?: return null
        return Binding(network, address, AgentWireGuard.SUBNET_PREFIX, app.gatewayPorts.webUi,
            allowBrowser = profile.server)
    }

    fun refresh() {
        updates.trySend(Unit)
    }

    private fun privateBindings(requireTrustedWifi: Boolean = true): List<Binding> {
        val manager = connectivity ?: return emptyList()
        val networks = (listOfNotNull(manager.activeNetwork) + manager.allNetworks).distinct()
        return networks.mapNotNull { network ->
            val caps = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (requireTrustedWifi && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !app.trustedWifi.allows(network)) return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                  caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) null
            else bindingFor(manager, network, allowBrowser = requireTrustedWifi)
        }
    }

    private fun softEtherBinding(): Binding? {
        val address = softEtherAddress ?: return null
        val manager = connectivity ?: return null
        val networks = listOfNotNull(manager.activeNetwork) + manager.allNetworks
        return networks.firstNotNullOfOrNull { network ->
            val caps = manager.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) bindingFor(manager, network, address)
            else null
        }
    }

    private fun bindingFor(manager: ConnectivityManager, network: Network, expectedAddress: String? = null,
                           allowBrowser: Boolean = false): Binding? {
        return manager.getLinkProperties(network)?.linkAddresses?.firstNotNullOfOrNull { link ->
            val address = link.address as? Inet4Address ?: return@firstNotNullOfOrNull null
            val host = address.hostAddress ?: return@firstNotNullOfOrNull null
            if (expectedAddress != null && host != expectedAddress) return@firstNotNullOfOrNull null
            val bytes = address.address
            val first = bytes[0].toInt() and 255
            val second = bytes[1].toInt() and 255
            val privatePrefix = when {
                first == 10 -> 8
                first == 172 && second in 16..31 -> 12
                first == 192 && second == 168 -> 16
                else -> return@firstNotNullOfOrNull null
            }
            if (link.prefixLength < privatePrefix) return@firstNotNullOfOrNull null
            Binding(network, host, link.prefixLength, app.gatewayPorts.webUi, allowBrowser)
        }
    }

    companion object {
        const val PORT = 8768
    }
}
