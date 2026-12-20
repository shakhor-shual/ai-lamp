package com.ailamp.app

import android.annotation.SuppressLint
import android.text.InputType
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.Toast
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal class RemoteChatPanel(
    private val activity: MainActivity,
    host: FrameLayout,
    private val onStateChanged: () -> Unit,
    private val prepareRemote: () -> Boolean,
    private val onBrowserReady: () -> Unit,
    openMenu: () -> Unit,
) {
    private data class Target(
        val session: RemoteAgentClient.Session,
        val selected: RemoteAgentClient.Agent?,
        val webToken: String?,
    )

    private val client = RemoteAgentClient(activity)
    private val titleView = TextView(activity).apply {
        textSize = 16f
        setPadding(dp(16), dp(6), dp(8), dp(6))
        setOnClickListener { chooseDevice() }
    }
    private val status = TextView(activity).apply {
        setPadding(dp(16), dp(6), dp(16), dp(6))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        isVisible = false
    }
    private val webContainer = FrameLayout(activity)
    private var target: Target? = null
    private var microphoneHeartbeat: Job? = null
    private var avatar: Deferred<android.graphics.Bitmap?>? = null
    var browser: ChatWebView? = null
        private set
    var busy = false
        private set
    val isActive get() = target != null
    val deviceId get() = target?.session?.device?.id
    val caption: String? get() = target?.let {
        val name = it.selected?.name.orEmpty().ifBlank { activity.getString(R.string.remote_chat_agents) }
        activity.getString(R.string.remote_chat_title, it.session.device.name, name)
    }

    init {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(3), 0, dp(3), dp(3))
            setBackgroundColor(androidx.core.content.ContextCompat.getColor(activity, R.color.remote_surface))
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(titleView, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(ImageButton(activity).apply {
            setBackgroundResource(android.R.color.transparent)
            setImageResource(android.R.drawable.ic_menu_more)
            contentDescription = activity.getString(R.string.remote_chat_open_menu)
            setOnClickListener { openMenu() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        root.addView(header)
        root.addView(status)
        root.addView(webContainer, LinearLayout.LayoutParams(-1, 0, 1f))
        host.addView(root, FrameLayout.LayoutParams(-1, -1))
    }

    val voiceTarget: VoiceChatTransport.RemoteTarget? get() {
        val current = target ?: return null
        val agent = current.selected ?: return null
        val token = current.webToken ?: return null
        return VoiceChatTransport.RemoteTarget(current.session.device.origin.toString().removeSuffix("/"), token, agent.name)
    }

    suspend fun voiceAvatar(remote: VoiceChatTransport.RemoteTarget): android.graphics.Bitmap? =
        if (voiceTarget == remote) avatar?.await() else null

    fun restore(deviceId: String?) {
        if (deviceId == null) return
        client.devices().firstOrNull { it.id == deviceId }?.let(::connect)
    }

    fun chooseDevice() {
        if (busy) return
        val records = client.devices()
        val names = records.map { activity.getString(R.string.remote_chat_device_row, it.name, it.origin.host) } +
            activity.getString(R.string.remote_chat_add_device)
        AlertDialog.Builder(activity).setTitle(R.string.remote_chat_devices)
            .setItems(names.toTypedArray()) { _, index ->
                val device = records.getOrNull(index)
                if (device == null) addDevice()
                else if (device.id == target?.session?.device?.id) showDeviceActions(device)
                else connect(device)
            }
            .apply {
                if (records.isNotEmpty()) setNeutralButton(R.string.remote_chat_manage_devices) { _, _ ->
                    manageDevices(records)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showDeviceActions(device: RemoteAgentClient.Device) {
        AlertDialog.Builder(activity).setTitle(device.name)
            .setItems(arrayOf(activity.getString(R.string.remote_chat_reconnect), activity.getString(R.string.remote_chat_manage_devices))) { _, index ->
                if (index == 0) connect(device) else manageDevices(listOf(device))
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun manageDevices(devices: List<RemoteAgentClient.Device>) {
        AlertDialog.Builder(activity).setTitle(R.string.remote_chat_manage_devices)
            .setItems(devices.map { it.name }.toTypedArray()) { _, index ->
                val device = devices[index]
                AlertDialog.Builder(activity).setTitle(device.name)
                    .setItems(arrayOf(activity.getString(R.string.remote_chat_change_address), activity.getString(R.string.remote_chat_forget))) { _, action ->
                        if (action == 0) addDevice(device)
                        else {
                            client.forget(device)
                            if (device.id == target?.session?.device?.id) showLocal() else chooseDevice()
                        }
                    }.setNegativeButton(android.R.string.cancel, null).show()
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun addDevice(previous: RemoteAgentClient.Device? = null) {
        val fields = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
        }
        val name = EditText(activity).apply {
            setSingleLine()
            setHint(R.string.remote_chat_device_name)
            setText(previous?.name)
        }
        val address = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            setHint(R.string.remote_chat_address)
            setText(previous?.origin?.toString())
        }
        val code = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(6))
            setSingleLine()
            setHint(R.string.remote_chat_pairing_code)
        }
        if (previous == null) fields.addView(TextView(activity).apply {
            setText(R.string.remote_chat_pairing_hint)
        })
        for (field in listOf(name, address, code)) fields.addView(field)
        val dialog = AlertDialog.Builder(activity).setTitle(R.string.remote_chat_add_device)
            .setView(ScrollView(activity).apply { addView(fields) })
            .setPositiveButton(android.R.string.ok, null).setNegativeButton(android.R.string.cancel, null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val url = RemoteAgentClient.parseAddress(address.text.toString())
            if (url == null) {
                address.error = activity.getString(R.string.remote_chat_invalid_address)
                return@setOnClickListener
            }
            val label = name.text.toString().trim().take(80).ifBlank { url.host }
            val pairingCode = code.text.toString().trim()
            if ((previous == null || pairingCode.isNotEmpty()) && !pairingCode.matches(Regex("[0-9]{6}"))) {
                code.error = activity.getString(R.string.remote_chat_pairing_code)
                return@setOnClickListener
            }
            code.text.clear()
            dialog.dismiss()
            work {
                val next = withContext(Dispatchers.IO) {
                    val session = if (pairingCode.isEmpty() && previous != null)
                        client.connect(previous.copy(origin = url, name = label)).also { client.save(it.device) }
                    else client.pair(url, label, pairingCode, previous)
                    prepare(session)
                }
                showTarget(next)
            }
        }
    }

    private fun connect(device: RemoteAgentClient.Device) = work {
        val next = withContext(Dispatchers.IO) { prepare(client.connect(device)) }
        showTarget(next)
    }

    private suspend fun prepare(session: RemoteAgentClient.Session): Target {
        try {
            return readTarget(session)
        } catch (error: Exception) {
            runCatching { session.close() }
            throw error
        }
    }

    private suspend fun readTarget(
        session: RemoteAgentClient.Session, agents: List<RemoteAgentClient.Agent> = session.agents(),
    ): Target {
        val selected = agents.firstOrNull { it.active }
        return Target(session, selected, selected?.let { session.webToken(it) })
    }

    fun chooseAgent() {
        val current = target ?: return
        work {
            val agents = withContext(Dispatchers.IO) { current.session.agents() }
            val names = agents.map {
                (if (it.active) "✓  " else "") + it.name.ifBlank { activity.getString(R.string.voice_assistant) }
            }
            val options = names + activity.getString(R.string.agent_profile_create) +
                if (agents.size > 1) listOf(activity.getString(R.string.assistant_delete)) else emptyList()
            AlertDialog.Builder(activity).setTitle(R.string.remote_chat_agents).setItems(options.toTypedArray()) { _, index ->
                if (index == agents.size) {
                    RemoteAssistantSettings(activity, this).create()
                    return@setItems
                }
                if (index > agents.size) {
                    AlertDialog.Builder(activity).setTitle(R.string.assistant_delete)
                        .setItems(names.toTypedArray()) { _, selected ->
                            val agent = agents[selected]
                            AlertDialog.Builder(activity)
                                .setMessage(activity.getString(R.string.assistant_delete_confirm, agent.name))
                                .setNegativeButton(android.R.string.cancel, null)
                                .setPositiveButton(R.string.assistant_delete) { _, _ -> deleteAssistant(agent) }.show()
                        }.setNegativeButton(android.R.string.cancel, null).show()
                    return@setItems
                }
                val agent = agents[index]
                if (agent.id != current.selected?.id || !agent.active) work {
                    val next = withContext(Dispatchers.IO) {
                        if (!agent.active) current.session.activate(agent)
                        readTarget(current.session)
                    }
                    showTarget(next)
                }
            }.setNegativeButton(android.R.string.cancel, null).show()
        }
    }

    val assistantId: String? get() = target?.selected?.id
    val assistantName: String? get() = target?.selected?.name?.takeIf(String::isNotBlank)

    suspend fun pendingApprovals(): Int? {
        val current = target ?: return null
        val agent = current.selected ?: return null
        if (busy) return null
        val count = withContext(Dispatchers.IO) {
            runCatching { current.session.settings(agent, "approval-count").getInt("count") }.getOrNull()
        }
        return count.takeIf { target?.session === current.session && target?.selected?.id == agent.id }
    }

    fun settings(
        section: String,
        changes: org.json.JSONObject? = null,
        name: String? = null,
        result: (org.json.JSONObject) -> Unit = {},
    ) {
        val current = target ?: return
        val agent = current.selected ?: return
        work {
            val value = withContext(Dispatchers.IO) { current.session.settings(agent, section, changes, name) }
            if (target !== current) return@work
            if (section == "personalization" && changes?.has("agent_name") == true) {
                val label = (value.opt("agent_name") as? String).orEmpty()
                target = current.copy(selected = agent.copy(name = label))
            }
            result(value)
        }
    }

    fun createAssistant(name: String) {
        val current = target ?: return
        work {
            val next = withContext(Dispatchers.IO) {
                val id = current.session.create(name)
                val agent = current.session.agents().first { it.id == id }
                current.session.activate(agent)
                readTarget(current.session)
            }
            showTarget(next)
        }
    }

    fun deleteAssistant(agent: RemoteAgentClient.Agent) {
        val current = target ?: return
        work {
            val next = withContext(Dispatchers.IO) {
                current.session.delete(agent)
                readTarget(current.session)
            }
            showTarget(next)
        }
    }

    private fun showTarget(next: Target) {
        val before = target
        if (before == null && !prepareRemote()) {
            closeSession(next.session)
            showStatus(R.string.remote_chat_finish_voice)
            return
        }
        closeBrowser()
        if (before?.session !== next.session) {
            microphoneHeartbeat?.cancel()
            before?.let { closeSession(it.session) }
            startMicrophoneHeartbeat(next.session)
        }
        avatar?.cancel()
        avatar = next.selected?.let { agent ->
            activity.lifecycleScope.async(Dispatchers.IO) {
                try {
                    val result = next.session.settings(agent, "avatar")
                    (result.opt("webp") as? String)?.let {
                        decodeAgentAvatar(android.util.Base64.decode(it, android.util.Base64.DEFAULT))
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            }
        }
        target = next
        renderControls()
        val agent = next.selected
        val token = next.webToken
        if (agent == null || token == null) {
            showStatus(R.string.remote_chat_no_active)
            return
        }
        openBrowser(next.session.device, agent, token)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openBrowser(device: RemoteAgentClient.Device, agent: RemoteAgentClient.Agent, token: String) {
        val origin = device.origin.toString()
        val home = device.origin.newBuilder().encodedPath("/webui/").build().toString()
        val firstPage = client.savedPage(device, agent)?.takeIf { belongsTo(device, it) } ?: home
        val web = ChatWebView(activity).apply {
            keyboardOrigin = origin.removeSuffix("/")
        }
        browser = web
        web.setBackgroundColor(androidx.core.content.ContextCompat.getColor(activity, R.color.remote_surface))
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = false
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false)
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                if (browser === web && belongsTo(device, url)) {
                    web.applyKeyboardSetting()
                    onBrowserReady()
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                !belongsTo(device, request.url.toString())

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                if (browser === view && belongsTo(device, url)) client.savePage(device, agent, url)
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, error: WebResourceResponse) {
                if (browser === view && error.statusCode in setOf(401, 403, 409) &&
                    (request.isForMainFrame || request.url.path == "/webui/bootstrap")) {
                    showStatus(R.string.remote_chat_session_ended)
                }
            }
        }
        webContainer.addView(web, FrameLayout.LayoutParams(-1, -1))
        CookieManager.getInstance().setCookie(origin,
            "${RemoteAgentClient.WEB_COOKIE}=$token; Path=/; HttpOnly; SameSite=Strict") { ok ->
            if (browser === web) {
                if (ok) {
                    web.setKeyboardHidden(VoiceSettings.preferences(activity)
                        .getBoolean(VoiceSettings.HIDE_WEB_KEYBOARD, false))
                    web.loadUrl(firstPage)
                } else showStatus(R.string.remote_chat_session_ended)
            }
        }
    }

    private fun belongsTo(device: RemoteAgentClient.Device, value: String): Boolean {
        val url = value.toHttpUrlOrNull() ?: return false
        val origin = device.origin
        return url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port &&
            url.username.isEmpty() && url.password.isEmpty() &&
            (url.encodedPath == "/webui" || url.encodedPath.startsWith("/webui/"))
    }

    private fun closeBrowser() {
        val web = browser ?: return
        browser = null
        target?.let {
            val device = it.session.device
            if (it.selected != null) web.url?.takeIf { url -> belongsTo(device, url) }
                ?.let { url -> client.savePage(device, it.selected, url) }
            CookieManager.getInstance().setCookie(device.origin.toString(),
                "${RemoteAgentClient.WEB_COOKIE}=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict")
        }
        web.stopLoading()
        webContainer.removeView(web)
        web.destroy()
    }

    private fun startMicrophoneHeartbeat(session: RemoteAgentClient.Session) {
        if (session.device.id == LanAgentTransfer.id()) return
        microphoneHeartbeat = activity.lifecycleScope.launch {
            var notified = false
            while (isActive) {
                try {
                    if (!withContext(Dispatchers.IO) { session.holdMicrophone() }) {
                        Toast.makeText(activity, R.string.remote_microphone_unsupported, Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    notified = false
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (!notified) {
                        Toast.makeText(activity, R.string.remote_microphone_unavailable, Toast.LENGTH_LONG).show()
                        notified = true
                    }
                }
                delay(10_000L)
            }
        }
    }

    private fun closeSession(session: RemoteAgentClient.Session) {
        CoroutineScope(Dispatchers.IO).launch { runCatching { session.close() } }
    }

    fun showLocal() {
        if (busy) return
        destroy()
        status.isVisible = false
        renderControls()
    }

    fun goBack(): Boolean {
        val current = target ?: return false
        val web = browser ?: return false
        val history = web.copyBackForwardList()
        for (index in history.currentIndex - 1 downTo 0) {
            val url = history.getItemAtIndex(index)?.url ?: continue
            if (belongsTo(current.session.device, url)) {
                web.goBackOrForward(index - history.currentIndex)
                return true
            }
        }
        return false
    }

    fun destroy() {
        microphoneHeartbeat?.cancel()
        microphoneHeartbeat = null
        avatar?.cancel()
        avatar = null
        closeBrowser()
        target?.let { closeSession(it.session) }
        target = null
    }

    private fun work(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        showStatus(R.string.remote_chat_connecting)
        renderControls()
        activity.lifecycleScope.launch {
            try {
                action()
                if (status.text == activity.getText(R.string.remote_chat_connecting)) status.isVisible = false
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                showStatus(when {
                    error is RemoteAgentClient.IdentityChanged -> R.string.remote_chat_identity_changed
                    error is RemoteAgentClient.PairingRejected -> R.string.remote_chat_pin_rejected
                    error is RemoteAgentClient.ApiError && error.status in setOf(400, 401, 403) ->
                        R.string.remote_chat_access_rejected
                    error is RemoteAgentClient.ApiError && error.status == 409 -> R.string.remote_chat_conflict
                    else -> R.string.remote_chat_failed
                })
            } finally {
                busy = false
                renderControls()
            }
        }
    }

    private fun renderControls() {
        titleView.text = caption
        onStateChanged()
    }

    private fun showStatus(resource: Int) {
        status.setText(resource)
        status.isVisible = isActive
        if (!isActive || resource != R.string.remote_chat_connecting) {
            Toast.makeText(activity, resource, Toast.LENGTH_SHORT).show()
        }
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
}
