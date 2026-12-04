package com.ailamp.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal object SmbDiscovery {
    data class Device(val name: String, val host: String, val port: Int)

    suspend fun find(context: Context): List<Device> = coroutineScope {
        val wifi = context.getSystemService(WifiManager::class.java)
        val lock = wifi?.createMulticastLock("ailamp-smb-discovery")?.apply {
            setReferenceCounted(false)
            acquire()
        }
        try {
            val windows = async(Dispatchers.IO) { discoverWindows(context) }
            val advertised = discoverSmb(context)
            val addresses = linkedMapOf<Pair<String, Int>, Device>()
            for (device in windows.await() + advertised) {
                addresses[device.host to device.port] = device
            }
            addresses.values.sortedBy { it.name.lowercase() }
        } finally {
            lock?.release()
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun discoverSmb(context: Context): List<Device> {
        val manager = context.getSystemService(NsdManager::class.java) ?: return emptyList()
        val found = ConcurrentHashMap<String, Device>()
        val pending = ArrayDeque<NsdServiceInfo>()
        val seen = mutableSetOf<String>()
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var running = true
        var resolving = false

        fun resolveNext() {
            if (!running || resolving || pending.isEmpty()) return
            val service = pending.removeFirst()
            resolving = true
            val listener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, error: Int) = finish()

                override fun onServiceResolved(info: NsdServiceInfo) {
                    handler.post {
                        if (running) {
                            val host = info.host?.hostAddress
                            if (!host.isNullOrBlank() && info.port in 1..65535) {
                                found[info.serviceName] = Device(info.serviceName, host, info.port)
                            }
                        }
                    }
                    finish()
                }

                private fun finish() {
                    handler.post {
                        resolving = false
                        resolveNext()
                    }
                }
            }
            try {
                manager.resolveService(service, listener)
            } catch (_: IllegalArgumentException) {
                resolving = false
                resolveNext()
            }
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, code: Int) = Unit
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
            override fun onServiceLost(service: NsdServiceInfo) = Unit
            override fun onServiceFound(service: NsdServiceInfo) {
                handler.post {
                    if (running && seen.add(service.serviceName) && seen.size <= 64) {
                        pending.addLast(service)
                        resolveNext()
                    }
                }
            }
        }
        manager.discoverServices("_smb._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
        try {
            delay(4_000)
        } finally {
            running = false
            pending.clear()
            try {
                manager.stopServiceDiscovery(listener)
            } catch (_: IllegalArgumentException) {
                // Discovery may have already stopped.
            }
        }
        return found.values.toList()
    }

    @Suppress("DEPRECATION")
    private fun discoverWindows(context: Context): List<Device> {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val network = connectivity.allNetworks.firstOrNull {
            val properties = connectivity.getNetworkCapabilities(it)
            properties?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
                properties?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
        } ?: return emptyList()
        val id = "urn:uuid:" + UUID.randomUUID()
        val probe = """
            <s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope"
                xmlns:a="http://schemas.xmlsoap.org/ws/2004/08/addressing"
                xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery"
                xmlns:p="http://schemas.microsoft.com/windows/pub/2005/07">
              <s:Header>
                <a:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</a:Action>
                <a:MessageID>$id</a:MessageID>
                <a:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</a:To>
              </s:Header>
              <s:Body><d:Probe><d:Types>p:Computer</d:Types></d:Probe></s:Body>
            </s:Envelope>
        """.trimIndent().encodeToByteArray()
        val devices = linkedMapOf<String, Device>()
        try {
            DatagramSocket().use { socket ->
                network.bindSocket(socket)
                socket.soTimeout = 400
                val request = DatagramPacket(probe, probe.size, InetAddress.getByName("239.255.255.250"), 3702)
                socket.send(request)
                val response = DatagramPacket(ByteArray(16_384), 16_384)
                val started = android.os.SystemClock.elapsedRealtime()
                var repeated = false
                while (android.os.SystemClock.elapsedRealtime() - started < 3_300 && devices.size < 64) {
                    if (!repeated && android.os.SystemClock.elapsedRealtime() - started >= 400) {
                        socket.send(request)
                        repeated = true
                    }
                    try {
                        response.length = response.data.size
                        socket.receive(response)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    val message = response.data.decodeToString(0, response.length)
                    if (!message.contains("ProbeMatches") || !message.contains(id)) continue
                    val host = response.address.hostAddress ?: continue
                    val name = COMPUTER_NAME.find(message)?.groupValues?.get(1)?.trim().orEmpty().take(100)
                    devices[host] = Device(name.ifBlank { host }, host, 445)
                }
            }
        } catch (_: java.io.IOException) {
            // Wi-Fi can leave while the picker is open. Keep any responses already received.
        }
        return devices.values.toList()
    }

    private val COMPUTER_NAME = Regex("""<(?:[\w.-]+:)?Computer(?:\s[^>]*)?>([^<]+)</""")
}
