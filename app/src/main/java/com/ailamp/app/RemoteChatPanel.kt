package com.ailamp.app

import android.annotation.SuppressLint
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Toast
import android.widget.LinearLayout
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
import kotlinx.coroutines.coroutineScope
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
) {
    private data class Target(
        val session: RemoteAgentClient.Session,
        val selected: RemoteAgentClient.Agent?,
        val webToken: String?,
    )

    private val client = RemoteAgentClient(activity)
    private val header = ChatSessionHeader(
        activity.layoutInflater.inflate(R.layout.chat_session_header, host, false), ::showLocal, ::disconnect,
    )
    private val status = TextView(activity).apply {
        setPadding(dp(16), dp(6), dp(16), dp(6))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        isVisible = false
    }
    private val webContainer = FrameLayout(activity)
    private val progress = activity.findViewById<View>(R.id.remote_chat_progress)
    private val progressSpinner = activity.findViewById<View>(R.id.remote_chat_progress_spinner)
    private val progressBar = activity.findViewById<ProgressBar>(R.id.remote_chat_transfer_bar)
    private val progressLabel = activity.findViewById<TextView>(R.id.remote_chat_progress_label)
    private var foregroundRequests = 0
    private var requestProgressJob: Job? = null
    private var requestProgressDialog: AlertDialog? = null
    private var target: Target? = null
    private var microphoneHeartbeat: Job? = null
    private var microphoneRelease: Job? = null
    private var remoteVisible = false
    private var avatar: Deferred<android.graphics.Bitmap?>? = null
    var browser: ChatWebView? = null
        private set
    private var transitioningFrom: ChatWebView? = null
    var busy = false
        private set
    private val activeTarget get() = target.takeIf { remoteVisible }
    val isActive get() = activeTarget != null
    val deviceId get() = activeTarget?.session?.device?.id
    val caption: String? get() = activeTarget?.let {
        val name = it.selected?.name.orEmpty().ifBlank { activity.getString(R.string.remote_chat_agents) }
        activity.getString(R.string.remote_chat_title, it.session.device.name, name)
    }

    init {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(3), 0, dp(3), dp(3))
            setBackgroundColor(androidx.core.content.ContextCompat.getColor(activity, R.color.remote_surface))
        }
        root.addView(header.view, LinearLayout.LayoutParams(-1, dp(48)))
        root.addView(status)
        root.addView(webContainer, LinearLayout.LayoutParams(-1, 0, 1f))
        host.addView(root, FrameLayout.LayoutParams(-1, -1))
    }

    val voiceTarget: VoiceChatTransport.RemoteTarget? get() {
        val current = activeTarget ?: return null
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

    private val registry get() = (activity.application as AiLampApplication).groupRegistry

    suspend fun groupRoster(discovered: List<RemoteDiscovery.Found>? = null): List<GroupRegistry.Member> =
        registry.refresh(discovered)

    fun hasOpenChat(deviceId: String, assistantId: String): Boolean =
        browser != null && target?.let { it.session.device.id == deviceId && it.selected?.id == assistantId } == true

    val hasSavedChat: Boolean get() = browser != null && target?.selected != null

    val savedAssistantName: String? get() =
        target?.selected?.takeIf { browser != null }?.name?.ifBlank {
            activity.getString(R.string.voice_assistant)
        }

    fun resumeSavedChat() {
        val saved = target ?: return
        val assistant = saved.selected ?: return
        if (!isActive && browser != null) {
            openAssistant(saved.session.device, assistant.id, activate = false)
        }
    }

    fun openAssistant(device: RemoteAgentClient.Device, agentId: String, activate: Boolean,
                      source: RemoteAgentClient.Source? = null) =
        connect(device, agentId, verifyServer = true, activate = activate, source = source)

    private fun connect(device: RemoteAgentClient.Device, agentId: String? = null,
                        verifyServer: Boolean = false, activate: Boolean = true,
                        source: RemoteAgentClient.Source? = null) = work(chatTransition = true, showConnecting = false) {
        val saved = target
        if (!isActive && agentId != null && hasOpenChat(device.id, agentId) && saved != null) {
            val reusable = saved.session.device.origin == device.origin &&
                !client.wasForgotten(device.id) && withContext(Dispatchers.IO) {
                    saved.webToken?.let { saved.session.webUiReady(it) } == true
                }
            if (reusable && target === saved) {
                if (!prepareRemote()) {
                    showStatus(R.string.remote_chat_finish_voice)
                    return@work
                }
                remoteVisible = true
                startMicrophoneHeartbeat(saved.session)
                renderControls()
                return@work
            }
            showConnectingProgress()
            if (target === saved) destroy()
        } else {
            showConnectingProgress()
        }
        val next = withContext(Dispatchers.IO) {
            val session = try {
                client.connect(device, verifyServer)
            } catch (error: java.io.IOException) {
                if (error is RemoteAgentClient.ApiError || error is RemoteAgentClient.GroupExcluded) throw error
                val found = registry.refresh().firstOrNull {
                    it.reachable && it.device.id == device.id && it.device.origin != device.origin
                } ?: registry.find().firstOrNull {
                    it.device.id == device.id && it.device.origin != device.origin
                }?.let { GroupRegistry.Member(it.device, it.agents, true) } ?: throw error
                client.connect(device.copy(origin = found.device.origin), verifyServer = true)
            }
            prepare(session, agentId, activate, source).also { client.save(it.session.device) }
        }
        showTarget(next)
    }

    private suspend fun prepare(session: RemoteAgentClient.Session, agentId: String?, activate: Boolean,
                                source: RemoteAgentClient.Source?): Target {
        try {
            if (agentId != null) {
                val selected = session.agents().firstOrNull { it.id == agentId }
                if (activate && selected?.active != true) {
                    if (selected == null && source == null) throw RemoteAgentClient.ApiError(409)
                    withContext(Dispatchers.Main) {
                        progressLabel.setText(if (selected == null) R.string.remote_chat_initializing_profile
                            else R.string.remote_chat_waiting_gateway)
                    }
                    if (selected == null && source != null) activateWithTransfer(session, agentId, source)
                    else session.activate(agentId)
                }
                if (!activate && selected?.running != true) throw RemoteAgentClient.ApiError(409)
                val result = readTarget(session)
                if (result.selected?.id != agentId) throw RemoteAgentClient.ApiError(409)
                return result
            }
            return readTarget(session)
        } catch (error: Exception) {
            runCatching { session.close() }
            throw error
        }
    }

    private suspend fun activateWithTransfer(
        session: RemoteAgentClient.Session, agentId: String, source: RemoteAgentClient.Source,
    ) = coroutineScope {
        val polling = launch {
            while (isActive) {
                val percent = try {
                    session.transferProgress(agentId)
                } catch (_: java.io.IOException) {
                    null
                }
                if (percent != null) withContext(Dispatchers.Main) {
                    if (percent == 100) {
                        showTransferPercent(null)
                        progressLabel.setText(R.string.profile_transfer_installing_remote)
                    } else {
                        showTransferPercent(percent)
                        progressLabel.text = activity.getString(R.string.profile_transfer_with_percent,
                            activity.getString(R.string.profile_transfer_sending), percent)
                    }
                }
                delay(750)
            }
        }
        try {
            session.activate(agentId, source)
        } finally {
            polling.cancel()
            withContext(Dispatchers.Main) { showTransferPercent(null) }
        }
    }

    private fun showTransferPercent(percent: Int?) {
        progressSpinner.isVisible = percent == null
        progressBar.isVisible = percent != null
        progressBar.progress = percent ?: 0
    }

    private suspend fun readTarget(
        session: RemoteAgentClient.Session, agents: List<RemoteAgentClient.Agent> = session.agents(),
    ): Target {
        val selected = agents.firstOrNull { it.active }
        if (selected == null) return Target(session, null, null)
        withContext(Dispatchers.Main) {
            if (progress.isVisible) progressLabel.setText(R.string.remote_chat_waiting_gateway)
        }
        val token = session.webToken(selected)
        session.awaitWebUi(token)
        return Target(session, selected, token)
    }

    val deviceName: String? get() = activeTarget?.session?.device?.name

    fun archiveSource(): RemoteAgentClient.Source? = activeTarget?.session?.let {
        RemoteAgentClient.Source(it.device, it.archivePort)
    }

    fun reloadChatAfterArchive() {
        val current = activeTarget ?: return
        work(chatTransition = true) {
            val next = withContext(Dispatchers.IO) { readTarget(current.session) }
            showTarget(next)
        }
    }

    suspend fun profiles(): List<RemoteAgentClient.Agent> {
        val current = activeTarget ?: return emptyList()
        return withRequestProgress { withContext(Dispatchers.IO) { current.session.agents() } }
            .takeIf { target?.session === current.session }.orEmpty()
    }

    fun activateAssistant(agent: RemoteAgentClient.Agent, done: () -> Unit) {
        val current = activeTarget ?: return
        work(chatTransition = true) {
            val next = withContext(Dispatchers.IO) {
                withContext(Dispatchers.Main) { progressLabel.setText(R.string.remote_chat_waiting_gateway) }
                current.session.activate(agent)
                readTarget(current.session)
            }
            showTarget(next)
            done()
        }
    }

    val assistantId: String? get() = activeTarget?.selected?.id
    val assistantName: String? get() = activeTarget?.selected?.name?.takeIf(String::isNotBlank)

    suspend fun pendingApprovals(): Int? {
        val current = activeTarget ?: return null
        val agent = current.selected ?: return null
        if (busy) return null
        val count = withContext(Dispatchers.IO) {
            runCatching { current.session.settings(agent, "approval-count").getInt("count") }.getOrNull()
        }
        return count.takeIf { target?.session === current.session && target?.selected?.id == agent.id }
    }

    fun profileSettingsRequest(profile: RemoteAgentClient.Agent?, section: String):
        (suspend (org.json.JSONObject?) -> org.json.JSONObject)? {
        val current = activeTarget ?: return null
        val agent = profile ?: current.selected ?: return null
        return { changes ->
            if (activeTarget?.session !== current.session) throw java.io.IOException("Remote device changed")
            withContext(Dispatchers.IO) { current.session.settings(agent, section, changes) }
        }
    }

    fun modelSettingsRequest(profile: RemoteAgentClient.Agent?): (suspend (String?, String?) -> org.json.JSONObject)? {
        val current = activeTarget ?: return null
        val agent = profile ?: current.selected ?: return null
        return { kind, id ->
            current.session.settings(agent, "models", if (kind == null) null else
                org.json.JSONObject().put("kind", kind).put("id", id))
        }
    }

    fun settings(
        section: String,
        changes: org.json.JSONObject? = null,
        name: String? = null,
        profile: RemoteAgentClient.Agent? = null,
        result: (org.json.JSONObject) -> Unit = {},
    ) {
        val current = activeTarget ?: return
        val agent = profile ?: current.selected ?: return
        work {
            val value = withContext(Dispatchers.IO) { current.session.settings(agent, section, changes, name) }
            if (target !== current) return@work
            if (current.selected?.id == agent.id && section == "personalization" && changes?.has("agent_name") == true) {
                val label = (value.opt("agent_name") as? String).orEmpty()
                target = current.copy(selected = agent.copy(name = label))
            }
            result(value)
        }
    }

    fun createAssistant(name: String, done: () -> Unit = {}) {
        val current = activeTarget ?: return
        work {
            withContext(Dispatchers.IO) { current.session.create(name) }
            done()
        }
    }

    fun deleteAssistant(agent: RemoteAgentClient.Agent, done: () -> Unit) {
        val current = activeTarget ?: return
        work(chatTransition = current.selected?.id == agent.id) {
            val next = withContext(Dispatchers.IO) {
                current.session.delete(agent)
                if (current.selected?.id == agent.id) readTarget(current.session) else null
            }
            next?.let(::showTarget)
            done()
        }
    }

    private fun showTarget(next: Target) {
        if (client.wasForgotten(next.session.device.id)) {
            closeSession(next.session)
            showStatus(R.string.remote_chat_access_rejected)
            return
        }
        val before = target
        if (!isActive && !prepareRemote()) {
            closeSession(next.session)
            showStatus(R.string.remote_chat_finish_voice)
            return
        }
        closeBrowser()
        status.isVisible = false
        if (before?.session !== next.session) {
            microphoneHeartbeat?.cancel()
            before?.let { closeSession(it.session) }
        }
        if (microphoneHeartbeat?.isActive != true) startMicrophoneHeartbeat(next.session)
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
        remoteVisible = true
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
        fun freshPage(): String = checkNotNull(firstPage.toHttpUrlOrNull()).newBuilder()
            .setQueryParameter("alamp_remote_reload", System.nanoTime().toString())
            .build().toString()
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
            private var startupRetries = 0
            private var retrying = false
            private var pageReady = false

            override fun onPageFinished(view: WebView, url: String) {
                if (browser === web && !retrying && belongsTo(device, url)) {
                    pageReady = true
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
                if (browser !== view || transitioningFrom === view ||
                    (!request.isForMainFrame && request.url.path != "/webui/bootstrap")) return
                if (error.statusCode in setOf(401, 403, 409)) {
                    showStatus(R.string.remote_chat_session_ended)
                } else if (error.statusCode in 502..504 && (!pageReady || request.url.path == "/webui/bootstrap")) {
                    if (retrying) return
                    if (startupRetries >= 2) {
                        web.isVisible = false
                        showStatus(R.string.remote_chat_gateway_not_ready)
                        return
                    }
                    val session = target?.session ?: return
                    startupRetries++
                    retrying = true
                    web.isVisible = false
                    status.setText(R.string.remote_chat_waiting_gateway)
                    status.isVisible = true
                    activity.lifecycleScope.launch {
                        try {
                            withContext(Dispatchers.IO) { session.awaitWebUi(token) }
                            if (browser !== web) return@launch
                            status.isVisible = false
                            pageReady = false
                            web.isVisible = true
                            web.loadUrl(freshPage())
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            if (browser === web) showStatus(R.string.remote_chat_gateway_not_ready)
                        } finally {
                            retrying = false
                        }
                    }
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
                    web.loadUrl(freshPage())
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
            microphoneRelease?.join()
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

    fun excludeTargets(ids: Set<String>) {
        val current = target?.session?.device?.id ?: return
        if (current !in ids) return
        destroy()
        status.isVisible = false
        renderControls()
    }

    fun showLocal() {
        if (busy || !isActive) return
        val session = target?.session ?: return
        val heartbeat = microphoneHeartbeat
        heartbeat?.cancel()
        microphoneHeartbeat = null
        microphoneRelease = activity.lifecycleScope.launch(Dispatchers.IO) {
            heartbeat?.join()
            runCatching { session.releaseMicrophone() }
        }
        remoteVisible = false
        renderControls()
    }

    fun disconnect() {
        if (busy) return
        destroy()
        status.isVisible = false
        renderControls()
    }

    fun checkNetworkPolicy() {
        val current = target ?: return
        val access = (activity.application as AiLampApplication).lanWebAccess
        if (access.discoveryNetworks().none { it.contains(current.session.device.origin.host) }) {
            destroy()
            status.isVisible = false
            renderControls()
        }
    }

    fun goBack(): Boolean {
        val current = activeTarget ?: return false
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
        remoteVisible = false
        microphoneHeartbeat?.cancel()
        microphoneHeartbeat = null
        avatar?.cancel()
        avatar = null
        closeBrowser()
        target?.let { closeSession(it.session) }
        target = null
    }

    private suspend fun <T> withRequestProgress(action: suspend () -> T): T =
        withContext(Dispatchers.Main.immediate) {
            foregroundRequests++
            if (foregroundRequests == 1) {
                requestProgressJob = activity.lifecycleScope.launch {
                    delay(250)
                    if (activity.isFinishing || activity.isDestroyed) return@launch
                    val content = FrameLayout(activity).apply {
                        setPadding(0, 0, 0, dp(24))
                        addView(ProgressBar(activity), FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER))
                    }
                    requestProgressDialog = AlertDialog.Builder(activity)
                        .setMessage(R.string.remote_chat_request_pending)
                        .setView(content)
                        .setCancelable(false)
                        .show()
                }
            }
            try {
                action()
            } finally {
                foregroundRequests--
                if (foregroundRequests == 0) {
                    requestProgressJob?.cancel()
                    requestProgressJob = null
                    requestProgressDialog?.dismiss()
                    requestProgressDialog = null
                }
            }
        }

    private fun showConnectingProgress() {
        showTransferPercent(null)
        progressLabel.setText(R.string.remote_chat_connecting)
        progress.isVisible = true
    }

    private fun work(
        chatTransition: Boolean = false,
        showConnecting: Boolean = chatTransition,
        action: suspend () -> Unit,
    ) {
        if (busy) return
        busy = true
        status.isVisible = false
        if (chatTransition) transitioningFrom = browser
        if (showConnecting) showConnectingProgress()
        renderControls()
        activity.lifecycleScope.launch {
            try {
                if (chatTransition) action() else withRequestProgress(action)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                android.util.Log.w("AI-Lamp", "Remote assistant operation failed", error)
                showStatus(when {
                    error is RemoteAgentClient.GatewayNotReady -> R.string.remote_chat_gateway_not_ready
                    error is RemoteAgentClient.IdentityChanged -> R.string.remote_chat_identity_changed
                    error is RemoteAgentClient.PairingRejected -> R.string.remote_chat_pin_rejected
                    error is RemoteAgentClient.ApiError && error.status in setOf(400, 401, 403) ->
                        R.string.remote_chat_access_rejected
                    error is RemoteAgentClient.ApiError && error.status == 409 -> R.string.remote_chat_conflict
                    else -> R.string.remote_chat_failed
                })
            } finally {
                if (chatTransition) {
                    transitioningFrom = null
                    progress.isVisible = false
                }
                busy = false
                renderControls()
            }
        }
    }

    fun renderHeader(localName: String) {
        header.render(assistantName ?: activity.getString(R.string.agent_notification_unnamed), localName, busy)
    }

    private fun renderControls() {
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
