package com.ailamp.app

import android.graphics.BitmapFactory
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.chaquo.python.Python
import com.wireguard.config.Config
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
    private var busy = false
    private var pendingConfig: Pair<AgentWireGuard.Mode, Config>? = null
    private var pendingExport: String? = null

    private lateinit var modes: RadioGroup
    private lateinit var clientForm: LinearLayout
    private lateinit var listenerForm: LinearLayout
    private lateinit var endpoint: EditText
    private lateinit var port: EditText
    private lateinit var webAccess: SwitchCompat
    private lateinit var devices: Spinner
    private lateinit var addDevice: Button
    private lateinit var removeDevice: Button
    private lateinit var exportDevice: Button
    private lateinit var showQr: Button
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
        super.onCreate(savedInstanceState)
        try {
            listener = wireGuard.readListener()
            client = wireGuard.readClient()
        } catch (_: Exception) {
            AlertDialog.Builder(this).setMessage(R.string.wireguard_failed)
                .setPositiveButton(android.R.string.ok) { _, _ -> finish() }
                .setOnCancelListener { finish() }.show()
            return
        }

        val root = column().apply { setPadding(dp(20), dp(12), dp(20), dp(24)) }
        root.addView(button(R.string.wireguard_back) { finish() })
        root.addView(TextView(this).apply { text = "WireGuard"; textSize = 26f })
        modes = RadioGroup(this)
        val connect = RadioButton(this).apply {
            id = View.generateViewId()
            setText(R.string.wireguard_connect_mode)
        }
        val listen = RadioButton(this).apply {
            id = View.generateViewId()
            setText(R.string.wireguard_listen_mode)
        }
        modes.addView(connect)
        modes.addView(listen)
        modes.check(if ((wireGuard.activeMode.value ?: wireGuard.selectedMode) == AgentWireGuard.Mode.CONNECT) connect.id else listen.id)
        modes.setOnCheckedChangeListener { _, id ->
            wireGuard.selectedMode = if (id == connect.id) AgentWireGuard.Mode.CONNECT else AgentWireGuard.Mode.LISTEN
            render()
        }
        root.addView(modes)
        clientForm = column()
        clientSummary = TextView(this)
        clientForm.addView(clientSummary)
        clientForm.addView(button(R.string.wireguard_import) { importFile.launch(arrayOf("*/*")) })
        clientForm.addView(button(R.string.wireguard_paste) { pasteConfig() })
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
            setText(listener.endpoint.ifBlank {
                app.lanWebAccess.localAddress()?.let { "$it:${listener.port}" }.orEmpty()
            })
        }
        listenerForm.addView(TextView(this).apply { setText(R.string.wireguard_port) })
        listenerForm.addView(port)
        listenerForm.addView(TextView(this).apply { setText(R.string.wireguard_endpoint) })
        listenerForm.addView(endpoint)
        listenerForm.addView(TextView(this).apply { setText(R.string.wireguard_endpoint_hint) })
        webAccess = SwitchCompat(this).apply {
            setText(R.string.wireguard_web_access)
            isChecked = listener.webAccess
        }
        listenerForm.addView(webAccess)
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
        status = TextView(this).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        root.addView(status)
        connection = button(R.string.wireguard_start) { changeConnection() }
        root.addView(connection)
        setContentView(ScrollView(this).apply { addView(root) })
        updateDevices()
        render()
        lifecycleScope.launch { wireGuard.activeMode.collect { render() } }
        lifecycleScope.launch { app.lanWebAccess.status.collect { render() } }
    }

    override fun onPause() {
        super.onPause()
        if (::listener.isInitialized && ::endpoint.isInitialized && wireGuard.activeMode.value == null) {
            runCatching { saveListenerFields() }
        }
    }

    private fun render() {
        val active = wireGuard.activeMode.value
        val listen = (active ?: wireGuard.selectedMode) == AgentWireGuard.Mode.LISTEN
        val canEdit = active == null && !busy
        for (i in 0 until modes.childCount) modes.getChildAt(i).isEnabled = canEdit
        clientForm.isVisible = !listen
        listenerForm.isVisible = listen
        for (i in 1 until clientForm.childCount) clientForm.getChildAt(i).isEnabled = canEdit
        clientSummary.text = client?.let {
            getString(R.string.wireguard_imported, it.peers.size)
        } ?: getString(R.string.wireguard_no_config)
        port.isEnabled = canEdit
        endpoint.isEnabled = !busy
        webAccess.isEnabled = canEdit
        addDevice.isEnabled = canEdit && listener.devices.size < 253
        removeDevice.isEnabled = canEdit && listener.devices.isNotEmpty()
        showQr.isEnabled = !busy && listener.devices.isNotEmpty()
        exportDevice.isEnabled = showQr.isEnabled
        val web = app.lanWebAccess.status.value
        webAddress.isVisible = active == AgentWireGuard.Mode.LISTEN && listener.webAccess
        if (webAddress.isVisible) {
            webAddress.text = when {
                web.url?.startsWith("http://${AgentWireGuard.SERVER_IP}:") == true ->
                    getString(R.string.lan_web_access_address, web.url)
                web.failed -> getString(R.string.lan_web_access_failed)
                else -> getString(R.string.wireguard_web_starting)
            }
        }
        connection.isEnabled = !busy
        connection.setText(if (active != null) R.string.wireguard_stop else R.string.wireguard_start)
        status.setText(when {
            busy -> R.string.wireguard_working
            active != null -> R.string.wireguard_active
            else -> R.string.wireguard_inactive
        })
    }

    private fun saveListenerFields() {
        val number = port.text.toString().toIntOrNull()?.takeIf { it in 1024..65535 }
            ?: throw IllegalArgumentException()
        val updated = listener.copy(port = number, endpoint = endpoint.text.toString().trim(),
            webAccess = webAccess.isChecked)
        if (updated != listener) {
            wireGuard.saveListener(updated)
            listener = updated
        }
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
        val mode = wireGuard.selectedMode
        val config = if (mode == AgentWireGuard.Mode.CONNECT) {
            client ?: return message(R.string.wireguard_no_config)
        } else {
            if (listener.devices.isEmpty()) return message(R.string.wireguard_no_devices)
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
        wireGuard.start(request.first, request.second, listener.webAccess)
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
        val name = EditText(this).apply {
            setSingleLine()
            setHint(R.string.wireguard_device_name)
        }
        AlertDialog.Builder(this).setTitle(R.string.wireguard_add_device).setView(name)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val value = name.text.toString().trim()
                if (value.isBlank()) return@setPositiveButton
                work {
                    saveListenerFields()
                    listener = listener.withDevice(value)
                    wireGuard.saveListener(listener)
                    updateDevices(listener.devices.lastIndex)
                }
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun removePeer() {
        val peer = listener.devices.getOrNull(devices.selectedItemPosition) ?: return
        AlertDialog.Builder(this).setMessage(getString(R.string.wireguard_confirm_remove, peer.name))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                work {
                    saveListenerFields()
                    listener = listener.copy(devices = listener.devices - peer)
                    wireGuard.saveListener(listener)
                    updateDevices()
                }
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun exportPeer(qr: Boolean) {
        val peer = listener.devices.getOrNull(devices.selectedItemPosition) ?: return
        val config = try {
            saveListenerFields()
            listener.deviceConfig(peer)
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

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun button(label: Int, action: () -> Unit) = Button(this).apply {
        isAllCaps = false
        setText(label)
        setOnClickListener { action() }
    }
}
