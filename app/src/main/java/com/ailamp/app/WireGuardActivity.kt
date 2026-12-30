package com.ailamp.app

import android.graphics.BitmapFactory
import android.net.VpnService
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.chaquo.python.Python
import com.wireguard.config.Config
import com.wireguard.config.InetEndpoint
import org.json.JSONObject
import java.net.Inet6Address
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class WireGuardActivity : AppCompatActivity() {
    private val app get() = application as AiLampApplication
    private val wireGuard get() = app.wireGuard
    private lateinit var listener: AgentWireGuard.ListenerProfile
    private var client: Config? = null
    private val managedClientId get() = intent.getStringExtra(EXTRA_CLIENT_ID)
    private val screenMode get() = if (intent.getBooleanExtra(EXTRA_SERVER, false))
        AgentWireGuard.Mode.LISTEN else AgentWireGuard.Mode.CONNECT
    private var busy = false
    private var pendingConfig: Pair<AgentWireGuard.Mode, Config>? = null
    private var pendingExport: String? = null

    private lateinit var clientForm: LinearLayout
    private lateinit var listenerForm: LinearLayout
    private lateinit var endpoint: EditText
    private lateinit var port: EditText
    private lateinit var devices: Spinner
    private lateinit var addDevice: Button
    private lateinit var removeDevice: Button
    private lateinit var exportDevice: Button
    private lateinit var showQr: Button
    private lateinit var editor: AlertDialog
    private var clientName: EditText? = null
    private lateinit var clientSummary: TextView
    private lateinit var status: TextView
    private lateinit var webAddress: TextView
    private lateinit var connection: Button

    private val permission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = pendingConfig
        pendingConfig = null
        if (result.resultCode == RESULT_OK && request != null) start(request)
        else {
            busy = false
            render()
        }
    }

    private val importFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) work(R.string.wireguard_bad_config) {
            val parsed = withContext(Dispatchers.IO) {
                val input = requireNotNull(contentResolver.openInputStream(uri))
                input.use {
                    val bytes = ByteArray(AgentWireGuard.MAX_CONFIG_SIZE + 1)
                    var size = 0
                    while (size < bytes.size) {
                        val count = it.read(bytes, size, bytes.size - size)
                        if (count < 0) break
                        size += count
                    }
                    require(size <= AgentWireGuard.MAX_CONFIG_SIZE)
                    AgentWireGuard.parse(String(bytes, 0, size, Charsets.UTF_8)).also(wireGuard::saveClient)
                }
            }
            client = parsed
        }
    }

    private val exportFile = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val config = pendingExport
        pendingExport = null
        if (uri != null && config != null) work {
            withContext(Dispatchers.IO) {
                requireNotNull(contentResolver.openOutputStream(uri)).use { it.write(config.toByteArray(Charsets.UTF_8)) }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_AILamp_VpnDialog)
        super.onCreate(savedInstanceState)
        try {
            listener = wireGuard.readListener()
            client = managedClientId?.let { id -> wireGuard.clientProfiles().firstOrNull { it.id == id }?.config }
                ?: if (managedClientId == null) wireGuard.readClient() else null
        } catch (_: Exception) {
            AlertDialog.Builder(this).setMessage(R.string.wireguard_failed)
                .setPositiveButton(android.R.string.ok) { _, _ -> finish() }
                .setOnCancelListener { finish() }.show()
            return
        }

        val root = column().apply { setPadding(dp(16), dp(8), dp(16), dp(8)) }
        val managed = findManagedClient()
        clientForm = column()
        if (managed != null) {
            clientName = EditText(this).apply {
                setSingleLine()
                setHint(R.string.remote_name)
                filters = arrayOf(android.text.InputFilter.LengthFilter(120))
                setText(managed.name)
            }.also(clientForm::addView)
        }
        clientSummary = TextView(this).apply { setTextIsSelectable(true) }
        clientForm.addView(clientSummary)
        if (managedClientId == null) {
            clientForm.addView(button(R.string.wireguard_import) { importFile.launch(arrayOf("*/*")) })
            clientForm.addView(button(R.string.wireguard_paste) { pasteConfig() })
        }
        root.addView(clientForm)
        listenerForm = column()
        listenerForm.addView(TextView(this).apply {
            text = getString(R.string.wireguard_server_address, AgentWireGuard.SERVER_IP)
        })
        port = EditText(this).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_NUMBER
            setHint(R.string.wireguard_port)
            setText(listener.port.toString())
        }
        endpoint = EditText(this).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setHint(R.string.wireguard_endpoint)
            val stored = listener.endpoint
            val host = runCatching { InetEndpoint.parse(stored).toString().substringBeforeLast(':') }
                .getOrDefault(stored).removeSurrounding("[", "]")
            setText(host.ifBlank { app.lanWebAccess.localAddress().orEmpty() })
        }
        listenerForm.addView(TextView(this).apply { setText(R.string.wireguard_port) })
        listenerForm.addView(port)
        listenerForm.addView(TextView(this).apply { setText(R.string.wireguard_endpoint) })
        listenerForm.addView(endpoint)
        val ddnsHost = wireGuard.ddns.settings()?.host
        endpoint.isVisible = ddnsHost == null
        if (ddnsHost != null) listenerForm.addView(TextView(this).apply {
            text = ddnsHost
            setTextIsSelectable(true)
        })
        listenerForm.addView(LinearLayout(this).apply {
            isVisible = ddnsHost == null
            addView(button(R.string.wireguard_use_ipv4) { fillLocalAddress(ipv6 = false) },
                LinearLayout.LayoutParams(0, -2, 1f))
            addView(button(R.string.wireguard_use_ipv6) { fillLocalAddress(ipv6 = true) },
                LinearLayout.LayoutParams(0, -2, 1f))
        })
        listenerForm.addView(TextView(this).apply {
            setText(R.string.wireguard_endpoint_hint)
            isVisible = ddnsHost == null
        })
        webAddress = TextView(this).apply { setTextIsSelectable(true) }
        listenerForm.addView(webAddress)
        devices = Spinner(this).apply { contentDescription = getString(R.string.wireguard_devices) }
        listenerForm.addView(TextView(this).apply { setText(R.string.wireguard_devices) })
        listenerForm.addView(devices)
        addDevice = button(R.string.wireguard_add_device) { addPeer() }
        removeDevice = button(R.string.wireguard_remove_device) { removePeer() }
        exportDevice = button(R.string.wireguard_export) { exportPeer(false) }
        showQr = button(R.string.wireguard_qr) { exportPeer(true) }
        for (view in listOf(addDevice, removeDevice, exportDevice, showQr)) listenerForm.addView(view)
        root.addView(listenerForm)
        status = TextView(this).apply {
            setTextIsSelectable(true)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        root.addView(status)
        connection = button(R.string.remote_vpn_connect) { changeConnection() }
        root.addView(connection)
        val server = screenMode == AgentWireGuard.Mode.LISTEN
        val builder = AlertDialog.Builder(this)
            .setTitle(if (server) R.string.wireguard_server_title else R.string.wireguard_client_title)
            .setView(ScrollView(this).apply { addView(root) })
            .setNegativeButton(R.string.cancel, null)
        if (server || managed != null) builder.setPositiveButton(R.string.remote_save, null)
        if ((server && wireGuard.hasListener()) || managed != null) {
            builder.setNeutralButton(R.string.remote_delete, null)
        }
        editor = builder.create()
        editor.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        editor.setOnDismissListener { finish() }
        editor.show()
        editor.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        editor.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            if (server) work(R.string.wireguard_bad_endpoint) {
                saveListenerFields()
                editor.dismiss()
            }
            else saveClientName()
        }
        editor.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            if (server) removeServer() else removeClient()
        }
        updateDevices()
        render()
        lifecycleScope.launch { wireGuard.activeMode.collect { render() } }
        lifecycleScope.launch { wireGuard.handshake.collect { render() } }
        lifecycleScope.launch { wireGuard.error.collect { render() } }
        lifecycleScope.launch { app.lanWebAccess.status.collect { render() } }
    }

    private fun render() {
        val active = wireGuard.activeMode.value
        val listen = screenMode == AgentWireGuard.Mode.LISTEN
        val canEdit = active == null && !busy
        clientForm.isVisible = !listen
        listenerForm.isVisible = listen
        for (i in 0 until clientForm.childCount) {
            val child = clientForm.getChildAt(i)
            if (child != clientSummary) child.isEnabled = canEdit
        }
        val managed = findManagedClient()
        clientSummary.text = managed?.endpoint ?: client?.let {
            getString(R.string.wireguard_imported, it.peers.size)
        } ?: getString(R.string.wireguard_no_config)
        port.isEnabled = canEdit
        endpoint.isEnabled = !busy
        editor.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = if (listen) !busy else canEdit
        editor.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled = canEdit
        addDevice.isEnabled = !busy && active != AgentWireGuard.Mode.CONNECT
        removeDevice.isEnabled = !busy && active != AgentWireGuard.Mode.CONNECT && listener.devices.isNotEmpty()
        showQr.isEnabled = !busy && listener.devices.any { it.deviceId.isEmpty() }
        showQr.isVisible = listener.devices.any { it.deviceId.isEmpty() }
        exportDevice.isVisible = showQr.isVisible
        exportDevice.isEnabled = showQr.isEnabled
        val web = app.lanWebAccess.status.value
        webAddress.isVisible = active == AgentWireGuard.Mode.LISTEN
        if (webAddress.isVisible) {
            webAddress.text = when {
                web.wireGuardUrl != null ->
                    getString(R.string.lan_web_access_address, web.wireGuardUrl)
                web.failed -> getString(R.string.lan_web_access_failed)
                else -> getString(R.string.wireguard_web_starting)
            }
        }
        connection.isEnabled = !busy && (active == null || active == screenMode)
        connection.setText(if (active != null) R.string.remote_vpn_disconnect else R.string.remote_vpn_connect)
        status.setText(when {
            busy -> R.string.wireguard_working
            active == AgentWireGuard.Mode.LISTEN -> R.string.wireguard_active
            active != null && wireGuard.handshake.value -> R.string.wireguard_active
            active != null -> R.string.wireguard_waiting_handshake
            else -> R.string.wireguard_inactive
        })
        if (active == null && !busy) wireGuard.error.value?.let {
            status.text = "${getString(R.string.wireguard_failed)}\n$it"
        }
    }

    private fun saveListenerFields() {
        val number = port.text.toString().toIntOrNull()?.takeIf { it in 1024..65535 }
            ?: throw IllegalArgumentException()
        val updated = listener.copy(port = number,
            endpoint = if (wireGuard.ddns.settings() == null) serverEndpoint(number) else listener.endpoint)
        if (updated != listener || !wireGuard.hasListener()) {
            wireGuard.saveListener(updated)
            listener = updated
        }
    }

    private fun advertisedEndpoint(): String =
        wireGuard.ddns.settings()?.let { "${it.host}:${listener.port}" } ?: listener.endpoint

    private fun serverEndpoint(port: Int): String {
        val host = endpoint.text.toString().trim().removeSurrounding("[", "]")
        if (host.isEmpty()) return ""
        val address = if (':' in host) "[$host]" else host
        return InetEndpoint.parse("$address:$port").toString()
    }

    private fun fillLocalAddress(ipv6: Boolean) {
        val manager = getSystemService(ConnectivityManager::class.java)
        val networks = (listOfNotNull(manager.activeNetwork) + manager.allNetworks).distinct()
        val addresses = networks.flatMap { network ->
            val caps = manager.getNetworkCapabilities(network)
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) emptyList()
            else manager.getLinkProperties(network)?.linkAddresses.orEmpty().map { it.address }
        }
        val address = addresses.firstOrNull {
            (it is Inet6Address) == ipv6 && !it.isAnyLocalAddress && !it.isLoopbackAddress &&
                !it.isLinkLocalAddress && !it.isMulticastAddress
        }
        if (address == null) message(R.string.wireguard_no_local_address)
        else endpoint.setText(address.hostAddress?.substringBefore('%'))
    }

    private fun changeConnection() {
        if (wireGuard.activeMode.value != null) {
            work { wireGuard.stop() }
            return
        }
        val libraryAbi = applicationInfo.nativeLibraryDir.substringAfterLast('/')
        if (Build.HARDWARE == "ranchu" && Build.SUPPORTED_ABIS.firstOrNull()?.startsWith("x86") == true &&
            libraryAbi.startsWith("arm")) {
            message(R.string.wireguard_native_arm_required)
            return
        }
        if (AgentVpn.active) {
            message(R.string.wireguard_stop_softether)
            return
        }
        val mode = screenMode
        val config = if (mode == AgentWireGuard.Mode.CONNECT) {
            client ?: return message(R.string.wireguard_no_config)
        } else {
            try {
                saveListenerFields()
                listener.serverConfig()
            } catch (_: Exception) {
                return message(R.string.wireguard_bad_config)
            }
        }
        val request = mode to config
        val grant = VpnService.prepare(this)
        if (grant == null) start(request)
        else {
            pendingConfig = request
            busy = true
            render()
            permission.launch(grant)
        }
    }

    private fun start(request: Pair<AgentWireGuard.Mode, Config>) = work {
        wireGuard.start(request.first, request.second)
    }

    private fun pasteConfig() {
        val field = EditText(this).apply {
            minLines = 5
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            gravity = Gravity.TOP
        }
        AlertDialog.Builder(this).setTitle(R.string.wireguard_paste).setView(field)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val source = field.text.toString()
                field.text.clear()
                work(R.string.wireguard_bad_config) {
                    client = withContext(Dispatchers.IO) {
                        AgentWireGuard.parse(source).also(wireGuard::saveClient)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun updateDevices(selected: Int = 0) {
        devices.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, listener.devices.map { it.name })
            .apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        devices.setSelection(selected)
    }

    private fun addPeer() {
        work {
            val devices = app.groupRegistry.refresh(force = true).filter { it.reachable }.map { it.device }
            if (devices.isEmpty()) return@work message(R.string.wireguard_no_group_devices)
            AlertDialog.Builder(this).setTitle(R.string.wireguard_add_device)
                .setItems(devices.map { it.name }.toTypedArray()) { _, index ->
                    val address = runCatching { saveListenerFields(); advertisedEndpoint() }.getOrNull()
                    if (address.isNullOrBlank()) message(R.string.wireguard_bad_endpoint)
                    else provision(devices[index], address)
                }.setNegativeButton(android.R.string.cancel, null).show()
        }
    }

    private fun provision(device: RemoteAgentClient.Device, address: String) = work {
        val updated = withContext(Dispatchers.IO) {
            val client = RemoteAgentClient(this@WireGuardActivity)
            val session = client.connect(device, verifyServer = true, exchangeFamily = false)
            try {
                val key = session.wireGuardKey()
                val profile = wireGuard.readListener().withPeer(device.id, device.name, key)
                val peer = profile.devices.first { it.deviceId == device.id }
                val serverKey = com.wireguard.crypto.KeyPair(com.wireguard.crypto.Key.fromBase64(profile.privateKey))
                    .publicKey.toBase64()
                session.installWireGuardProfile(JSONObject().put("client_key", key).put("public_key", serverKey)
                    .put("endpoint", address).put("octet", peer.octet).put("name", "WireGuard · ${Build.MODEL}"))
                wireGuard.applyListener(profile)
                profile
            } finally {
                runCatching { session.close() }
            }
        }
        listener = updated
        updateDevices(listener.devices.indexOfFirst { it.deviceId == device.id })
        android.widget.Toast.makeText(this, getString(R.string.wireguard_profile_sent, device.name),
            android.widget.Toast.LENGTH_LONG).show()
    }

    private fun removePeer() {
        val peer = listener.devices.getOrNull(devices.selectedItemPosition) ?: return
        AlertDialog.Builder(this).setMessage(getString(R.string.wireguard_confirm_remove, peer.name))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                work {
                    saveListenerFields()
                    listener = listener.copy(devices = listener.devices - peer)
                    wireGuard.applyListener(listener)
                    updateDevices()
                }
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun exportPeer(qr: Boolean) {
        val peer = listener.devices.getOrNull(devices.selectedItemPosition) ?: return
        if (peer.deviceId.isNotEmpty()) return
        val config = try {
            saveListenerFields()
            listener.copy(endpoint = advertisedEndpoint()).deviceConfig(peer)
        } catch (_: Exception) {
            return message(R.string.wireguard_bad_endpoint)
        }
        AlertDialog.Builder(this)
            .setTitle(if (qr) R.string.wireguard_qr else R.string.wireguard_export)
            .setMessage(R.string.wireguard_share_secret)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (qr) displayQr(config)
                else {
                    pendingExport = config
                    exportFile.launch("ai-lamp-${peer.octet}.conf")
                }
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun displayQr(config: String) = work {
        val bitmap = withContext(Dispatchers.IO) {
            AgentBackgroundService.initializePython(app)
            val image = Python.getInstance().getModule("lan_web_proxy").callAttr("qr_png", config).toString()
            val bytes = Base64.decode(image, Base64.DEFAULT)
            requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        }
        val view = ImageView(this).apply {
            setImageBitmap(bitmap)
            adjustViewBounds = true
            contentDescription = getString(R.string.wireguard_qr)
        }
        AlertDialog.Builder(this).setTitle(R.string.wireguard_qr).setView(view)
            .setPositiveButton(android.R.string.ok, null).show()
    }

    private fun work(errorText: Int = R.string.wireguard_failed, action: suspend () -> Unit) {
        busy = true
        render()
        lifecycleScope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message(errorText)
            } finally {
                busy = false
                render()
            }
        }
    }

    private fun message(text: Int) {
        AlertDialog.Builder(this).setMessage(text).setPositiveButton(android.R.string.ok, null).show()
    }

    private fun findManagedClient() = managedClientId?.let { id ->
        wireGuard.clientProfiles().firstOrNull { it.id == id }
    }

    private fun saveClientName() {
        val id = managedClientId ?: return
        val field = clientName ?: return
        val label = field.text.toString().trim()
        if (label.isEmpty()) {
            field.error = getString(R.string.remote_name)
            return
        }
        work {
            wireGuard.renameClient(id, label)
            editor.dismiss()
        }
    }

    override fun onDestroy() {
        if (::editor.isInitialized) {
            editor.setOnDismissListener(null)
            editor.dismiss()
        }
        super.onDestroy()
    }

    private fun removeClient() {
        val id = managedClientId ?: return
        AlertDialog.Builder(this).setMessage(R.string.wireguard_remove_client)
            .setPositiveButton(android.R.string.ok) { _, _ -> work {
                    wireGuard.removeClient(id)
                    editor.dismiss()
                } }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun removeServer() {
        AlertDialog.Builder(this).setMessage(R.string.wireguard_remove_server)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                work {
                    wireGuard.removeListener()
                    if (AgentVpn.preferredProfile(this) == AgentWireGuard.SERVER_PROFILE) AgentVpn.selectProfile(this, "")
                    editor.dismiss()
                }
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    companion object {
        const val EXTRA_SERVER = "wireguard_server"
        const val EXTRA_CLIENT_ID = "wireguard_client_id"
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun button(label: Int, action: () -> Unit) = Button(this).apply {
        setText(label)
        setOnClickListener { action() }
    }
}
