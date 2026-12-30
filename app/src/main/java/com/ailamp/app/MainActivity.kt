package com.ailamp.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Rect
import android.net.Uri
import android.net.VpnService
import android.content.res.ColorStateList
import androidx.appcompat.widget.AppCompatButton
import androidx.core.widget.TextViewCompat
import vn.unlimit.softether.model.ConnectionConfig
import android.os.Build
import android.view.KeyEvent
import android.os.Bundle
import android.util.Log
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.widget.CheckBox
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ImageView
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.View
import android.webkit.WebView
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.appcompat.app.AlertDialog
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebViewClient
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.ValueCallback
import android.widget.TextView
import android.widget.Button
import android.widget.ProgressBar
import android.widget.Toast
import android.widget.SeekBar
import android.widget.EditText
import android.view.inputmethod.InputMethodManager
import androidx.lifecycle.lifecycleScope
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.SwitchCompat
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.drawerlayout.widget.DrawerLayout
import com.google.android.material.navigation.NavigationView
import com.chaquo.python.Kwarg
import com.chaquo.python.Python
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private data class ExportProgress(val label: Int, val percent: Int? = null)

    class ExportStageReporter {
        fun accept(stage: Int) {
            val label = when (stage) {
                1 -> R.string.archive_stop_gateway
                2 -> R.string.archive_snapshot
                3 -> R.string.archive_pack
                5 -> R.string.archive_check_db
                6 -> R.string.archive_replace
                else -> return
            }
            exportProgress.value = ExportProgress(label)
        }
    }

    companion object {
        private var regularChat: WeakReference<MainActivity>? = null

        private const val PERMISSIONS_OPEN = "agent_permissions_open"
        private const val OPEN_APPROVALS = "show_agent_approvals"

        internal fun permissionsIntent(context: android.content.Context, review: Boolean) =
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(PERMISSIONS_OPEN, true)
                .putExtra(OPEN_APPROVALS, review)

        private const val MANAGEMENT_OPEN = "agent_management_open"
        private const val SETTINGS_OPEN = "shell_settings_open"
        private const val RESOURCES_OPEN = "shell_resources_open"
        private const val PROFILE_SETUP_PENDING = "profile_setup_pending"
        internal const val HEADSET_MIC_PERMISSION = "headset_mic_permission"
        private const val WEBUI_URL_STATE = "webui_url"
        private const val REMOTE_CHAT_DEVICE = "remote_chat_device"
        private const val REMOTE_PROFILE_REVISION = "remote_profile_revision"
        private const val APP_LOCK_ORIENTATION = "app_lock_orientation"

        internal fun invalidateRemoteProfilePage(context: android.content.Context) {
            val settings = context.getSharedPreferences("shell_settings", android.content.Context.MODE_PRIVATE)
            settings.edit().remove(WEBUI_URL_STATE)
                .putLong(REMOTE_PROFILE_REVISION, settings.getLong(REMOTE_PROFILE_REVISION, 0) + 1).apply()
        }
        private const val SYSTEM_ENGLISH_FALLBACK = "system_english_fallback"
        private val appLanguages = listOf(
            "en" to "English", "ru" to "Русский", "pl" to "Polski",
            "de" to "Deutsch", "fr" to "Français", "es" to "Español", "el" to "Ελληνικά",
        )
        private val exportInProgress = AtomicBoolean(false)
        private val voicePackCheckStarted = AtomicBoolean(false)
        private val exportProgress = MutableStateFlow<ExportProgress?>(null)
    }

    private var requestDefaultAgentNotifications = false
    private val firstRunPreferences by lazy { getSharedPreferences("first_run", MODE_PRIVATE) }
    private val shellPreferences by lazy { getSharedPreferences("shell_settings", MODE_PRIVATE) }
    private val backgroundModeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        updateAssistantActivityMode()
    }

    private var pendingExportPassword: String? = null
    private var pendingPlainExport: Boolean? = null

    private val exportDestination = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val password = pendingExportPassword
        pendingExportPassword = null
        val profile = pendingArchiveProfile
        pendingArchiveProfile = null
        val remote = pendingArchiveSource
        pendingArchiveSource = null
        if (uri != null && password != null) exportAgent(uri, password, profileId = profile?.id, remote = remote)
    }

    private val localExportDestination = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val includeSsh = pendingPlainExport
        pendingPlainExport = null
        val uri = result.data?.data
        val profile = pendingArchiveProfile
        pendingArchiveProfile = null
        if (result.resultCode == RESULT_OK && uri != null && includeSsh != null) {
            if (uri.authority in setOf("com.android.externalstorage.documents", "com.android.providers.downloads.documents")) {
                exportAgent(uri, includeSsh = includeSsh, profileId = profile?.id)
            } else {
                Toast.makeText(this, R.string.archive_local_only, Toast.LENGTH_LONG).show()
            }
        }
    }

    private val importSource = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val profile = pendingArchiveProfile
        pendingArchiveProfile = null
        val remote = pendingArchiveSource
        pendingArchiveSource = null
        if (uri != null && profile != null) confirmArchiveImport(uri, profile, remote)
    }

    private val firstRunArchiveSource = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) confirmArchiveImport(uri, profile = null, remote = null)
    }

    private fun confirmArchiveImport(uri: Uri, profile: MyAssistantsPage.Profile?, remote: RemoteAgentClient.Source?) {
        val title = if (profile == null) R.string.agent_import else R.string.profile_restore_archive
        val message = if (profile == null) getString(R.string.archive_import_confirm)
            else getString(R.string.profile_restore_confirm, profile.name)
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.archive_replace_button) { _, _ ->
                prepareAgentImport(uri, target = profile, remote = remote)
            }.show()
    }

    private val newAgentArchive = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val remote = pendingArchiveSource
        pendingArchiveSource = null
        if (uri != null) prepareAgentImport(uri, addProfile = true, remote = remote)
    }

    private val assistantPersonalization = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            val profile = editingProfile
            if (profile?.active == false) {
                lifecycleScope.launch {
                    val updated = agentProfiles().firstOrNull { it.id == profile.id }
                    if (updated != null && editingProfile?.id == profile.id) {
                        editingProfile = profile.copy(name = updated.name)
                        showAgentManagement(true)
                    }
                }
            } else {
                if (agentManagement.isVisible) showAgentManagement(true)
                restartGatewayAndOpenChat()
            }
        }
    }

    private var editingProfile: MyAssistantsPage.Profile? = null
    private var editingDeviceId: String? = null
    private var editableProfileCount = 0
    private var pendingArchiveProfile: MyAssistantsPage.Profile? = null
    private var pendingArchiveSource: RemoteAgentClient.Source? = null

    private data class AgentEntry(val id: String, val name: String, val active: Boolean, val running: Boolean = active)

    private lateinit var agentManagementHeading: TextView

    private var onModelKeyDocument: ((Uri) -> Unit)? = null
    private val modelKeyDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val receiveDocument = onModelKeyDocument
        onModelKeyDocument = null
        if (uri != null) receiveDocument?.invoke(uri)
    }

    internal fun pickModelKey(receiveDocument: (Uri) -> Unit) {
        onModelKeyDocument = receiveDocument
        modelKeyDocument.launch(arrayOf("*/*"))
    }

    private val agentEditor = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            lastChatId = null
            ttsClient?.stop()
            waitForGateway()
        }
    }

    private var webAudioRequest: PermissionRequest? = null
    private var webImageRequest: ValueCallback<Array<Uri>>? = null
    private val webImagePicker = registerForActivityResult(object : ActivityResultContracts.OpenDocument() {
        override fun createIntent(context: Context, input: Array<String>): Intent {
            val intent = super.createIntent(context, input)
            val picker = context.packageManager.resolveActivity(
                intent, PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY,
            )
            return intent.setPackage(picker?.activityInfo?.packageName)
        }
    }) { uri ->
        val request = webImageRequest
        webImageRequest = null
        val image = uri?.takeIf { it.scheme == "content" && webView.url?.let(::isNanobotPage) == true }
        request?.onReceiveValue(image?.let { arrayOf(it) })
    }

    private val voicePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val request = webAudioRequest
        webAudioRequest = null
        if (request != null) {
            if (granted) request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) else request.deny()
        } else if (voiceChat.isOpen) {
            if (granted) voiceChat.startListening()
            else voiceChat.showPermissionError()
        }
    }

    private val headsetPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) enableHeadsetFromSettings()
        else Toast.makeText(this, R.string.voice_mic_permission, Toast.LENGTH_LONG).show()
    }

    private fun enableHeadsetFromSettings() {
        VoiceSettings.preferences(this).edit().putBoolean(VoiceSettings.HEADSET_BACKGROUND, true).apply()
        voiceChat.resumeHeadsetControls()
    }

    private fun headsetSettingChanged(enabled: Boolean) {
        if (enabled && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            headsetPermission.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            voiceChat.resumeHeadsetControls()
        }
    }

    private fun handleHeadsetPermissionIntent(intent: Intent) {
        if (!intent.getBooleanExtra(HEADSET_MIC_PERMISSION, false)) return
        intent.removeExtra(HEADSET_MIC_PERMISSION)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED) enableHeadsetFromSettings()
        else headsetSettingChanged(true)
    }

    private val homeScreenControls = HomeScreenControls(this, ::refreshHomeScreenControls)

    private lateinit var webView: ChatWebView
    private lateinit var remoteChat: RemoteChatPanel
    private lateinit var localChatHeader: ChatSessionHeader
    private var localChatName: String? = null
    private var localChatNameJob: Job? = null
    private lateinit var remoteChatHost: android.widget.FrameLayout
    private lateinit var assistantList: LinearLayout
    private lateinit var assistantScroll: android.widget.ScrollView
    private lateinit var remoteTargetCaption: TextView
    private lateinit var returnLocal: Button
    private lateinit var disconnectRemote: Button
    private var assistantListJob: Job? = null
    private var localAssistants = emptyList<AgentEntry>()
    private var groupMembers = emptyList<GroupRegistry.Member>()
    private var showingRemoteChat = false
    private val isRemoteChatActive get() = ::remoteChat.isInitialized && remoteChat.isActive
    private lateinit var vpnHeader: AppCompatButton
    private var vpnProfiles = emptyList<JSONObject>()
    private var vpnBusy = false
    private var vpnRefresh: Job? = null
    private var vpnConnect: Job? = null
    private data class QuickVpn(val config: ConnectionConfig, val pin: String, val reconnect: Boolean)
    private var pendingQuickVpn: QuickVpn? = null
    private var pendingWireGuard: AgentWireGuard.StartProfile? = null
    private var quickVpnFailed = false
    private val quickVpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = pendingQuickVpn
        pendingQuickVpn = null
        val wireGuard = pendingWireGuard
        pendingWireGuard = null
        vpnBusy = false
        if (result.resultCode == RESULT_OK) {
            if (wireGuard != null) startWireGuardFromHeader(wireGuard)
            else if (request != null) AgentVpn.start(this, request.config, request.pin, request.reconnect)
        }
        updateVpnHeader()
    }
    private val vpnMenuObserver: () -> Unit = { updateVpnHeader() }

    private fun updateVpnHeader() {
        val wg = (application as AiLampApplication).wireGuard
        val wireGuardActive = wg.activeMode.value != null
        val wireGuardConnected = wireGuardActive && (wg.activeMode.value == AgentWireGuard.Mode.LISTEN || wg.handshake.value)
        val preferred = AgentVpn.preferredProfile(this)
        val server = wg.activeMode.value == AgentWireGuard.Mode.LISTEN ||
            (!wireGuardActive && !AgentVpn.active && preferred == AgentWireGuard.SERVER_PROFILE)
        vpnHeader.setCompoundDrawablesRelativeWithIntrinsicBounds(
            if (server) R.drawable.ic_vpn_server_indicator else R.drawable.ic_vpn_indicator, 0, 0, 0)
        val failed = quickVpnFailed || if (preferred.startsWith("wg:")) wg.error.value != null else AgentVpn.failed
        val needsProfile = !AgentVpn.active && !wireGuardActive && vpnProfiles.isEmpty() &&
            !AgentVpn.preferredProfile(this).startsWith("wg:")
        vpnHeader.isEnabled = !vpnBusy
        vpnHeader.isSelected = AgentVpn.connected || wireGuardConnected
        vpnHeader.contentDescription = when {
            vpnBusy -> getString(R.string.remote_vpn_connecting)
            needsProfile -> getString(R.string.remote_vpn_setup_required)
            failed -> getString(R.string.remote_vpn_failed)
            wireGuardConnected -> getString(R.string.wireguard_active)
            wireGuardActive -> getString(R.string.wireguard_waiting_handshake)
            else -> AgentVpn.label(this)
        }
        TextViewCompat.setCompoundDrawableTintList(vpnHeader, ColorStateList.valueOf(when {
            AgentVpn.connected || wireGuardConnected -> 0xFF75E58D.toInt()
            AgentVpn.active || wireGuardActive || vpnBusy -> 0xFFFFCF78.toInt()
            failed -> 0xFFFF7676.toInt()
            else -> 0xFFC3CED8.toInt()
        }))
        vpnHeader.alpha = if (needsProfile && !vpnBusy) 0.65f else 1f
    }

    private fun refreshVpnHeader() {
        vpnRefresh?.cancel()
        vpnRefresh = CoroutineScope(Dispatchers.Main).launch {
            val items = AgentVpn.manage(this@MainActivity, "list").optJSONArray("profiles")
            vpnProfiles = items?.let { list ->
                (0 until list.length()).map(list::getJSONObject).filter(AgentVpn::isConfigured)
            }.orEmpty()
            updateVpnHeader()
        }
    }

    private fun toggleVpnFromHeader() {
        val wireGuard = (application as AiLampApplication).wireGuard
        if (wireGuard.activeMode.value != null) {
            vpnBusy = true
            updateVpnHeader()
            lifecycleScope.launch {
                try {
                    wireGuard.stop()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    quickVpnFailed = true
                    Log.w("AI-Lamp", "Could not stop WireGuard from the drawer", error)
                } finally {
                    vpnBusy = false
                    updateVpnHeader()
                }
            }
            return
        }
        if (AgentVpn.active) {
            AgentVpn.stop(this)
            return
        }
        val preferred = AgentVpn.preferredProfile(this)
        if (preferred.startsWith("wg:")) {
            quickVpnFailed = false
            val profile = runCatching { wireGuard.startProfile(preferred) }.getOrNull()
            if (profile == null) {
                quickVpnFailed = true
                updateVpnHeader()
                return
            }
            val permission = VpnService.prepare(this)
            if (permission == null) startWireGuardFromHeader(profile)
            else {
                vpnBusy = true
                pendingWireGuard = profile
                updateVpnHeader()
                quickVpnPermission.launch(permission)
            }
            return
        }
        val profile = vpnProfiles.firstOrNull { it.optString("id") == preferred } ?: vpnProfiles.singleOrNull()
        when {
            profile != null -> connectVpnFromHeader(profile)
            vpnProfiles.isEmpty() -> showVpnSetupHint()
            else -> AlertDialog.Builder(this)
                .setTitle(R.string.remote_vpn_connections)
                .setMessage(R.string.remote_vpn_pick_profile)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.remote_vpn_open_settings) { _, _ -> openVpnSettings() }
                .show()
        }
    }

    private fun startWireGuardFromHeader(profile: AgentWireGuard.StartProfile) {
        vpnBusy = true
        updateVpnHeader()
        lifecycleScope.launch {
            try {
                (application as AiLampApplication).wireGuard.start(profile.mode, profile.config)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                quickVpnFailed = true
                Log.w("AI-Lamp", "Could not start WireGuard from the drawer", error)
            } finally {
                vpnBusy = false
                updateVpnHeader()
            }
        }
    }

    private fun showVpnSetupHint() {
        val preferences = VoiceSettings.preferences(this)
        val key = "hide_vpn_setup_hint"
        if (preferences.getBoolean(key, false)) return

        val optOut = CheckBox(this).apply { setText(R.string.remote_vpn_hide_setup_hint) }
        val padding = (24 * resources.displayMetrics.density).toInt()
        val footer = android.widget.FrameLayout(this).apply {
            setPadding(padding, 0, padding, 0)
            addView(optOut)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.remote_vpn_connections)
            .setMessage(R.string.remote_vpn_setup_required)
            .setView(footer)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.remote_vpn_open_settings) { _, _ -> openVpnSettings() }
            .create().apply {
                setOnDismissListener {
                    if (optOut.isChecked) preferences.edit().putBoolean(key, true).apply()
                }
                show()
            }
    }

    private fun openVpnSettings() {
        startActivity(Intent(this, RemoteConnectionsActivity::class.java)
            .putExtra(RemoteConnectionsActivity.EXTRA_KIND, "vpn"))
    }

    private fun connectVpnFromHeader(profile: JSONObject) {
        if (vpnBusy || AgentVpn.active) return
        quickVpnFailed = false
        vpnBusy = true
        updateVpnHeader()
        vpnConnect = lifecycleScope.launch {
            try {
                val prepared = AgentVpn.manage(this@MainActivity, "prepare_vpn", JSONObject()
                    .put("id", profile.getString("id")).put("kind", "vpn")
                    .put("settings", profile.getJSONObject("settings")))
                val settings = prepared.getJSONObject("settings")
                val host = settings.getString("host")
                val port = settings.getString("port").toInt()
                val storedPin = settings.optString("certificate_pin")
                val pin = withContext(Dispatchers.IO) { VpnServerCertificate.fingerprint(host, port) }
                val name = profile.getString("name")
                val config = AgentVpn.config(this@MainActivity, settings, prepared.getString("password"), name)
                val request = QuickVpn(config, pin, settings.optBoolean("auto_reconnect"))
                if (pin == storedPin) requestSoftEtherStart(request)
                else {
                    val message = if (storedPin.isEmpty()) getString(R.string.remote_vpn_trust_first,
                        host, port, VpnServerCertificate.display(pin))
                    else getString(R.string.remote_vpn_trust_changed,
                        host, port, VpnServerCertificate.display(storedPin), VpnServerCertificate.display(pin))
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(if (storedPin.isEmpty()) R.string.remote_vpn_trust_title else R.string.remote_vpn_changed_title)
                        .setMessage(message)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.remote_trust_action) { _, _ ->
                            vpnBusy = true
                            updateVpnHeader()
                            lifecycleScope.launch {
                                val updated = JSONObject(profile.toString()).put("settings",
                                    JSONObject(settings.toString()).put("certificate_pin", pin))
                                if (AgentVpn.manage(this@MainActivity, "save", updated).optString("status") == "ok") {
                                    refreshVpnHeader()
                                    requestSoftEtherStart(request)
                                } else {
                                    quickVpnFailed = true
                                    vpnBusy = false
                                    updateVpnHeader()
                                }
                            }
                        }.show()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                quickVpnFailed = true
                Log.w("AI-Lamp", "Could not prepare SoftEther from the drawer", error)
            } finally {
                if (pendingQuickVpn == null) vpnBusy = false
                updateVpnHeader()
            }
        }
    }

    private fun requestSoftEtherStart(request: QuickVpn) {
        val permission = VpnService.prepare(this)
        if (permission == null) {
            vpnBusy = false
            AgentVpn.start(this, request.config, request.pin, request.reconnect)
            updateVpnHeader()
        } else {
            vpnBusy = true
            pendingQuickVpn = request
            updateVpnHeader()
            quickVpnPermission.launch(permission)
        }
    }

    private lateinit var drawerLayout: DrawerLayout
    private lateinit var drawerSurface: View
    private lateinit var navView: NavigationView
    private val permissionsUi by lazy { ConnectionPermissionsUi(this, lifecycleScope) }
    private lateinit var agentPermissions: View
    private var serviceDiagnostics: ServiceDiagnosticsPanel? = null
    private var diagnosticsAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    private var permissionsAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    private lateinit var shellSettings: View
    private lateinit var myAssistantsPage: MyAssistantsPage
    private lateinit var shellSettingsControls: ShellSettingsControls
    private lateinit var agentManagement: View
    private lateinit var voiceChat: VoiceChatPanel
    private lateinit var startup: View
    private lateinit var startupProgress: View
    private lateinit var startupTitle: TextView
    private lateinit var startupHelp: View
    private lateinit var startupRetry: View
    private var pageCommit: CompletableDeferred<Boolean>? = null
    private var ttsBridge: TtsBridge? = null
    private var ttsClient: TtsClient? = null
    private var voiceTurnActive = false
    private var voiceWaitingChatId: String? = null
    private var ttsEnabled = true
    private var lastChatId: String? = null
    private val gatewayPorts get() = (application as AiLampApplication).gatewayPorts
    private val webUiUrl get() = "${gatewayPorts.webOrigin}/webui/"
    private val webUiBuild by lazy {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, 0).lastUpdateTime.toString()
    }

    private val profileTransfer = MutableStateFlow<ExportProgress?>(null)
    private lateinit var chatHandoffOverlay: View
    private var foregroundHandoff: Job? = null
    private var roleHeaderWatch: Job? = null
    private var roleNetworkWatch: Job? = null
    private var nextForegroundHandoff = 0L

    private fun requestForegroundHandoff() {
        if (isRemoteChatActive || !::startup.isInitialized || startup.isVisible || !hasWindowFocus() ||
            exportInProgress.get() ||
            !isNanobotPage(webView.url.orEmpty()) || foregroundHandoff?.isActive == true ||
            (application as AiLampApplication).lanAvailability.outgoingHandoff.value) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < nextForegroundHandoff) return
        nextForegroundHandoff = now + 3000L
        foregroundHandoff = lifecycleScope.launch {
            try {
                if ((application as AiLampApplication).lanAvailability.prepareChat()) {
                    refreshAgentRoleHeader()
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                Log.w("AI-Lamp", "Foreground activity did not take the active role", error)
            }
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) requestForegroundHandoff()
        return super.dispatchTouchEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) requestForegroundHandoff()
        if (!isRemoteChatActive && ::webView.isInitialized && ::voiceChat.isInitialized && !voiceChat.isOpen) {
            if (hasFocus) webView.resumeVoiceFollow() else webView.pauseVoiceFollow()
        }
    }

    private fun refreshAgentRoleHeader() {
        val header = navView.getHeaderView(0)
        val title = header.findViewById<TextView>(R.id.header_agent_role)
        val migration = header.findViewById<ImageView>(R.id.header_agent_migration)
        roleHeaderWatch?.cancel()
        header.findViewById<View>(R.id.header_agent_cloud).isVisible = isRemoteChatActive
        if (isRemoteChatActive) {
            title.text = remoteChat.assistantName ?: getString(R.string.agent_notification_unnamed)
            title.setTextColor(android.graphics.Color.WHITE)
            title.contentDescription = null
            migration.isVisible = false
            return
        }
        roleHeaderWatch = lifecycleScope.launch {
            do {
                val name = withContext(Dispatchers.IO) { VoiceSettings.activeAssistantName(this@MainActivity) }
                title.text = name ?: getString(R.string.agent_notification_unnamed)
                val role = withContext(Dispatchers.IO) {
                    runCatching {
                        if (!Python.isStarted()) return@runCatching null
                        Python.getInstance().getModule("agent_sync_android")
                            .callAttr("runtime_role", filesDir.absolutePath, LanAgentTransfer.id())?.toString()
                    }.getOrNull()
                }
                val local = role == "local"
                val active = role == "master" || local
                val color = if (active) android.graphics.Color.rgb(255, 207, 87)
                    else android.graphics.Color.WHITE
                title.setTextColor(color)
                migration.imageTintList = ColorStateList.valueOf(color)
                val roleDescription = when {
                    local -> getString(R.string.archive_lan_role_local)
                    active -> getString(R.string.archive_lan_role_here)
                    else -> null
                }
                title.contentDescription = roleDescription?.let { "${title.text}. $it" }
                if (!drawerLayout.isDrawerVisible(drawerSurface)) break
                delay(750)
            } while (drawerLayout.isDrawerVisible(drawerSurface))
        }
    }

    private fun watchHeaderMigrationAvailability() {
        val icon = navView.getHeaderView(0).findViewById<ImageView>(R.id.header_agent_migration)
        roleNetworkWatch?.cancel()
        icon.isVisible = false
        if (isRemoteChatActive) return
        roleNetworkWatch = lifecycleScope.launch {
            val lan = (application as AiLampApplication).lanAvailability
            var nextDiscovery = 0L
            while (drawerLayout.isDrawerOpen(drawerSurface)) {
                val now = android.os.SystemClock.elapsedRealtime()
                val discover = now >= nextDiscovery
                icon.isVisible = lan.hasReachablePairedDevice(discover)
                if (discover) nextDiscovery = now + 15_000
                delay(2000)
            }
        }
    }

    private fun freshWebUiPage(page: String, forceReload: Boolean = false): String {
        val uri = Uri.parse(page)
        val builder = uri.buildUpon().clearQuery()
        for (key in uri.queryParameterNames - setOf("alamp_build", "alamp_reload")) {
            for (value in uri.getQueryParameters(key)) builder.appendQueryParameter(key, value)
        }
        builder.appendQueryParameter("alamp_build", webUiBuild)
        if (forceReload) builder.appendQueryParameter("alamp_reload", android.os.SystemClock.elapsedRealtimeNanos().toString())
        return builder.build().toString()
    }


    private var gatewayCheckJob: Job? = null
    private var exportProgressJob: Job? = null
    private val healthClient = OkHttpClient.Builder()
        .callTimeout(2, TimeUnit.SECONDS)
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .build()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applySystemLanguageFallback()
        setContentView(R.layout.activity_main)
        chatHandoffOverlay = layoutInflater.inflate(R.layout.chat_handoff, null).apply {
            isVisible = false
        }
        addContentView(chatHandoffOverlay, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        lifecycleScope.launch {
            val lan = (application as AiLampApplication).lanAvailability
            combine(lan.chatHandoffRunning, lan.outgoingHandoff, profileTransfer, ::Triple)
                .collect { (incoming, outgoing, transfer) ->
                val running = incoming || outgoing || transfer != null
                val label = transfer?.label ?: if (outgoing) R.string.agent_handoff_outgoing
                    else R.string.agent_handoff_in_progress
                val percent = transfer?.percent
                chatHandoffOverlay.findViewById<View>(R.id.chat_handoff_spinner).isVisible = percent == null
                chatHandoffOverlay.findViewById<ProgressBar>(R.id.chat_handoff_bar).apply {
                    isVisible = percent != null
                    progress = percent ?: 0
                }
                chatHandoffOverlay.findViewById<TextView>(R.id.chat_handoff_label).text =
                    if (percent == null) getString(label)
                    else getString(R.string.profile_transfer_with_percent, getString(label), percent)
                ViewCompat.setAccessibilityPaneTitle(chatHandoffOverlay, getString(label))
                chatHandoffOverlay.isVisible = running
                if (running && ::webView.isInitialized) {
                    WindowCompat.getInsetsController(window, webView).hide(WindowInsetsCompat.Type.ime())
                } else if (::navView.isInitialized) {
                    refreshAgentRoleHeader()
                }
            }
        }

        lifecycleScope.launch {
            (application as AiLampApplication).lanAvailability.activeLocally.collect {
                if (::navView.isInitialized) refreshAgentRoleHeader()
            }
        }

        @Suppress("DEPRECATION")
        val installed = packageManager.getPackageInfo(packageName, 0)
        val freshInstall = installed.firstInstallTime == installed.lastUpdateTime &&
            !File(AgentProfileFiles.configDirectory(this), "config.json").exists()
        AgentBackgroundService.initializeDefault(this, freshInstall)
        requestDefaultAgentNotifications = freshInstall
        AgentBackgroundService.initializePython(application as AiLampApplication)
        val voicePacks = File(filesDir, "voice-language-packs")
        if (voicePacks.isDirectory && voicePackCheckStarted.compareAndSet(false, true)) {
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    Python.getInstance().getModule("voice_pack_store")
                        .callAttr("update_installed", voicePacks.absolutePath)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.d("AILampVoice", "Voice language pack update unavailable", e)
                }
            }
        }

        drawerLayout = findViewById(R.id.drawer_layout)
        drawerSurface = findViewById(R.id.drawer_surface)
        navView = findViewById(R.id.nav_view)
        agentPermissions = findViewById(R.id.agent_permissions_panel)
        findViewById<View>(R.id.agent_permissions_back).setOnClickListener { closeAgentPermissions() }
        findViewById<View>(R.id.agent_permissions_pending).setOnClickListener {
            permissionsUi.showMailRequests(openSingle = true)
        }
        shellSettings = findViewById(R.id.shell_settings)
        findViewById<View>(R.id.shell_settings_back).setOnClickListener { showShellSettings(false) }
        findViewById<View>(R.id.shell_settings_home_screen).setOnClickListener { homeScreenControls.configure() }
        findViewById<View>(R.id.gateway_startup_restore_home).setOnClickListener { homeScreenControls.configure() }
        findViewById<Button>(R.id.shell_settings_language).setOnClickListener { chooseAppLanguage() }
        findViewById<SwitchCompat>(R.id.shell_settings_agent_background).apply {
            setOnClickListener {
                if (isChecked) {
                    AgentBackgroundService.setEnabled(this@MainActivity, true)
                    if (Build.VERSION.SDK_INT >= 33 &&
                        ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) !=
                        PackageManager.PERMISSION_GRANTED
                    ) {
                        agentNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    startNanobotGateway()
                    if (startup.isVisible) waitForGateway()
                } else {
                    AgentBackgroundService.leaveBackground(this@MainActivity)
                }
            }
        }
        updateAssistantActivityMode()
        AgentBackgroundService.preferences(this).registerOnSharedPreferenceChangeListener(backgroundModeListener)
        findViewById<SwitchCompat>(R.id.shell_settings_hide_keyboard).apply {
            val preferences = VoiceSettings.preferences(this@MainActivity)
            isChecked = preferences.getBoolean(VoiceSettings.HIDE_WEB_KEYBOARD, false)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean(VoiceSettings.HIDE_WEB_KEYBOARD, checked).apply()
                webView.setKeyboardHidden(checked)
                if (::remoteChat.isInitialized) remoteChat.browser?.setKeyboardHidden(checked)
            }
        }
        findViewById<SwitchCompat>(R.id.shell_settings_app_lock_orientation).apply {
            isChecked = shellPreferences.getBoolean(APP_LOCK_ORIENTATION, false)
            setOnCheckedChangeListener { _, checked ->
                shellPreferences.edit().putBoolean(APP_LOCK_ORIENTATION, checked).apply()
                applyScreenOrientation()
            }
        }
        findViewById<SwitchCompat>(R.id.agent_chat_dark_theme).apply {
            isEnabled = false
            setOnClickListener {
                val chat = displayedChatWebView() ?: return@setOnClickListener
                val theme = if (isChecked) "dark" else "light"
                isEnabled = false
                chat.evaluateJavascript("window.aiLampSetChatTheme?.('$theme') ?? false") { saved ->
                    if (saved == "true" && chat === displayedChatWebView() && agentManagement.isVisible) {
                        showAgentManagement(false, returnToProfiles = false)
                    } else updateChatTheme()
                    if (saved != "true") Toast.makeText(this@MainActivity, R.string.app_loading, Toast.LENGTH_SHORT).show()
                }
            }
        }
        drawerLayout.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateDrawerGestureArea()
        }
        startup = findViewById(R.id.gateway_startup)
        startupProgress = findViewById(R.id.gateway_startup_progress)
        startupTitle = findViewById(R.id.gateway_startup_title)
        startupHelp = findViewById(R.id.gateway_startup_help)
        startupRetry = findViewById(R.id.gateway_startup_retry)
        webView = findViewById(R.id.webview)
        agentManagement = findViewById(R.id.agent_management)
        agentManagementHeading = findViewById(R.id.agent_management_heading)
        setupSettingsSections()
        shellSettingsControls = ShellSettingsControls(this, { voiceChat.applyTextSizes() }, ::headsetSettingChanged)
        shellSettingsControls.bind()
        findViewById<View>(R.id.agent_management_back).setOnClickListener { showAgentManagement(false) }
        findViewById<View>(R.id.shell_settings_user_profile).setOnClickListener {
            if (!exportInProgress.get()) openProfilePersonalization(editUser = true)
        }
        val actions = listOf(
            R.id.agent_profile_selector to { openProfilePersonalization(editUser = false) },
            R.id.agent_management_permissions to { openAgentPermissions(review = permissionRequests > 0) },
            R.id.agent_management_export to { chooseExportDestination() },
            R.id.agent_management_import to { chooseProfileRestore() },
            R.id.agent_management_external_import to {
                AlertDialog.Builder(this)
                    .setTitle(R.string.agent_import_external)
                    .setMessage(R.string.agent_import_external_unavailable)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            },
            R.id.agent_management_model to {
                showConnectedModels { embedding -> openModelSetup(embedding = embedding) }
            },
            R.id.shell_settings_remote_ssh to { openRemoteConnections("ssh") },
            R.id.shell_settings_remote_http to { openRemoteConnections("http") },
            R.id.shell_settings_remote_smb to { openRemoteConnections("smb") },
            R.id.shell_settings_remote_mail to { openRemoteConnections("mail") },
            R.id.shell_settings_remote_vpn to { openRemoteConnections("vpn") },
            R.id.shell_settings_ddns to { openRemoteConnections("ddns") },
            R.id.shell_settings_diagnostics to { openServiceDiagnostics(ServiceDiagnosticsPanel.Page.SERVICES) },
            R.id.shell_settings_model_diagnostics to { openServiceDiagnostics(ServiceDiagnosticsPanel.Page.MODELS) },
            R.id.shell_settings_connection_diagnostics to { openServiceDiagnostics(ServiceDiagnosticsPanel.Page.CONNECTIONS) },
            R.id.agent_chat_appearance to { openChatAppearance() },
            R.id.agent_management_configs to { openAgentEditor(AgentEditorActivity.CONFIGS) },
            R.id.agent_management_prompts to { openAgentEditor(AgentEditorActivity.PROMPTS) },
            R.id.agent_management_system_prompts to { openAgentEditor(AgentEditorActivity.SYSTEM_PROMPTS) },
        ).map { (id, action) ->
            findViewById<View>(id).apply {
                setOnClickListener {
                    if (!exportInProgress.get() && !handleRemoteAssistantAction(id, this)) action()
                }
            }
        }
        when {
            savedInstanceState?.getBoolean(MANAGEMENT_OPEN) == true &&
                !savedInstanceState.getBoolean("my_assistants_open") &&
                savedInstanceState.getString(REMOTE_CHAT_DEVICE) == null -> showAgentManagement(true)
            savedInstanceState?.getBoolean(SETTINGS_OPEN) == true ->
                showShellSettings(true, resourcesOnly = savedInstanceState.getBoolean(RESOURCES_OPEN))
        }
        val exportPanel = findViewById<View>(R.id.export_progress_panel)
        val exportLabel = findViewById<TextView>(R.id.export_progress_label)
        val exportBar = findViewById<ProgressBar>(R.id.export_progress_bar)
        exportProgressJob = CoroutineScope(Dispatchers.Main).launch {
            exportProgress.collect { progress ->
                exportPanel.visibility = if (progress == null) View.GONE else View.VISIBLE
                actions.forEach { it.isEnabled = progress == null }
                if (progress != null) {
                    exportLabel.setText(progress.label)
                    exportBar.isIndeterminate = progress.percent == null
                    progress.percent?.let { exportBar.progress = it }
                }
            }
        }

        navView.getHeaderView(0).findViewById<View>(R.id.header_agent_role).apply {
            setOnClickListener { openCurrentAssistantSettings() }
            ViewCompat.replaceAccessibilityAction(
                this,
                androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK,
                getString(R.string.agent_management_title),
                null,
            )
        }
        vpnHeader = navView.getHeaderView(0).findViewById(R.id.header_vpn)
        vpnHeader.setOnClickListener { toggleVpnFromHeader() }
        vpnHeader.setOnLongClickListener {
            openVpnSettings()
            true
        }
        AgentVpn.observe(vpnMenuObserver)
        lifecycleScope.launch { (application as AiLampApplication).wireGuard.activeMode.collect { updateVpnHeader() } }
        lifecycleScope.launch { (application as AiLampApplication).wireGuard.handshake.collect { updateVpnHeader() } }
        lifecycleScope.launch { (application as AiLampApplication).wireGuard.error.collect { updateVpnHeader() } }
        drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) {
                refreshVpnHeader()
                refreshAgentRoleHeader()
                watchHeaderMigrationAvailability()
                if (!isRemoteChatActive) refreshAssistantList(force = true)
            }

            override fun onDrawerClosed(drawerView: View) {
                roleNetworkWatch?.cancel()
            }
        })
        navView.setNavigationItemSelectedListener { item ->
            val animateDrawer = item.itemId !in setOf(R.id.action_shell_settings, R.id.action_shell_resources)
            drawerLayout.closeDrawer(drawerSurface, animateDrawer)
            handleMenuItem(item)
            true
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        ttsEnabled = VoiceSettings.read(this).enabled
        setupWebView()
        voiceChat = VoiceChatPanel(
            this, findViewById(R.id.voice_chat), ::closeVoiceChat, ::startVoiceInput, ::onVoiceState,
        ) { target -> remoteChat.voiceAvatar(target) }
        remoteChatHost = findViewById(R.id.remote_chat_host)
        remoteChat = RemoteChatPanel(this, remoteChatHost, ::updateRemoteMode, voiceChat::prepareRemoteChat,
            onBrowserReady = { if (agentManagement.isVisible) updateChatTheme() })
        localChatHeader = ChatSessionHeader(findViewById(R.id.local_chat_header), remoteChat::resumeSavedChat)
        assistantList = findViewById(R.id.drawer_assistant_list)
        assistantScroll = findViewById(R.id.drawer_assistant_scroll)
        remoteTargetCaption = findViewById(R.id.drawer_remote_target)
        returnLocal = findViewById(R.id.drawer_return_local)
        disconnectRemote = findViewById(R.id.drawer_disconnect_remote)
        disconnectRemote.setOnClickListener {
            drawerLayout.closeDrawer(drawerSurface)
            remoteChat.disconnect()
        }
        returnLocal.setOnClickListener {
            drawerLayout.closeDrawer(drawerSurface)
            remoteChat.showLocal()
            refreshAssistantList()
        }
        myAssistantsPage = MyAssistantsPage(
            this, ::managedAssistantProfiles, ::showAddAgent,
            { profile, count -> openManagedProfile(profile, count) },
            ::requestWifiNamePermission, ::updateTrustedWifi,
            { if (isRemoteChatActive) remoteChat.deviceName else null },
        ) { showMyAssistants(false) }
        findViewById<View>(R.id.profile_make_active).setOnClickListener { activateManagedProfile() }
        findViewById<View>(R.id.profile_remove).setOnClickListener { removeManagedProfile() }
        updateRemoteMode()
        if (savedInstanceState?.getBoolean("my_assistants_open") == true) {
            showMyAssistants(true)
        }
        remoteChat.restore(savedInstanceState?.getString(REMOTE_CHAT_DEVICE))
        lifecycleScope.launch {
            (application as AiLampApplication).groupRegistry.exclusions.collect { excluded ->
                remoteChat.excludeTargets(excluded)
            }
        }

        lifecycleScope.launch {
            (application as AiLampApplication).groupRegistry.members.collect { members ->
                groupMembers = members
                if (!(application as AiLampApplication).trustedWifi.allowsCurrent()) remoteChat.checkNetworkPolicy()
                if (drawerLayout.isDrawerOpen(drawerSurface)) renderAssistantList()
            }
        }

        lifecycleScope.launch {
            (application as AiLampApplication).remoteAgentManagement.remoteSelections.collect {
                gatewayCheckJob?.cancel()
                openSwitchedAgent()
                voiceChat.restoreHeadsetAfterProfileChange()
            }
        }
        findViewById<View>(R.id.voice_chat_settings).setOnClickListener {
            shellSettingsControls.showVoiceChatSettings {
                if (voiceChat.isOpen) {
                    applyScreenOrientation()
                    voiceChat.applyDisplaySettings()
                }
            }
        }
        val pending = firstRunPreferences.getBoolean(PROFILE_SETUP_PENDING, false)
        if (pending) setShellMenuEnabled(false)
        if (File(AgentProfileFiles.configDirectory(this), "config.json").exists()) {
            startNanobotGateway()
            val previousPage = savedInstanceState
                ?.takeIf { it.getLong(REMOTE_PROFILE_REVISION) == shellPreferences.getLong(REMOTE_PROFILE_REVISION, 0) }
                ?.getString(WEBUI_URL_STATE)?.takeIf(::isNanobotPage)
                ?: shellPreferences.getString(WEBUI_URL_STATE, null)?.takeIf(::isNanobotPage)
            waitForGateway(previousPage ?: webUiUrl)
        } else if (pending) {
            openModelSetup(firstRun = true)
        } else {
            openFirstRunIntro()
        }
        ServiceDiagnosticsPanel.Page.entries.firstOrNull {
            it.name == savedInstanceState?.getString("diagnostic_page")
        }?.let(::openServiceDiagnostics)
        if (intent.getBooleanExtra(PERMISSIONS_OPEN, false)) showPermissionsFromIntent(intent)
        else if (savedInstanceState?.getBoolean(PERMISSIONS_OPEN) == true) openAgentPermissions()
        handleHeadsetPermissionIntent(intent)
    }

    private val updatePreferences by lazy { getSharedPreferences("app_updates", MODE_PRIVATE) }
    private var automaticUpdateChecked = false
    private var updateCheckJob: Job? = null
    private var updateDownloadJob: Job? = null
    private var updateAwaitingPermission: AppReleaseCheck.Release? = null
    private val updateInstallPermission = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val release = updateAwaitingPermission
        updateAwaitingPermission = null
        if (release != null && packageManager.canRequestPackageInstalls()) downloadAppUpdate(release)
    }

    private var pendingAppRelease: AppReleaseCheck.Release? = null

    private fun automaticUpdatesEnabled() = updatePreferences.getBoolean("automatic", true)

    private fun installedAppVersion(): String = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()

    private fun showAbout() {
        val automatic = CheckBox(this).apply {
            setText(R.string.app_update_automatic)
            isChecked = automaticUpdatesEnabled()
            setOnCheckedChangeListener { _, enabled ->
                updatePreferences.edit().putBoolean("automatic", enabled).apply()
                if (!enabled) pendingAppRelease = null
            }
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.about_title)
            .setMessage(getString(R.string.about_description,
                getString(R.string.about_nanobot_version), installedAppVersion()))
            .setView(updateCheckboxContainer(automatic))
            .setNeutralButton(R.string.app_update_check) { _, _ -> checkAppUpdate(manual = true) }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun updateCheckboxContainer(checkBox: CheckBox) = android.widget.FrameLayout(this).apply {
        val padding = (24 * resources.displayMetrics.density).toInt()
        setPadding(padding, 0, padding, 0)
        addView(checkBox)
    }

    private fun checkAppUpdate(manual: Boolean) {
        if (!manual && (automaticUpdateChecked || !automaticUpdatesEnabled())) return
        if (!manual && updateCheckJob?.isActive == true) return
        automaticUpdateChecked = true
        updateCheckJob?.cancel()
        if (manual) Toast.makeText(this, R.string.remote_working, Toast.LENGTH_SHORT).show()
        updateCheckJob = CoroutineScope(Dispatchers.Main).launch {
            val installed = installedAppVersion()
            val apkName = getString(R.string.release_apk_name)
            val found = withContext(Dispatchers.IO) { runCatching { AppReleaseCheck.findUpdate(installed, apkName) } }
            if (manual) {
                val release = found.getOrNull()
                if (release != null) {
                    pendingAppRelease = null
                    showAppUpdate(release)
                } else {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(R.string.app_update_check)
                        .setMessage(if (found.isSuccess) R.string.app_update_current else R.string.app_update_failed)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            } else if (automaticUpdatesEnabled()) {
                pendingAppRelease = found.getOrNull()
                showPendingAppUpdate()
            }
        }
    }

    private fun showPendingAppUpdate() {
        val release = pendingAppRelease ?: return
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        pendingAppRelease = null
        showAppUpdate(release)
    }

    private fun showAppUpdate(release: AppReleaseCheck.Release) {
        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.app_update_available)
            .setMessage(getString(R.string.app_update_offer, release.tag))
            .setNegativeButton(android.R.string.cancel, null)
        if (release.apkSize != null) {
            builder.setPositiveButton(R.string.app_update_install) { _, _ -> downloadAppUpdate(release) }
            builder.setNeutralButton(R.string.app_update_open_release) { _, _ -> openAppRelease(release) }
        } else {
            builder.setPositiveButton(R.string.app_update_open_release) { _, _ -> openAppRelease(release) }
        }
        if (automaticUpdatesEnabled()) {
            builder.setView(updateCheckboxContainer(CheckBox(this).apply {
                setText(R.string.app_update_disable)
                setOnCheckedChangeListener { _, checked ->
                    updatePreferences.edit().putBoolean("automatic", !checked).apply()
                }
            }))
        }
        builder.show()
    }

    private fun openAppRelease(release: AppReleaseCheck.Release) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.url)))
        } catch (_: android.content.ActivityNotFoundException) {
            Toast.makeText(this, R.string.app_update_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun downloadAppUpdate(release: AppReleaseCheck.Release) {
        if (updateDownloadJob?.isCompleted == false) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            try {
                updateAwaitingPermission = release
                updateInstallPermission.launch(
                    Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                )
            } catch (_: android.content.ActivityNotFoundException) {
                updateAwaitingPermission = null
                openAppRelease(release)
            }
            return
        }

        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.app_update_downloading)
            .setView(progress)
            .setNegativeButton(android.R.string.cancel) { _, _ -> updateDownloadJob?.cancel() }
            .setOnCancelListener { updateDownloadJob?.cancel() }
            .show()

        updateDownloadJob = CoroutineScope(Dispatchers.Main).launch {
            try {
                val apk = withContext(Dispatchers.IO) {
                    AppUpdateInstaller.download(applicationContext, release) { percent ->
                        progress.post { progress.progress = percent }
                    }
                }
                AppUpdateInstaller.install(this@MainActivity, apk)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("AppUpdate", "Unable to install update", error)
                val message = if (error is AppUpdateInstaller.IncompatibleApk) {
                    R.string.app_update_incompatible
                } else {
                    R.string.app_update_install_failed
                }
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok, null)
                    .setNeutralButton(R.string.app_update_open_release) { _, _ -> openAppRelease(release) }
                    .show()
            } finally {
                dialog.dismiss()
            }
        }
    }

    private fun handleMenuItem(item: MenuItem) {
        when (item.itemId) {
            R.id.action_voice_chat -> openVoiceChat()
            R.id.action_shell_settings -> showShellSettings(true)
            R.id.action_shell_resources -> showShellSettings(true, resourcesOnly = true)
            R.id.action_home_screen -> homeScreenControls.showMenu()
            R.id.action_ai_group -> showMyAssistants(true)
            R.id.action_about -> showAbout()
        }
    }

    private var orientationBeforeLock: Int? = null

    private fun onVoiceState(state: AgentVoiceController.State, canShowPanel: Boolean) {
        if (isRemoteChatActive) return
        voiceWaitingChatId = state.waitingChatId
        webView.followVoiceReply(voiceWaitingChatId.takeUnless { voiceChat.isOpen })
        val active = state.dictating || state.waiting || state.playing
        if (voiceTurnActive != active) {
            voiceTurnActive = active
            if (active) {
                ttsClient?.stop()
                ttsBridge?.stop()
                lastChatId = null
            } else if (ttsEnabled && canShowPanel) {
                checkUrlAndAttach()
            }
        }
        if (canShowPanel && state.showDraftPanel && !voiceChat.isOpen) openVoiceChat(resumeDraft = true)
    }

    private fun openVoiceChat(resumeDraft: Boolean = false) {
        if (voiceChat.isOpen || exportInProgress.get() || (isRemoteChatActive && remoteChat.busy) ||
            (!isRemoteChatActive && startup.isVisible)) return
        val chat = displayedChatWebView() ?: return
        val remote = if (isRemoteChatActive) remoteChat.voiceTarget ?: return else null
        val url = chat.url.orEmpty()
        val uri = Uri.parse(url)
        val route = uri.encodedFragment.orEmpty()
        val isNewChat = route in setOf("", "/", "/new")
        val chatId = if (route.startsWith("/chat/")) extractChatId(url) else null
        if (!resumeDraft && ((remote == null && !isNanobotPage(url)) || (chatId == null && !isNewChat))) {
            AlertDialog.Builder(this)
                .setTitle(R.string.voice_chat_title)
                .setMessage(R.string.voice_open_chat)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        if (shellSettings.visibility == View.VISIBLE) showShellSettings(false)
        ttsClient?.stop()
        lastChatId = null
        ttsBridge?.stop()
        WindowCompat.getInsetsController(window, webView).hide(WindowInsetsCompat.Type.ime())
        chat.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        setShellMenuEnabled(false)
        applyScreenOrientation(voiceOpen = true)
        voiceChat.open(chatId, resumeDraft, remote)
        webView.followVoiceReply(null)
    }

    private fun applyScreenOrientation(voiceOpen: Boolean = voiceChat.isOpen) {
        val locked = shellPreferences.getBoolean(APP_LOCK_ORIENTATION, false) ||
            (voiceOpen && VoiceSettings.lockOrientation(this))
        if (locked) {
            if (orientationBeforeLock == null) {
                orientationBeforeLock = requestedOrientation
                requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LOCKED
            }
        } else {
            orientationBeforeLock?.let { requestedOrientation = it }
            orientationBeforeLock = null
        }
    }

    private fun closeVoiceChat() {
        val chat = displayedChatWebView()
        val newChat = voiceChat.close(restoreHeadset = !isRemoteChatActive)
        webView.followVoiceReply(voiceWaitingChatId)
        webView.resumeVoiceFollow()
        applyScreenOrientation(voiceOpen = false)
        chat?.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        setShellMenuEnabled(true)
        if (newChat != null) {
            val route = "/chat/${Uri.encode("websocket:$newChat")}"
            chat?.evaluateJavascript("window.location.hash = ${JSONObject.quote(route)};", null)
        } else if (ttsEnabled) {
            checkUrlAndAttach()
        }
    }

    private fun startVoiceInput() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED) {
            voiceChat.startListening()
        } else {
            voicePermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private var contextWindowJob: Job? = null

    private fun loadContextWindowSlider() {
        contextWindowJob?.cancel()
        val slider = findViewById<SeekBar>(R.id.agent_context_window_slider)
        val label = findViewById<TextView>(R.id.agent_context_window_label)
        val input = findViewById<EditText>(R.id.agent_context_window_input)
        slider.setOnSeekBarChangeListener(null)
        input.onFocusChangeListener = null
        input.setOnEditorActionListener(null)
        slider.isEnabled = false
        input.isEnabled = false
        input.error = null
        input.text.clear()
        label.setText(R.string.agent_context_window_title)
        val profile = editingProfile
        val remote = isRemoteChatActive
        val remoteRequest = if (remote) remoteChat.profileSettingsRequest(profile?.asRemoteAgent(), "context") else null
        val request: suspend (Int?) -> Int = { tokens ->
            val changes = tokens?.let { JSONObject().put("tokens", it) }
            if (remote) {
                checkNotNull(remoteRequest)(changes).getInt("tokens")
            } else withContext(Dispatchers.IO) {
                val python = Python.getInstance()
                if (profile == null) {
                    val setup = python.getModule("model_setup")
                    if (tokens != null) setup.callAttr("save_context_window", filesDir.absolutePath, tokens)
                    setup.callAttr("context_window", filesDir.absolutePath).toInt()
                } else {
                    val app = application as AiLampApplication
                    val result = python.getModule("start_gateway")
                        .callAttr("local_profile_operation", filesDir.absolutePath, profile.id, "context",
                            changes?.toString(), app.remoteAgentManagement).toString()
                    JSONObject(result).getInt("tokens")
                }
            }
        }
        contextWindowJob = lifecycleScope.launch {
            try {
                configureContextSlider(request(null), request)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                label.setText(R.string.agent_context_window_read_failed)
            }
        }
    }

    private fun configureContextSlider(tokens: Int, request: suspend (Int?) -> Int) {
        val slider = findViewById<SeekBar>(R.id.agent_context_window_slider)
        val label = findViewById<TextView>(R.id.agent_context_window_label)
        val input = findViewById<EditText>(R.id.agent_context_window_input)
        val minimum = 64_000
        val maximum = 512_000
        val step = 1_000
        slider.max = (maximum - minimum) / step
        var saved = tokens
        val numberFormat = java.text.NumberFormat.getNumberInstance(resources.configuration.locales[0])

        fun showValue(value: Int) {
            label.text = getString(R.string.agent_context_window_value, numberFormat.format(value / 1_000.0))
            input.error = null
            input.setText(value.toString())
        }

        fun showSaved() {
            showValue(saved)
            slider.progress = ((saved - minimum + step / 2) / step).coerceIn(0, slider.max)
        }

        fun save(value: Int) {
            if (value == saved) return
            slider.isEnabled = false
            input.isEnabled = false
            contextWindowJob = lifecycleScope.launch {
                try {
                    saved = request(value)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, R.string.agent_context_window_save_failed, Toast.LENGTH_SHORT).show()
                }
                showSaved()
                slider.isEnabled = true
                input.isEnabled = true
            }
        }

        fun saveInput(): Boolean {
            if (!input.isEnabled) return false
            val value = input.text.toString().toIntOrNull()
            if (value == null || value !in minimum..maximum) {
                input.error = getString(R.string.agent_context_window_range, minimum, maximum)
                return false
            }
            save(value)
            return true
        }

        showSaved()
        slider.isEnabled = true
        input.isEnabled = true
        input.setOnEditorActionListener { _, action, _ ->
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            if (saveInput()) {
                getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
                input.clearFocus()
            }
            true
        }
        input.setOnFocusChangeListener { _, focused -> if (!focused) saveInput() }

        var tracking = false
        var changed = false
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val value = minimum + progress * step
                showValue(value)
                if (tracking) changed = true else save(value)
            }

            override fun onStartTrackingTouch(view: SeekBar) {
                tracking = true
                changed = false
            }

            override fun onStopTrackingTouch(view: SeekBar) {
                tracking = false
                if (changed) save(minimum + view.progress * step)
            }
        })
    }

    private fun setupSettingsSections() {
        val sections = mapOf(
            "context" to (R.id.agent_context_window_label to R.id.agent_section_context_body),
            "quick" to (R.id.agent_section_quick_heading to R.id.agent_section_quick_body),
            "remote" to (R.id.shell_section_remote_heading to R.id.shell_section_remote_body),
            "shell_interface" to (R.id.shell_section_interface_heading to R.id.shell_section_interface_body),
            "shell_voice" to (R.id.shell_section_voice_heading to R.id.shell_section_voice_body),
            "shell_diagnostics" to (R.id.shell_section_diagnostics_heading to R.id.shell_section_diagnostics_body),
            "shell_additional" to (R.id.shell_section_additional_heading to R.id.shell_section_additional_body),
            "archive" to (R.id.agent_section_archive_heading to R.id.agent_section_archive_body),
            "advanced" to (R.id.agent_section_advanced_heading to R.id.agent_section_advanced_body),
            "my_devices" to (R.id.my_devices_heading to R.id.my_devices_body),
            "my_profiles" to (R.id.my_profiles_heading to R.id.my_profiles_body),
        )
        for ((section, views) in sections) {
            val (headingId, bodyId) = views
            val heading = findViewById<Button>(headingId)
            val body = findViewById<View>(bodyId)
            val preference = "agent_section_expanded_$section"

            fun render(expanded: Boolean) {
                body.isVisible = expanded
                val icon = if (expanded) R.drawable.ic_section_collapse else R.drawable.ic_section_expand
                heading.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, icon, 0)
                val state = if (expanded) R.string.agent_section_expanded else R.string.agent_section_collapsed
                ViewCompat.setStateDescription(heading, getString(state))
            }

            render(shellPreferences.getBoolean(preference, section in setOf("my_devices", "my_profiles")))
            heading.setOnClickListener {
                val expanded = !body.isVisible
                if (!expanded && body.hasFocus()) {
                    body.findFocus()?.let { focused ->
                        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(focused.windowToken, 0)
                        focused.clearFocus()
                    }
                }
                render(expanded)
                if (section == "my_devices" && ::myAssistantsPage.isInitialized) {
                    myAssistantsPage.networkSectionChanged(expanded)
                }
                shellPreferences.edit().putBoolean(preference, expanded).apply()
            }
        }
    }

    private fun handleRemoteAssistantAction(id: Int, view: View): Boolean {
        val selected = editingProfile
        if (editingDeviceId != null && editingDeviceId != remoteChat.deviceId) return true
        if (!isRemoteChatActive) {
            if (selected == null || selected.active) return false
            when (id) {
                R.id.agent_management_permissions -> openAgentPermissions(name = selected.name, request = { changes ->
                    withContext(Dispatchers.IO) {
                        val app = application as AiLampApplication
                        val result = Python.getInstance().getModule("start_gateway")
                            .callAttr("local_profile_operation", filesDir.absolutePath, selected.id, "permissions",
                                changes?.toString(), app.remoteAgentManagement).toString()
                        JSONObject(result)
                    }
                })
                R.id.agent_management_model -> openLocalProfileModels(selected.id)
                else -> return false
            }
            return true
        }
        val remote = RemoteAssistantSettings(this, remoteChat, selected?.asRemoteAgent())
        val title = (view as? TextView)?.text?.toString() ?: getString(R.string.agent_management_title)
        when (id) {
            R.id.agent_profile_selector -> {
                val device = remoteChat.deviceId
                val assistant = selected?.id ?: remoteChat.assistantId
                remote.profile(false, getString(R.string.profile_assistant)) { profile ->
                    if (agentManagement.isVisible && remoteChat.deviceId == device &&
                        (editingProfile?.id ?: remoteChat.assistantId) == assistant) {
                        val name = (profile.opt("agent_name") as? String).orEmpty()
                        editingProfile = editingProfile?.copy(name = name)
                        showSettingsAssistantName(name)
                    }
                }
            }
            R.id.agent_management_permissions -> {
                val request = remoteChat.profileSettingsRequest(selected?.asRemoteAgent(), "permissions")
                if (request != null) {
                    openAgentPermissions(name = selected?.name ?: remoteChat.assistantName, request = request)
                } else Toast.makeText(this, R.string.remote_unavailable, Toast.LENGTH_SHORT).show()
            }
            R.id.agent_management_model -> {
                val request = remoteChat.modelSettingsRequest(selected?.asRemoteAgent())
                if (request != null) showConnectedModels(request = { kind, identifier, _ -> request(kind, identifier) })
                else Toast.makeText(this, R.string.remote_unavailable, Toast.LENGTH_SHORT).show()
            }
            R.id.agent_management_prompts -> remote.prompts("prompts", title)
            R.id.agent_management_system_prompts -> remote.prompts("system-prompts", title)
            R.id.agent_management_configs,
            R.id.agent_management_external_import -> {
                AlertDialog.Builder(this).setTitle(title).setMessage(R.string.remote_settings_on_host)
                    .setPositiveButton(android.R.string.ok, null).show()
            }
            else -> return false
        }
        return true
    }

    private fun MyAssistantsPage.Profile.asRemoteAgent() =
        RemoteAgentClient.Agent(id, name, active, running)

    private suspend fun managedAssistantProfiles(): List<MyAssistantsPage.Profile> =
        if (isRemoteChatActive) remoteChat.profiles().map {
            MyAssistantsPage.Profile(it.id, it.name.ifBlank { getString(R.string.voice_assistant) }, it.active, it.running)
        } else agentProfiles().map { MyAssistantsPage.Profile(it.id, it.name, it.active, it.running) }

    private var currentAssistantSettingsJob: Job? = null
    private var returnToAssistantList = true

    private fun openCurrentAssistantSettings() {
        if (exportInProgress.get() || remoteChat.busy || currentAssistantSettingsJob?.isActive == true) return
        val device = remoteChat.deviceId
        val assistant = remoteChat.assistantId
        currentAssistantSettingsJob = lifecycleScope.launch {
            val profiles = try {
                managedAssistantProfiles()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("AI-Lamp", "Cannot load current assistant settings", error)
                emptyList()
            }
            if (!drawerLayout.isDrawerOpen(drawerSurface) || exportInProgress.get() || remoteChat.busy ||
                device != remoteChat.deviceId || assistant != remoteChat.assistantId) return@launch
            val current = profiles.firstOrNull { if (device == null) it.active else it.id == assistant }
            if (current == null) {
                Toast.makeText(this@MainActivity, R.string.assistant_profile_missing, Toast.LENGTH_SHORT).show()
                return@launch
            }
            drawerLayout.closeDrawer(drawerSurface, false)
            openManagedProfile(current, profiles.size, fromAssistantList = false)
        }
    }

    private fun openManagedProfile(profile: MyAssistantsPage.Profile, count: Int, fromAssistantList: Boolean = true) {
        editingProfile = profile
        editingDeviceId = if (isRemoteChatActive) remoteChat.deviceId else null
        editableProfileCount = count
        returnToAssistantList = fromAssistantList
        myAssistantsPage.show(false)
        showAgentManagement(true)
    }

    private fun activateManagedProfile() {
        if (exportInProgress.get() || remoteChat.busy) return
        val profile = editingProfile?.takeUnless { it.active } ?: return
        val destination = editingDeviceId
        val host = if (destination == null) getString(R.string.assistant_this_device) else remoteChat.deviceName ?: return
        val current = if (destination == null)
            localChatName ?: localAssistants.firstOrNull { it.active }?.name else remoteChat.assistantName
        val message = if (current.isNullOrBlank()) getString(R.string.profile_activate_confirm, profile.name, host)
            else getString(R.string.profile_replace_active_confirm, profile.name, current, host)
        AlertDialog.Builder(this).setMessage(message)
            .setPositiveButton(R.string.profile_make_active) { _, _ ->
                lifecycleScope.launch {
                    groupMembers = remoteChat.groupRoster()
                    if (editingProfile?.id != profile.id || editingDeviceId != destination) return@launch
                    val alreadyLocal = destination != null && agentProfiles().any { it.id == profile.id && it.running }
                    if (alreadyLocal || groupMembers.any { it.reachable && it.device.id != destination &&
                            it.agents.any { agent -> agent.id == profile.id && agent.running } }) {
                        Toast.makeText(this@MainActivity, R.string.assistant_remote_running, Toast.LENGTH_SHORT).show()
                    } else if (destination == null) {
                        changeAgent(profile.id)
                    } else if (destination == remoteChat.deviceId) {
                        remoteChat.activateAssistant(profile.asRemoteAgent()) {
                            editingProfile = profile.copy(active = true)
                            showAgentManagement(true)
                        }
                    }
                }
            }.setNegativeButton(R.string.cancel, null).show()
    }

    private fun removeManagedProfile() {
        val profile = editingProfile ?: return
        val destination = editingDeviceId
        lifecycleScope.launch {
            val profiles = try {
                if (destination == null) agentProfiles().map {
                    MyAssistantsPage.Profile(it.id, it.name, it.active, it.running)
                } else remoteChat.profiles().map {
                    MyAssistantsPage.Profile(it.id, it.name, it.active, it.running)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                Toast.makeText(this@MainActivity, R.string.remote_unavailable, Toast.LENGTH_LONG).show()
                return@launch
            }
            if (editingProfile?.id != profile.id || editingDeviceId != destination) return@launch
            val selected = profiles.firstOrNull { it.id == profile.id } ?: return@launch
            val replacement = profiles.firstOrNull { it.id != profile.id } ?: return@launch
            val message = if (selected.active)
                getString(R.string.profile_remove_active_confirm, selected.name, replacement.name)
            else getString(R.string.assistant_delete_confirm, selected.name)
            AlertDialog.Builder(this@MainActivity).setMessage(message)
                .setPositiveButton(R.string.assistant_delete) { _, _ ->
                    if (editingProfile?.id != profile.id || editingDeviceId != destination) return@setPositiveButton
                    if (destination == null) deleteAssistant(selected.id, selected.active)
                    else if (destination == remoteChat.deviceId) {
                        remoteChat.deleteAssistant(selected.asRemoteAgent()) { showAgentManagement(false) }
                    }
                }.setNegativeButton(R.string.cancel, null).show()
        }
    }

    private fun showSettingsAssistantName(name: String) {
        agentManagementHeading.text = name
        findViewById<Button>(R.id.profile_make_active).apply {
            text = name
            contentDescription = "${getString(R.string.profile_make_active)}: $name"
        }
    }

    private fun showAgentManagement(open: Boolean, returnToProfiles: Boolean = true) {
        val previous = editingProfile
        val scoped = if (open) previous else null
        if (open) {
            if (scoped?.active != false) updateChatTheme()
            loadContextWindowSlider()
            if (scoped != null) showSettingsAssistantName(scoped.name)
            else if (isRemoteChatActive) showSettingsAssistantName(remoteChat.assistantName.orEmpty())
            else {
                showSettingsAssistantName("")
                lifecycleScope.launch {
                    runCatching { agentProfiles() }.getOrNull()?.firstOrNull { it.active }?.let {
                        if (agentManagement.isVisible && !isRemoteChatActive && editingProfile == null) {
                            showSettingsAssistantName(it.name)
                        }
                    }
                }
            }
        }
        val active = open && scoped?.active != false
        findViewById<View>(R.id.agent_management_active_icon).isVisible = active
        ViewCompat.setStateDescription(agentManagementHeading, if (active) getString(R.string.group_active_profile) else null)
        val canActivate = scoped?.active == false
        findViewById<View>(R.id.profile_make_active).isVisible = canActivate
        agentManagementHeading.isVisible = !canActivate
        findViewById<View>(R.id.profile_remove).isVisible = scoped != null && editableProfileCount > 1
        for (id in listOf(R.id.agent_chat_appearance, R.id.agent_chat_dark_theme, R.id.agent_management_external_import)) {
            findViewById<View>(id).isVisible = scoped?.active != false
        }
        findViewById<Button>(R.id.agent_management_import).setText(R.string.profile_restore_archive)
        findViewById<View>(R.id.agent_management_configs).isVisible = !isRemoteChatActive
        findViewById<View>(R.id.agent_management_import).isVisible = scoped != null
        findViewById<View>(R.id.agent_management_export).isVisible = scoped != null || !isRemoteChatActive
        if (!open) {
            findViewById<EditText>(R.id.agent_context_window_input).onFocusChangeListener = null
            contextWindowJob?.cancel()
        }
        agentManagement.isVisible = open
        watchPermissionRequests(open && scoped?.active != false)
        if (!open && previous != null) {
            editingProfile = null
            editingDeviceId = null
            if (returnToProfiles && returnToAssistantList) {
                showMyAssistants(true)
                return
            }
        }
        updateChatSurface()
        setShellMenuEnabled(!open)
    }

    private var permissionRequests = 0
    private var permissionWatch: Job? = null

    private fun watchPermissionRequests(open: Boolean) {
        permissionWatch?.cancel()
        if (!open) return
        val button = findViewById<Button>(R.id.agent_management_permissions)
        val label = getString(R.string.agent_permissions)
        fun render(count: Int) {
            permissionRequests = count
            button.text = if (count > 0) getString(R.string.agent_permissions_pending_label, label, count) else label
            button.contentDescription = if (count > 0) "$label. ${getString(R.string.agent_approval_count, count)}" else null
        }
        render(0)
        permissionWatch = lifecycleScope.launch {
            while (isActive) {
                val count = if (isRemoteChatActive) remoteChat.pendingApprovals()
                    else AgentVpn.manage(this@MainActivity, "mail_signal").optJSONArray("requests")?.length()
                render(count ?: 0)
                delay(1_500)
            }
        }
    }

    private suspend fun agentProfiles(): List<AgentEntry> = withContext(Dispatchers.IO) {
        val result = org.json.JSONArray(Python.getInstance().getModule("start_gateway")
            .callAttr("list_agent_profiles", filesDir.absolutePath).toString())
        List(result.length()) { index ->
            val row = result.getJSONObject(index)
            val name = if (row.isNull("name")) "" else row.optString("name").trim()
            val label = name.ifBlank { getString(R.string.agent_profile_numbered, index + 1) }
            AgentEntry(row.getString("id"), label, row.optBoolean("active"), row.optBoolean("running"))
        }
    }

    private fun refreshAssistantList(force: Boolean = false) {
        if (assistantListJob?.isActive == true || isRemoteChatActive) return
        assistantListJob = lifecycleScope.launch {
            try {
                coroutineScope {
                    launch {
                        groupMembers = (application as AiLampApplication).groupRegistry.refresh(force = force)
                        renderAssistantList()
                    }
                    localAssistants = agentProfiles()
                    renderAssistantList()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("AI-Lamp", "Cannot refresh group assistants", error)
            } finally {
                assistantList.post { renderAssistantList() }
            }
        }
    }

    private fun renderAssistantList() {
        assistantList.removeAllViews()
        val divider = findViewById<View>(R.id.drawer_assistant_divider)
        divider.isVisible = false
        if (isRemoteChatActive) return
        val themeColor = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, themeColor, true)
        val maxHeight = resources.displayMetrics.heightPixels / 3
        val density = resources.displayMetrics.density
        val rowHeight = (48 * density).toInt()
        fun row(label: String, inactive: Boolean = false, openChat: Boolean = false, clicked: () -> Unit) {
            assistantList.addView(TextView(this).apply {
                text = label
                gravity = android.view.Gravity.CENTER
                val sidePadding = (12 * density).toInt()
                setPaddingRelative(sidePadding, 0, sidePadding, 0)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                textSize = 15f
                val indicatorSize = ((if (inactive) 8 else 18) * density).toInt()
                val indicator = when {
                    openChat -> {
                        contentDescription = getString(R.string.assistant_open_chat, label)
                        requireNotNull(ContextCompat.getDrawable(this@MainActivity, R.drawable.ic_remote_open_chat))
                            .mutate().apply { setTint(context.getColor(R.color.shell_accent)) }
                    }
                    inactive -> android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setStroke(density.toInt().coerceAtLeast(1), currentTextColor)
                    }
                    else -> requireNotNull(ContextCompat.getDrawable(this@MainActivity, R.drawable.ic_assistant_running))
                }
                indicator.setBounds(0, 0, indicatorSize, indicatorSize)
                // Reserve equal space on both sides so the name itself stays centered.
                val balance = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT).apply {
                    setBounds(0, 0, indicatorSize, indicatorSize)
                }
                setCompoundDrawablesRelative(indicator, null, balance, null)
                compoundDrawablePadding = (12 * density).toInt()
                if (themeColor.resourceId != 0) setBackgroundResource(themeColor.resourceId)
                isFocusable = true
                isEnabled = !remoteChat.busy
                setOnClickListener { clicked() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowHeight))
        }
        val visible = mutableSetOf<String>()
        localAssistants.firstOrNull { it.active }?.let { visible.add(it.id) }
        val reachableMembers = groupMembers.filter { it.reachable }.sortedByDescending { member ->
            member.agents.any { it.running && remoteChat.hasOpenChat(member.device.id, it.id) }
        }
        for (member in reachableMembers) {
            for (agent in member.agents.filter { it.running }) {
                if (!visible.add(agent.id)) continue
                row(agent.name.ifBlank { getString(R.string.voice_assistant) },
                    openChat = remoteChat.hasOpenChat(member.device.id, agent.id)) {
                    drawerLayout.closeDrawer(drawerSurface)
                    remoteChat.openAssistant(member.device, agent.id, activate = false)
                }
            }
        }
        val known = localAssistants.map { it.id to it.name } +
            groupMembers.filter { it.reachable }.flatMap { it.agents }.map { it.id to it.name }
        for ((id, name) in known) {
            if (!visible.add(id)) continue
            row(name.ifBlank { getString(R.string.voice_assistant) }, inactive = true) {
                chooseAssistantAfterRefresh(id, name.ifBlank { getString(R.string.voice_assistant) })
            }
        }
        divider.isVisible = assistantList.childCount > 0
        assistantScroll.layoutParams = assistantScroll.layoutParams.apply {
            height = minOf(maxHeight, assistantList.childCount * rowHeight)
        }
    }

    private fun chooseAssistantAfterRefresh(id: String, name: String) {
        val refresh = assistantListJob?.takeIf { it.isActive }
        if (refresh == null) {
            chooseAssistantHost(id, name)
            return
        }
        val pending = AlertDialog.Builder(this)
            .setMessage(R.string.assistant_checking_hosts)
            .setNegativeButton(R.string.cancel, null)
            .create()
        val selection = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                refresh.join()
                if (pending.isShowing && drawerLayout.isDrawerVisible(drawerSurface)) {
                    pending.dismiss()
                    chooseAssistantHost(id, name)
                }
            } finally {
                pending.dismiss()
            }
        }
        pending.setOnDismissListener { if (!selection.isCompleted) selection.cancel() }
        pending.show()
        selection.start()
    }

    private fun chooseAssistantHost(id: String, name: String) {
        if (isRemoteChatActive || remoteChat.busy || localAssistants.any { it.id == id && it.active }) return
        val running = groupMembers.firstOrNull { member ->
            member.reachable && member.agents.any { it.id == id && it.running }
        }
        if (running != null) {
            drawerLayout.closeDrawer(drawerSurface)
            remoteChat.openAssistant(running.device, id, activate = false)
            return
        }
        val hasLocalProfile = localAssistants.any { it.id == id }
        val reachable = groupMembers.filter { it.reachable }
        val sources = reachable.filter { member -> member.agents.any { it.id == id } }
            .map { RemoteAgentClient.Source(it.device, it.archivePort) }
        val interfaces = LanAgentTransfer.interfaces(this)
        val localSources = sources.mapNotNull { source ->
            LanAgentTransfer.forAddress(interfaces, source.device.origin.host)?.let { source to it }
        }
        val localAvailable = hasLocalProfile || localSources.isNotEmpty()
        val remote = reachable.mapNotNull { member ->
            if (member.agents.any { it.id == id }) return@mapNotNull member to null
            val route = LanAgentTransfer.forAddress(interfaces, member.device.origin.host) ?: return@mapNotNull null
            val localSource = if (hasLocalProfile) {
                RemoteAgentClient.parseAddress(route.address)?.let {
                    RemoteAgentClient.Source(RemoteAgentClient.Device(LanAgentTransfer.id(), "", it), route.port)
                }
            } else null
            val source = localSource ?: localSources.firstOrNull { (source, sourceRoute) ->
                source.device.id != member.device.id && sourceRoute == route
            }?.first
            source?.let { member to it }
        }.sortedByDescending { (member, _) -> member.agents.any { it.running } }
        if (!localAvailable && remote.isEmpty()) {
            Toast.makeText(this, R.string.assistant_profile_missing, Toast.LENGTH_LONG).show()
            return
        }
        val localName = getString(R.string.assistant_this_device)
        val inactive = getString(R.string.assistant_no_running)
        val localCurrent = localAssistants.firstOrNull { it.active }?.name
        fun selectHost(choice: Pair<GroupRegistry.Member, RemoteAgentClient.Source?>?) {
            val member = choice?.first
            val current = if (member == null) localCurrent else member.agents.firstOrNull { it.running }?.name
            val device = member?.device?.name ?: localName
            val open = {
                drawerLayout.closeDrawer(drawerSurface)
                if (member == null) {
                    if (hasLocalProfile) changeAgent(id)
                    else copyAssistantHere(id, localSources.first().first)
                } else {
                    remoteChat.openAssistant(member.device, id, activate = true, source = choice?.second)
                }
            }
            if (current.isNullOrBlank()) open()
            else AlertDialog.Builder(this)
                .setMessage(getString(R.string.assistant_replace_on_host, name, current, device))
                .setPositiveButton(android.R.string.ok) { _, _ -> open() }
                .setNegativeButton(R.string.cancel, null).show()
        }
        if (localAvailable && remote.isEmpty()) {
            selectHost(null)
            return
        }
        val labels = remote.map { (member, _) ->
            getString(R.string.assistant_host_caption, member.device.name,
                member.agents.firstOrNull { it.running }?.name ?: inactive)
        }
        val hosts = if (localAvailable)
            listOf(getString(R.string.assistant_host_caption, localName, localCurrent ?: inactive)) + labels else labels
        AlertDialog.Builder(this).setTitle(getString(R.string.assistant_choose_host, name))
            .setItems(hosts.toTypedArray()) { _, index ->
                val member = if (localAvailable && index == 0) null
                    else remote[index - if (localAvailable) 1 else 0]
                selectHost(member)
            }.setNegativeButton(R.string.cancel, null).show()
    }

    private fun copyAssistantHere(id: String, source: RemoteAgentClient.Source) {
        if (!exportInProgress.compareAndSet(false, true)) return
        fun report(progress: ExportProgress) {
            profileTransfer.value = progress
            exportProgress.value = progress
        }
        report(ExportProgress(R.string.profile_transfer_receiving))
        lifecycleScope.launch {
            try {
                val management = (application as AiLampApplication).remoteAgentManagement
                val device = source.device
                check(management.copyProfile(id, LanAgentTransfer.Peer(device.origin.host, device.name, device.id),
                    source.archivePort.takeIf { it > 0 },
                    { percent ->
                        report(if (percent < 100) ExportProgress(R.string.profile_transfer_receiving, percent)
                            else ExportProgress(R.string.profile_transfer_installing))
                    },
                    { withContext(Dispatchers.Main) { resetProfileVoice() } }))
                report(ExportProgress(R.string.profile_transfer_starting_here))
                openSwitchedAgent()
                gatewayCheckJob?.join()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("AI-Lamp", "Cannot copy assistant from the group", error)
                Toast.makeText(this@MainActivity, R.string.archive_import_failed, Toast.LENGTH_LONG).show()
            } finally {
                profileTransfer.value = null
                exportProgress.value = null
                exportInProgress.set(false)
                if (!isDestroyed) voiceChat.restoreHeadsetAfterProfileChange()
            }
        }
    }

    private fun showAddAgent(number: Int) {
        val remote = if (isRemoteChatActive) remoteChat.archiveSource() ?: return else null
        AlertDialog.Builder(this)
            .setTitle(R.string.agent_profile_add)
            .setItems(arrayOf(getString(R.string.agent_profile_create), getString(R.string.agent_import_archive))) { _, choice ->
                if (remote != null && remote.device.id != remoteChat.deviceId) return@setItems
                if (choice == 0) {
                    if (remote == null) createProfile(getString(R.string.agent_profile_numbered, number))
                    else RemoteAssistantSettings(this, remoteChat).create { myAssistantsPage.refreshProfiles() }
                } else {
                    pendingArchiveSource = remote
                    newAgentArchive.launch(arrayOf("application/zip", "application/octet-stream"))
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun createProfile(name: String) {
        lifecycleScope.launch {
            try {
                val id = withContext(Dispatchers.IO) {
                    Python.getInstance().getModule("start_gateway")
                        .callAttr("create_agent_profile", filesDir.absolutePath, name).toString()
                }
                myAssistantsPage.refreshProfiles()
                val profiles = agentProfiles()
                profiles.firstOrNull { it.id == id }?.let {
                    openManagedProfile(MyAssistantsPage.Profile(it.id, it.name, it.active, it.running), profiles.size)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                Toast.makeText(this@MainActivity, R.string.agent_profile_switch_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun deleteAssistant(id: String, active: Boolean) {
        if (!exportInProgress.compareAndSet(false, true)) return
        exportProgress.value = ExportProgress(R.string.assistant_deleting)
        if (active) resetProfileVoice()
        lifecycleScope.launch {
            try {
                val switched = (application as AiLampApplication).lanAvailability.withProfileChange {
                    withContext(Dispatchers.IO) {
                        Python.getInstance().getModule("start_gateway")
                            .callAttr("delete_agent_profile", filesDir.absolutePath, id).toBoolean()
                    }
                }
                if (editingProfile?.id == id && agentManagement.isVisible) showAgentManagement(false)
                if (switched) openSwitchedAgent()
                if (myAssistantsPage.isOpen) myAssistantsPage.refreshProfiles()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("AI-Lamp", "Cannot delete assistant profile", error)
                Toast.makeText(this@MainActivity, R.string.assistant_delete_failed, Toast.LENGTH_LONG).show()
            } finally {
                exportProgress.value = null
                exportInProgress.set(false)
                if (active) voiceChat.restoreHeadsetAfterProfileChange()
            }
        }
    }

    private fun changeAgent(id: String) {
        if (!exportInProgress.compareAndSet(false, true)) return
        exportProgress.value = ExportProgress(R.string.agent_profile_switching)
        gatewayCheckJob?.cancel()
        resetProfileVoice()
        lifecycleScope.launch {
            try {
                (application as AiLampApplication).lanAvailability.withProfileChange {
                    withContext(Dispatchers.IO) {
                        check((application as AiLampApplication).remoteAgentManagement.selectProfile(id))
                    }
                }
                val stay = editingProfile?.takeIf { it.id == id }
                openSwitchedAgent()
                if (stay != null) openManagedProfile(stay.copy(active = true), editableProfileCount, returnToAssistantList)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("AI-Lamp", "Cannot switch agent profile", error)
                Toast.makeText(this@MainActivity, R.string.agent_profile_switch_failed, Toast.LENGTH_LONG).show()
            } finally {
                exportProgress.value = null
                exportInProgress.set(false)
                voiceChat.restoreHeadsetAfterProfileChange()
            }
        }
    }

    private fun openSwitchedAgent() {
        shellPreferences.edit().remove(WEBUI_URL_STATE).apply()
        resetProfileVoice()
        ttsEnabled = VoiceSettings.read(this).enabled
        ttsBridge?.reloadSettings()
        if (agentManagement.isVisible) showAgentManagement(false)
        refreshAgentRoleHeader()
        refreshLocalChatName()
        refreshAssistantList()
        if (::myAssistantsPage.isInitialized && myAssistantsPage.isOpen) myAssistantsPage.refreshProfiles()
        waitForGateway()
    }

    private fun resetProfileVoice() {
        foregroundHandoff?.cancel()
        nextForegroundHandoff = 0L
        voiceChat.resetForProfileChange()
        voiceTurnActive = false
        voiceWaitingChatId = null
        applyScreenOrientation(voiceOpen = false)
        webView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        webView.followVoiceReply(null)
        lastChatId = null
        ttsClient?.stop()
        ttsBridge?.stop()
    }

    private var showingResources = false

    private fun showMyAssistants(open: Boolean) {
        if (open) {
            val remote = isRemoteChatActive
            findViewById<View>(R.id.my_devices_body).isVisible =
                !remote && shellPreferences.getBoolean("agent_section_expanded_my_devices", true)
            findViewById<View>(R.id.my_profiles_body).isVisible =
                remote || shellPreferences.getBoolean("agent_section_expanded_my_profiles", true)
        }
        myAssistantsPage.show(open)
        updateChatSurface()
        setShellMenuEnabled(!open)
    }

    private fun showShellSettings(open: Boolean, resourcesOnly: Boolean = false) {
        if (open) {
            showingResources = resourcesOnly
            findViewById<TextView>(R.id.shell_settings_title)
                .setText(if (resourcesOnly) R.string.shell_resources_title else R.string.shell_settings_title)
            findViewById<View>(R.id.shell_app_sections).isVisible = !resourcesOnly
            findViewById<View>(R.id.shell_resource_sections).isVisible = resourcesOnly
            findViewById<View>(R.id.shell_resources_scope).isVisible = resourcesOnly && isRemoteChatActive
            shellSettings.findViewById<android.widget.ScrollView>(R.id.shell_settings_scroll).scrollTo(0, 0)
            if (!resourcesOnly) {
                updateAssistantActivityMode()
                updateAppLanguageLabel()
                shellSettingsControls.updateRecognitionLanguage()
            }
        }
        shellSettings.visibility = if (open) View.VISIBLE else View.GONE
        updateChatSurface()
        setShellMenuEnabled(!open)
    }

    private val wifiNamePermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        updateTrustedWifi()
        if (::myAssistantsPage.isInitialized) myAssistantsPage.refreshWifiRow()
    }

    private fun requestWifiNamePermission() {
        wifiNamePermission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    private fun updateTrustedWifi() {
        val app = application as AiLampApplication
        app.trustedWifi.refreshSsid()
        app.lanWebAccess.refresh()
        if (::remoteChat.isInitialized && !app.trustedWifi.allowsCurrent()) remoteChat.checkNetworkPolicy()
    }

    private fun openChatAppearance() {
        val chat = displayedChatWebView()
        if (chat?.url == null || (!isRemoteChatActive && !isNanobotPage(chat.url.orEmpty()))) {
            Toast.makeText(this, R.string.app_starting, Toast.LENGTH_SHORT).show()
            return
        }
        showAgentManagement(false, returnToProfiles = false)
        chat.evaluateJavascript("location.hash = '/settings?section=appearance';", null)
    }

    private fun updateChatTheme() {
        val toggle = findViewById<SwitchCompat>(R.id.agent_chat_dark_theme)
        toggle.isEnabled = false
        val chat = displayedChatWebView() ?: return
        if (chat.url == null || (!isRemoteChatActive && !isNanobotPage(chat.url.orEmpty()))) return
        chat.evaluateJavascript("window.aiLampGetChatTheme?.() ?? null") { theme ->
            if (chat === displayedChatWebView() && (theme == "\"light\"" || theme == "\"dark\"")) {
                toggle.isChecked = theme == "\"dark\""
                toggle.isEnabled = true
            }
        }
    }

    private fun displayedChatWebView(): WebView? =
        if (isRemoteChatActive) remoteChat.browser else webView

    private fun updateChatSurface() {
        val showChat = !shellSettings.isVisible && !agentManagement.isVisible &&
            !agentPermissions.isVisible && serviceDiagnostics == null &&
            !(::myAssistantsPage.isInitialized && myAssistantsPage.isOpen)
        webView.visibility = if (showChat && !isRemoteChatActive) View.VISIBLE else View.INVISIBLE
        if (::remoteChatHost.isInitialized) remoteChatHost.isVisible = showChat && isRemoteChatActive
        if (::localChatHeader.isInitialized) {
            // Keep the local viewport stable while the remote WebView is retained.
            localChatHeader.view.visibility = when {
                !remoteChat.hasSavedChat -> View.GONE
                showChat && !isRemoteChatActive -> View.VISIBLE
                else -> View.INVISIBLE
            }
            updateChatHeaders()
        }
    }

    private fun updateChatHeaders() {
        val localName = localChatName ?: localAssistants.firstOrNull { it.active }?.name
            ?: getString(R.string.agent_notification_unnamed)
        localChatHeader.render(localName, remoteChat.savedAssistantName, remoteChat.busy)
        if (isRemoteChatActive) remoteChat.renderHeader(localName)
    }

    private fun refreshLocalChatName() {
        localChatNameJob?.cancel()
        localChatNameJob = lifecycleScope.launch {
            localChatName = withContext(Dispatchers.IO) { VoiceSettings.activeAssistantName(this@MainActivity) }
            updateChatHeaders()
        }
    }

    private var remoteManagementDevice: String? = null
    private var remoteManagementAgent: String? = null

    private fun updateRemoteMode() {
        val active = isRemoteChatActive
        val remoteName = if (active) remoteChat.assistantName ?: getString(R.string.agent_notification_unnamed) else null
        val remoteDisplay = (application as AiLampApplication).remoteAssistantName
        val nameChanged = remoteDisplay.value != remoteName
        remoteDisplay.value = remoteName
        if (active && nameChanged && showingRemoteChat) refreshAgentRoleHeader()
        findViewById<View>(R.id.shell_resources_scope).isVisible = showingResources && active
        assistantScroll.isVisible = !active
        remoteTargetCaption.text = remoteChat.caption
        remoteTargetCaption.isVisible = active
        returnLocal.isVisible = active
        returnLocal.isEnabled = !remoteChat.busy
        disconnectRemote.isVisible = active
        disconnectRemote.isEnabled = !remoteChat.busy
        if (active) {
            val localName = localAssistants.firstOrNull { it.active }?.name
            returnLocal.text = if (localName.isNullOrBlank()) getString(R.string.assistant_return_local)
                else getString(R.string.assistant_return_to_name, localName)
            disconnectRemote.text = getString(R.string.assistant_disconnect_from_name, remoteName)
        }
        renderAssistantList()
        val surface = ContextCompat.getColor(this, if (active) R.color.remote_surface else R.color.shell_surface)
        listOf(drawerSurface, navView, shellSettings, agentManagement).forEach {
            it.setBackgroundColor(surface)
        }
        updateChatSurface()
        if (active && agentManagement.isVisible && editingProfile == null) {
            showSettingsAssistantName(remoteChat.assistantName.orEmpty())
            if (!remoteChat.busy &&
                (remoteChat.deviceId != remoteManagementDevice || remoteChat.assistantId != remoteManagementAgent)) {
                remoteManagementDevice = remoteChat.deviceId
                remoteManagementAgent = remoteChat.assistantId
                watchPermissionRequests(true)
                lifecycleScope.launch { if (agentManagement.isVisible && isRemoteChatActive) loadContextWindowSlider() }
            }
        }
        if (editingDeviceId != null && editingDeviceId != remoteChat.deviceId && agentManagement.isVisible) {
            showAgentManagement(false)
        }
        if (active == showingRemoteChat) return
        showingRemoteChat = active
        refreshAgentRoleHeader()
        if (active) {
            foregroundHandoff?.cancel()
            lastChatId = null
            webView.pauseVoiceFollow()
            ttsClient?.stop()
            ttsBridge?.stop()
            setShellMenuEnabled(!agentManagement.isVisible && !shellSettings.isVisible)
        } else {
            remoteManagementDevice = null
            remoteManagementAgent = null
            voiceChat.resumeHeadsetControls()
            if (startupRetry.isVisible) {
                startNanobotGateway()
                waitForGateway()
            }
            checkUrlAndAttach()
        }
    }

    private fun migrateChatTextZoom() {
        val preferences = VoiceSettings.preferences(this)
        val key = "web_chat_text_zoom"
        if (!preferences.contains(key)) return
        val zoom = preferences.getInt(key, 100).coerceIn(70, 150)
        webView.evaluateJavascript("window.aiLampMigrateChatZoom?.($zoom) ?? false") { migrated ->
            if (migrated == "true") preferences.edit().remove(key).apply()
        }
    }

    private fun setShellMenuEnabled(enabled: Boolean) {
        val canOpen = enabled && !(::myAssistantsPage.isInitialized && myAssistantsPage.isOpen)
        val mode = if (canOpen) DrawerLayout.LOCK_MODE_UNLOCKED else DrawerLayout.LOCK_MODE_LOCKED_CLOSED
        drawerLayout.setDrawerLockMode(mode, drawerSurface)
        updateDrawerGestureArea()
    }

    private fun updateDrawerGestureArea() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val width = drawerLayout.width
        if (width == 0 || drawerLayout.getDrawerLockMode(drawerSurface) != DrawerLayout.LOCK_MODE_UNLOCKED) {
            drawerLayout.systemGestureExclusionRects = emptyList()
            return
        }

        val rightInset = ViewCompat.getRootWindowInsets(drawerLayout)
            ?.getInsets(WindowInsetsCompat.Type.systemGestures())?.right ?: 0
        val edgeWidth = maxOf(rightInset, (24 * resources.displayMetrics.density).toInt())
        val edgeHeight = (160 * resources.displayMetrics.density).toInt()
        // Reserve the upper-right edge for the drawer and leave the rest for Android Back.
        drawerLayout.systemGestureExclusionRects = listOf(
            Rect((width - edgeWidth).coerceAtLeast(0), 0, width, minOf(edgeHeight, drawerLayout.height))
        )
    }

    private fun openFirstRunIntro(returning: Boolean = false) {
        setShellMenuEnabled(false)
        showFirstRunIntro(
            returning,
            onStart = {
                showFirstRunApiKeyHelp(
                    onBack = { openFirstRunIntro(returning = true) },
                    onLater = ::continueWithoutModel,
                ) {
                    firstRunPreferences.edit().putBoolean(PROFILE_SETUP_PENDING, true).apply()
                    openModelSetup(firstRun = true)
                }
            },
            onLater = ::continueWithoutModel,
            onImport = { openFirstRunRestore(::chooseAgentArchive) },
            onReceive = { openFirstRunRestore(::openLanTransferScreen) },
        )
    }

    private fun openFirstRunRestore(openRestore: () -> Unit) {
        continueWithoutModel()
        showAgentManagement(true)
        val archiveHeading = findViewById<Button>(R.id.agent_section_archive_heading)
        if (!findViewById<View>(R.id.agent_section_archive_body).isVisible) archiveHeading.performClick()
        archiveHeading.post {
            archiveHeading.requestRectangleOnScreen(Rect(0, 0, archiveHeading.width, archiveHeading.height))
        }
        openRestore()
    }

    private fun chooseAgentArchive() {
        firstRunArchiveSource.launch(arrayOf("application/zip", "application/octet-stream"))
    }

    private fun openLocalProfileModels(profileId: String) {
        showConnectedModels(request = { kind, identifier, remove ->
            val python = Python.getInstance()
            val path = python.getModule("start_gateway")
                .callAttr("local_model_config_path", filesDir.absolutePath, profileId).toString()
            val models = python.getModule("connected_models")
            if (kind != null) {
                models.callAttr(if (remove) "remove_model" else "set_primary", filesDir.absolutePath, kind, identifier, path)
            }
            JSONObject(models.callAttr("list_models", filesDir.absolutePath, path).toString())
        }, allowRemoval = true) { embedding -> openModelSetup(embedding = embedding, profileId = profileId) }
    }

    private fun openModelSetup(firstRun: Boolean = false, embedding: Boolean = false, profileId: String? = null) {
        fun reopenModels() {
            if (profileId == null) showConnectedModels { next -> openModelSetup(embedding = next) }
            else openLocalProfileModels(profileId)
        }
        CoroutineScope(Dispatchers.Main).launch {
            try {
                showModelSetup(firstRun, embedding, onSaved = {
                    if (firstRun) {
                        startNanobotGateway()
                        waitForGateway()
                    } else {
                        reopenModels()
                    }
                }, onBack = {
                    if (firstRun) {
                        firstRunPreferences.edit().remove(PROFILE_SETUP_PENDING).apply()
                        openFirstRunIntro(returning = true)
                    } else {
                        reopenModels()
                    }
                }, onContinueWithoutModel = if (firstRun) ::continueWithoutModel else null, profileId = profileId)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (!isDestroyed) {
                    Toast.makeText(this@MainActivity, R.string.model_setup_failed, Toast.LENGTH_LONG).show()
                    if (firstRun) {
                        startup.isVisible = true
                        startupProgress.isVisible = false
                        startupTitle.setText(R.string.model_setup_title)
                        startupRetry.isVisible = true
                        startupRetry.setOnClickListener { openModelSetup(firstRun = true) }
                    }
                }
            }
        }
    }

    private fun continueWithoutModel() {
        firstRunPreferences.edit().remove(PROFILE_SETUP_PENDING).apply()
        setShellMenuEnabled(true)
        startNanobotGateway()
        waitForGateway()
    }

    private fun restartGatewayAndOpenChat() {
        startupProgress.isVisible = true
        startupTitle.setText(R.string.app_starting)
        CoroutineScope(Dispatchers.Main).launch {
            try {
                withContext(Dispatchers.IO) {
                    Python.getInstance().getModule("start_gateway")
                        .callAttr("restart_gateway", filesDir.absolutePath)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("AI-Lamp", "Gateway restart failed (${error.javaClass.simpleName})")
            }
            if (!isDestroyed) waitForGateway()
        }
    }

    private fun openServiceDiagnostics(page: ServiceDiagnosticsPanel.Page) {
        if (serviceDiagnostics != null) return
        val host = findViewById<android.widget.FrameLayout>(R.id.service_diagnostics_host)
        val panel = ServiceDiagnosticsPanel(this, page)
        diagnosticsAccessibility = webView.importantForAccessibility
        webView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        shellSettings.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setShellMenuEnabled(false)
        serviceDiagnostics = panel
        host.addView(panel.view)
        host.isVisible = true
        updateChatSurface()
        panel.open(::closeServiceDiagnostics)
    }

    private fun closeServiceDiagnostics() {
        serviceDiagnostics?.close()
        serviceDiagnostics = null
        findViewById<android.widget.FrameLayout>(R.id.service_diagnostics_host).apply {
            isVisible = false
            removeAllViews()
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        webView.importantForAccessibility = diagnosticsAccessibility
        shellSettings.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        updateChatSurface()
        setShellMenuEnabled(!agentManagement.isVisible && !shellSettings.isVisible && !voiceChat.isOpen)
    }

    private var scopedPermissions = false

    internal fun openAgentPermissions(
        review: Boolean = false,
        name: String? = null,
        request: (suspend (JSONObject?) -> JSONObject)? = null,
    ) {
        drawerLayout.closeDrawer(drawerSurface, false)
        if (!agentPermissions.isVisible) {
            permissionsAccessibility = webView.importantForAccessibility
            webView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            WindowCompat.getInsetsController(window, webView).hide(WindowInsetsCompat.Type.ime())
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            agentPermissions.isVisible = true
            scopedPermissions = request != null
            updateChatSurface()
            setShellMenuEnabled(false)
            findViewById<View>(R.id.agent_permissions_pending).isVisible = request == null
            val list = findViewById<LinearLayout>(R.id.agent_permissions_list)
            list.removeAllViews()
            permissionsUi.refresh(list, request)
            val title = findViewById<TextView>(R.id.agent_permissions_title)
            title.text = if (name.isNullOrBlank()) getString(R.string.agent_permissions)
                else getString(R.string.agent_permissions_named, name)
            if (request == null) lifecycleScope.launch {
                val name = withContext(Dispatchers.IO) {
                    runCatching {
                        Python.getInstance().getModule("start_gateway")
                            .callAttr("read_agent_voice_profile").asList()[0]?.toString()
                    }.getOrNull()
                }
                if (agentPermissions.isVisible && !scopedPermissions && !name.isNullOrBlank()) {
                    title.text = getString(R.string.agent_permissions_named, name)
                }
            }
        }
        if (review) permissionsUi.showMailRequests(openSingle = true)
    }

    private fun closeAgentPermissions() {
        permissionsUi.cancelRefresh()
        agentPermissions.isVisible = false
        updateChatSurface()
        if (serviceDiagnostics == null) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        webView.importantForAccessibility = permissionsAccessibility
        setShellMenuEnabled(serviceDiagnostics == null && !agentManagement.isVisible && !shellSettings.isVisible && !voiceChat.isOpen)
    }

    private fun showPermissionsFromIntent(intent: Intent) {
        if (!intent.getBooleanExtra(PERMISSIONS_OPEN, false)) return
        val review = intent.getBooleanExtra(OPEN_APPROVALS, false)
        intent.removeExtra(PERMISSIONS_OPEN)
        intent.removeExtra(OPEN_APPROVALS)
        openAgentPermissions(review)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        showPermissionsFromIntent(intent)
        handleHeadsetPermissionIntent(intent)
    }

    private fun openRemoteConnections(kind: String) {
        startActivity(Intent(this, RemoteConnectionsActivity::class.java)
            .putExtra(RemoteConnectionsActivity.EXTRA_KIND, kind))
    }

    private fun openProfilePersonalization(editUser: Boolean) {
        val targetProfile = if (editUser) null else editingProfile?.id
        assistantPersonalization.launch(Intent(this, AgentProfileActivity::class.java)
            .putExtra(AgentProfileActivity.EDIT_USER, editUser)
            .putExtra(AgentProfileActivity.TARGET_PROFILE, targetProfile))
    }

    private fun openAgentEditor(section: String) {
        agentEditor.launch(Intent(this, AgentEditorActivity::class.java)
            .putExtra(AgentEditorActivity.SECTION, section)
            .putExtra(AgentProfileActivity.TARGET_PROFILE, editingProfile?.id)
            .putExtra("inactive_profile", editingProfile?.active == false))
    }

    private fun chooseProfileRestore() {
        val profile = editingProfile ?: return
        val remote = remoteChat.archiveSource().takeIf { editingDeviceId != null }
        if (editingDeviceId != null && (remote == null || remote.device.id != editingDeviceId)) {
            Toast.makeText(this, R.string.remote_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        pendingArchiveProfile = profile
        pendingArchiveSource = remote
        importSource.launch(arrayOf("application/zip", "application/octet-stream"))
    }

    private fun prepareAgentImport(source: Uri, addProfile: Boolean = false, target: MyAssistantsPage.Profile? = null,
                                   remote: RemoteAgentClient.Source? = null) {
        CoroutineScope(Dispatchers.Main).launch {
            val encrypted = try {
                withContext(Dispatchers.IO) {
                    val magic = byteArrayOf(65, 73, 76, 65, 77, 80, 0, 1)
                    val input = contentResolver.openInputStream(source)
                        ?: throw IOException("Cannot open selected archive")
                    input.use { stream -> magic.all { stream.read() == it.toInt() } }
                }
            } catch (_: IOException) {
                Toast.makeText(this@MainActivity, R.string.archive_import_failed, Toast.LENGTH_LONG).show()
                return@launch
            } catch (_: SecurityException) {
                Toast.makeText(this@MainActivity, R.string.archive_import_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            if (isDestroyed) return@launch
            if (encrypted) askBundlePassword(exporting = false) { importAgent(source, it, addProfile, target, remote) }
            else importAgent(source, addProfile = addProfile, target = target, remote = remote)
        }
    }

    private suspend fun savedBundlePassword(): String? = withContext(Dispatchers.IO) {
        runCatching { BundlePasswordStore.read(applicationContext) }.getOrNull()
    }

    private fun rememberBundlePassword(password: String) {
        val context = applicationContext
        CoroutineScope(Dispatchers.Main).launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching { BundlePasswordStore.save(context, password) }.isSuccess
            }
            if (!saved) Toast.makeText(context, R.string.archive_password_save_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun askBundlePassword(exporting: Boolean, onPassword: (String) -> Unit) {
        CoroutineScope(Dispatchers.Main).launch {
            val saved = savedBundlePassword()
            if (!isDestroyed) showBundlePassword(exporting, saved, onPassword)
        }
    }

    private fun showBundlePassword(exporting: Boolean, saved: String?, onPassword: (String) -> Unit) {
        val fields = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, 0)
        }
        val input = EditText(this).apply {
            setHint(R.string.archive_password)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
            isSaveEnabled = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            }
            setText(saved)
        }
        fields.addView(input)
        fields.addView(CheckBox(this).apply {
            setText(R.string.archive_password_show)
            setOnCheckedChangeListener { _, visible ->
                input.transformationMethod = if (visible) null else PasswordTransformationMethod.getInstance()
                input.setSelection(input.length())
            }
        })
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (exporting) R.string.archive_encrypt else R.string.archive_password)
            .setView(fields)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(if (exporting) R.string.archive_choose_destination else android.R.string.ok, null)
            .create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener { input.text.clear() }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val password = input.text.toString()
            when {
                exporting && password.length < 12 -> input.setError(getString(R.string.archive_password_short))
                password.isEmpty() -> input.setError(getString(R.string.archive_password_required))
                else -> {
                    dialog.dismiss()
                    onPassword(password)
                }
            }
        }
    }

    private suspend fun offerToRememberImportedPassword(password: String) {
        val saved = savedBundlePassword()
        if (saved == password || isDestroyed) return
        AlertDialog.Builder(this)
            .setMessage(if (saved == null) R.string.archive_password_remember else R.string.archive_password_replace)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ -> rememberBundlePassword(password) }
            .show()
    }

    private fun importAgent(source: Uri, password: String? = null, addProfile: Boolean = false,
                            target: MyAssistantsPage.Profile? = null,
                            remote: RemoteAgentClient.Source? = null) {
        if (!exportInProgress.compareAndSet(false, true)) return
        val context = applicationContext
        exportProgress.value = ExportProgress(R.string.archive_reading)
        CoroutineScope(Dispatchers.Main).launch {
            try {
                val affectsActive = remote == null && !addProfile &&
                    (target == null || agentProfiles().any { it.id == target.id && it.active })
                val imported = withContext(Dispatchers.IO) {
                    val archive = File.createTempFile("alamp-import-", ".bundle", context.cacheDir)
                    try {
                        val input = context.contentResolver.openInputStream(source)
                            ?: throw IOException("Cannot open selected archive")
                        input.use { stream -> archive.outputStream().use { stream.copyTo(it) } }
                        if (remote != null) {
                            val (wifi, peer) = profileArchivePeer(remote)
                            val status = LanAgentTransfer.restore(wifi, peer, archive,
                                if (addProfile) "new" else checkNotNull(target).id, password,
                                { LanAgentTransfer.interfaces(context).any { it.network == wifi.network && it.address == wifi.address } },
                                { percent -> exportProgress.value = ExportProgress(R.string.archive_reading, percent) })
                            return@withContext JSONObject().put("status", status)
                        }
                        exportProgress.value = ExportProgress(R.string.archive_unpack)
                        (application as AiLampApplication).lanAvailability.withProfileChange {
                            if (affectsActive) withContext(Dispatchers.Main) { resetProfileVoice() }
                            val gateway = Python.getInstance().getModule("start_gateway")
                            val result = gateway.callAttr("import_agent", context.filesDir.absolutePath,
                                archive.absolutePath, ExportStageReporter(), password, RemoteCredentialCodec(),
                                Kwarg("add_profile", addProfile), Kwarg("target_profile", target?.id))
                            if (addProfile) JSONObject(result.toString())
                            else JSONObject().put("status", if (result.toBoolean()) "restored" else "decryption_failed")
                        }
                    } finally {
                        archive.delete()
                    }
                }
                if (imported.getString("status") == "decryption_failed") {
                    Toast.makeText(context, R.string.archive_decryption_failed, Toast.LENGTH_LONG).show()
                    return@launch
                }
                if (addProfile && imported.getString("status") == "exists") {
                    Toast.makeText(context, R.string.agent_profile_exists, Toast.LENGTH_LONG).show()
                    return@launch
                }
                if (!isDestroyed) {
                    if (affectsActive) waitForGateway()
                    if (remote?.device?.id == remoteChat.deviceId && target?.id == remoteChat.assistantId && remote != null) {
                        remoteChat.reloadChatAfterArchive()
                    }
                    if (myAssistantsPage.isOpen) myAssistantsPage.refreshProfiles()
                }
                Toast.makeText(context, getString(R.string.archive_imported), Toast.LENGTH_LONG).show()
                if (password != null) offerToRememberImportedPassword(password)
            } catch (e: Exception) {
                Log.w(getString(R.string.app_name), "Agent import failed (${e.javaClass.simpleName})")
                Toast.makeText(context, getString(R.string.archive_import_failed), Toast.LENGTH_LONG).show()
            } finally {
                exportProgress.value = null
                exportInProgress.set(false)
                if (!isDestroyed) voiceChat.restoreHeadsetAfterProfileChange()
            }
        }
    }

    private val lanTransferScreen = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) {
            openSwitchedAgent()
            voiceChat.restoreHeadsetAfterProfileChange()
        }
    }

    internal fun openLanTransferScreen() {
        lanTransferScreen.launch(Intent(this, LanTransferActivity::class.java))
    }

    private fun chooseExportDestination() {
        if (exportInProgress.get()) {
            Toast.makeText(this, getString(R.string.archive_export_busy), Toast.LENGTH_SHORT).show()
            return
        }
        val profile = editingProfile
        val remote = remoteChat.archiveSource().takeIf { editingDeviceId != null }
        if (editingDeviceId != null) {
            if (remote == null || remote.device.id != editingDeviceId || profile == null) {
                Toast.makeText(this, R.string.remote_unavailable, Toast.LENGTH_SHORT).show()
                return
            }
            AlertDialog.Builder(this)
                .setTitle(R.string.agent_export)
                .setMessage(R.string.archive_export_remote_mode)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.archive_encrypt) { _, _ ->
                    askBundlePassword(exporting = true) { password ->
                        pendingExportPassword = password
                        pendingArchiveProfile = profile
                        pendingArchiveSource = remote
                        exportDestination.launch(archiveName("ailamp"))
                    }
                }
                .show()
            return
        }
        pendingArchiveSource = null
        AlertDialog.Builder(this)
            .setTitle(R.string.agent_export)
            .setMessage(R.string.archive_export_mode)
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.archive_plain) { _, _ -> chooseLocalExport(profile) }
            .setPositiveButton(R.string.archive_encrypt) { _, _ ->
                askBundlePassword(exporting = true) { password ->
                    pendingExportPassword = password
                    pendingArchiveProfile = profile
                    exportDestination.launch(archiveName("ailamp"))
                }
            }
            .show()
    }

    private fun archiveName(extension: String): String {
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())
        return "AI-Lamp-agent-$date.$extension"
    }

    private fun chooseLocalExport(profile: MyAssistantsPage.Profile?) {
        var includeSsh = false
        AlertDialog.Builder(this)
            .setTitle(R.string.archive_plain)
            .setMultiChoiceItems(arrayOf(getString(R.string.archive_include_ssh)), booleanArrayOf(false)) { _, _, checked ->
                includeSsh = checked
            }
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.archive_choose_destination) { _, _ ->
                pendingPlainExport = includeSsh
                pendingArchiveProfile = profile
                localExportDestination.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/zip"
                    putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                    putExtra(Intent.EXTRA_TITLE, archiveName("zip"))
                })
            }
            .show()
    }

    private fun profileArchivePeer(source: RemoteAgentClient.Source): Pair<LanAgentTransfer.Wifi, LanAgentTransfer.Peer> {
        val host = source.device.origin.host
        val wifi = LanAgentTransfer.forAddress(this, host) ?: throw IOException("Device network unavailable")
        return wifi.copy(port = source.archivePort.takeIf { it > 0 } ?: wifi.port) to
            LanAgentTransfer.Peer(host, source.device.name, source.device.id)
    }

    private fun exportAgent(destination: Uri, password: String? = null, includeSsh: Boolean = false,
                            profileId: String? = null, remote: RemoteAgentClient.Source? = null) {
        if (!exportInProgress.compareAndSet(false, true)) return
        val context = applicationContext
        exportProgress.value = ExportProgress(R.string.archive_preparing)
        CoroutineScope(Dispatchers.Main).launch {
            val message = try {
                withContext(Dispatchers.IO) {
                    VoiceSettings.seedPortable(context)
                    val archive = File.createTempFile("alamp-agent-", ".bundle", context.cacheDir)
                    try {
                        if (remote == null) {
                            Python.getInstance().getModule("start_gateway").callAttr(
                                "export_agent", context.filesDir.absolutePath, archive.absolutePath, ExportStageReporter(),
                                password, includeSsh, RemoteCredentialCodec(), Kwarg("profile_id", profileId))
                        } else {
                            val (wifi, peer) = profileArchivePeer(remote)
                            val raw = File.createTempFile("alamp-remote-", ".zip", context.cacheDir)
                            try {
                                LanAgentTransfer.download(wifi, peer, raw,
                                    { LanAgentTransfer.interfaces(context).any { it.network == wifi.network && it.address == wifi.address } }, checkNotNull(profileId)) {
                                    exportProgress.value = ExportProgress(R.string.archive_preparing, it)
                                }
                                Python.getInstance().getModule("bundle_crypto").callAttr("encrypt_archive",
                                    raw.absolutePath, archive.absolutePath, checkNotNull(password))
                            } finally {
                                raw.delete()
                            }
                        }
                        exportProgress.value = ExportProgress(R.string.archive_writing, 0)
                        val output = context.contentResolver.openOutputStream(destination, "wt")
                            ?: throw IOException("Cannot open selected destination")
                        val total = archive.length()
                        var written = 0L
                        output.use { stream ->
                            archive.inputStream().use { input ->
                                val buffer = ByteArray(256 * 1024)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    stream.write(buffer, 0, count)
                                    written += count
                                    val percent = (written * 100 / total).toInt()
                                    if (exportProgress.value?.percent != percent) {
                                        exportProgress.value = ExportProgress(R.string.archive_writing, percent)
                                    }
                                }
                            }
                            exportProgress.value = ExportProgress(R.string.archive_finishing)
                        }
                    } finally {
                        archive.delete()
                    }
                }
                if (password != null) rememberBundlePassword(password)
                getString(R.string.archive_exported)
            } catch (e: Exception) {
                Log.w(getString(R.string.app_name), "Agent export failed (${e.javaClass.simpleName})")
                getString(R.string.archive_export_failed)
            } finally {
                exportProgress.value = null
                exportInProgress.set(false)
            }
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        window.decorView.post { showPendingAppUpdate() }
    }

    private fun isHomeLaunch(): Boolean =
        intent.hasCategory(Intent.CATEGORY_HOME) || intent.component?.className == HomeScreenControls.COMPONENT_NAME

    private fun refreshHomeScreenControls() {
        if (!::navView.isInitialized) return
        val active = homeScreenControls.refresh()
        navView.menu.findItem(R.id.action_home_screen).isVisible = active
        findViewById<View>(R.id.gateway_startup_restore_home).isVisible = active
        findViewById<Button>(R.id.shell_settings_home_screen)
            .setText(if (active) R.string.home_screen_restore else R.string.home_screen_enable)
    }

    override fun onResume() {
        super.onResume()
        updateTrustedWifi()
        refreshLocalChatName()
        applyScreenOrientation()
        if (isHomeLaunch()) {
            regularChat?.get()?.takeUnless { it === this || it.isFinishing }?.finish()
        } else {
            regularChat = WeakReference(this)
        }
        refreshHomeScreenControls()
        if (agentManagement.isVisible) watchPermissionRequests(true)
        if (!isRemoteChatActive && ::voiceChat.isInitialized) voiceChat.resumeHeadsetControls()
        requestForegroundHandoff()
        updateAssistantActivityMode()
        refreshVpnHeader()
        applySystemLanguageFallback()
        val preferences = VoiceSettings.preferences(this)
        val hideKeyboard = preferences.getBoolean(VoiceSettings.HIDE_WEB_KEYBOARD, false)
        webView.setKeyboardHidden(hideKeyboard)
        remoteChat.browser?.setKeyboardHidden(hideKeyboard)
        voiceChat.applyTextSizes()
        val enabled = VoiceSettings.read(this).enabled
        ttsBridge?.reloadSettings()
        if (enabled == ttsEnabled) return
        ttsEnabled = enabled
        if (enabled) {
            checkUrlAndAttach()
        } else {
            lastChatId = null
            ttsClient?.stop()
        }
    }

    private fun installChatHandoffHook(view: WebView) {
        view.evaluateJavascript("""
            (() => {
                if (window.aiLampChatHandoffResult) return;
                let pending = false;
                let replay = false;
                let resume;
                const composer = ".thread-composer-input textarea";
                window.aiLampChatHandoffResult = (allowed) => {
                    if (!pending) return;
                    pending = false;
                    const action = resume;
                    resume = undefined;
                    if (!allowed) return;
                    replay = true;
                    try { action(); } finally { replay = false; }
                };
                const gate = (event, action) => {
                    if (replay) return;
                    event.preventDefault();
                    event.stopImmediatePropagation();
                    if (pending) return;
                    pending = true;
                    resume = action;
                    AiLampChatHandoff.prepare(true);
                };
                document.addEventListener("submit", (event) => {
                    const form = event.target;
                    if (!form.querySelector?.(composer)) return;
                    gate(event, () => {
                        if (form.isConnected) {
                            if (typeof form.requestSubmit === "function") form.requestSubmit();
                            else form.dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
                        }
                    });
                }, true);
                document.addEventListener("keydown", (event) => {
                    const field = event.target;
                    if (!field.matches?.(composer) || event.key !== "Enter" ||
                        event.shiftKey || event.isComposing || matchMedia("(pointer: coarse)").matches) return;
                    gate(event, () => {
                        if (field.isConnected) field.dispatchEvent(new KeyboardEvent("keydown", {
                            key: event.key, code: event.code, bubbles: true, cancelable: true,
                            ctrlKey: event.ctrlKey, altKey: event.altKey, metaKey: event.metaKey
                        }));
                    });
                }, true);
            })();
        """.trimIndent(), null)
    }

    private var lastWebViewRecovery: Long? = null

    private fun recoverWebView(failedView: WebView, crashed: Boolean) {
        Log.w("AI-Lamp", "Chat WebView renderer exited (crashed=$crashed)")
        val parent = failedView.parent as? android.view.ViewGroup
        if (failedView !== webView || isDestroyed) {
            parent?.removeView(failedView)
            failedView.destroy()
            return
        }

        gatewayCheckJob?.cancel()
        pageCommit = null
        webImageRequest = null
        webAudioRequest = null
        ttsClient?.stop()
        ttsBridge?.destroy()
        lastChatId = null

        val index = parent?.indexOfChild(failedView) ?: -1
        val layout = failedView.layoutParams
        val visibility = failedView.visibility
        val accessibility = failedView.importantForAccessibility
        parent?.removeView(failedView)
        failedView.destroy()

        webView = ChatWebView(this).apply {
            id = R.id.webview
            this.visibility = visibility
            importantForAccessibility = accessibility
        }
        setupWebView()
        parent?.addView(webView, index, layout)
        webView.setKeyboardHidden(VoiceSettings.preferences(this).getBoolean(VoiceSettings.HIDE_WEB_KEYBOARD, false))
        webView.followVoiceReply(voiceWaitingChatId.takeUnless { voiceChat.isOpen })

        if (!File(AgentProfileFiles.configDirectory(this), "config.json").exists()) return
        val page = shellPreferences.getString(WEBUI_URL_STATE, null)
            ?.takeIf(::isNanobotPage) ?: webUiUrl
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastWebViewRecovery?.let { now - it < 30_000 } == true) {
            startup.isVisible = true
            startupProgress.isVisible = false
            startupTitle.setText(R.string.chat_renderer_failed)
            startupHelp.isVisible = false
            startupRetry.isVisible = true
            startupRetry.setOnClickListener {
                lastWebViewRecovery = null
                waitForGateway(page)
            }
        } else {
            lastWebViewRecovery = now
            waitForGateway(page)
        }
    }

    private fun setupWebView() {
        ttsBridge = TtsBridge(this) {}

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            userAgentString = "$userAgentString AI-Lamp/1.0"
        }

        ttsBridge?.let { bridge ->
            webView.addJavascriptInterface(bridge, "TtsBridge")
        }

        webView.addJavascriptInterface(object {
            @android.webkit.JavascriptInterface
            fun prepare(forSend: Boolean) {
                lifecycleScope.launch {
                    if (!isNanobotPage(webView.url.orEmpty())) return@launch
                    val allowed = try {
                        val changed = (application as AiLampApplication).lanAvailability.prepareChat(writing = forSend)
                        if (changed) refreshAgentRoleHeader()
                        true
                    } catch (error: Exception) {
                        if (error is CancellationException) throw error
                        if (forSend) Toast.makeText(this@MainActivity,
                            error.message ?: getString(R.string.archive_lan_owner_unavailable),
                            Toast.LENGTH_LONG).show()
                        false
                    }
                    if (forSend && isNanobotPage(webView.url.orEmpty())) {
                        webView.evaluateJavascript("window.aiLampChatHandoffResult?.($allowed);", null)
                    }
                }
            }
        }, "AiLampChatHandoff")

        webView.webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                recoverWebView(view, detail.didCrash())
                return true
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                if (isNanobotPage(url)) pageCommit?.complete(true)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame && isNanobotPage(request.url.toString())) {
                    pageCommit?.complete(false)
                }
            }

            override fun onReceivedHttpError(
                view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse
            ) {
                if (request.isForMainFrame && isNanobotPage(request.url.toString())) {
                    pageCommit?.complete(false)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url == "about:blank") return
                if (url?.let(::isNanobotPage) == true) {
                    migrateChatTextZoom()
                    if (agentManagement.isVisible && !isRemoteChatActive) updateChatTheme()
                    view?.let(::installChatHandoffHook)
                }
                webView.applyKeyboardSetting()
                webView.applyVoiceFollow()
                if (ttsEnabled) {
                    checkUrlAndAttach()
                }
                // Инжектируем отладку getUserMedia
                view?.evaluateJavascript("""
                    (function() {
                        if (window.__gmInjected) return;
                        window.__gmInjected = true;
                        const orig = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
                        navigator.mediaDevices.getUserMedia = async function(constraints) {
                            console.log('[AI-Lamp] getUserMedia called with:', JSON.stringify(constraints));
                            try {
                                const stream = await orig(constraints);
                                console.log('[AI-Lamp] getUserMedia SUCCESS');
                                return stream;
                            } catch(e) {
                                console.log('[AI-Lamp] getUserMedia ERROR: name=' + e.name + ' message=' + e.message);
                                throw e;
                            }
                        };
                        console.log('[AI-Lamp] getUserMedia hook installed');
                    })();
                """.trimIndent(), null)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                rememberWebUiPage(url)
                if (::voiceChat.isInitialized && url != null && isNanobotPage(url)) {
                    val route = Uri.parse(url).encodedFragment.orEmpty()
                    val chat = extractChatId(url)
                    if (chat != null || route in setOf("", "/", "/new")) voiceChat.selectHeadsetChat(chat)
                    if (ttsEnabled) checkUrlAndAttach()
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams,
            ): Boolean {
                if (view.url?.let(::isNanobotPage) != true || params.mode != FileChooserParams.MODE_OPEN) return false
                val types = params.acceptTypes.filter(String::isNotBlank)
                if (types.isEmpty() || types.any { !it.startsWith("image/") }) return false
                if (webImageRequest != null) {
                    callback.onReceiveValue(null)
                    return true
                }
                webImageRequest = callback
                try {
                    webImagePicker.launch(types.toTypedArray())
                } catch (_: ActivityNotFoundException) {
                    webImageRequest = null
                    callback.onReceiveValue(null)
                }
                return true
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                super.onReceivedTitle(view, title)
            }

            override fun onConsoleMessage(msg: android.webkit.ConsoleMessage?): Boolean {
                return super.onConsoleMessage(msg)
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                request ?: return
                val origin = request.origin
                if (origin.scheme != "http" || origin.host != "localhost" || origin.port != gatewayPorts.webUi ||
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE !in request.resources || webAudioRequest != null) {
                    request.deny()
                    return
                }
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                } else {
                    webAudioRequest = request
                    voicePermission.launch(Manifest.permission.RECORD_AUDIO)
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                if (request == webAudioRequest) webAudioRequest = null
            }
        }

        ttsBridge?.let { bridge ->
            ttsClient = TtsClient(bridge, gatewayPorts.webOrigin)
        }
    }

    private fun waitForGateway(page: String = webUiUrl) {
        gatewayCheckJob?.cancel()
        if (pageCommit != null) webView.stopLoading()
        pageCommit = null
        startup.isVisible = true
        startupProgress.isVisible = true
        startupTitle.setText(R.string.app_starting)
        startupHelp.isVisible = false
        startupRetry.isVisible = false
        startupRetry.setOnClickListener {
            startNanobotGateway()
            waitForGateway(page)
        }

        val needsProfile = firstRunPreferences.getBoolean(PROFILE_SETUP_PENDING, false)
        gatewayCheckJob = CoroutineScope(Dispatchers.Main).launch {
            val loaded = withTimeoutOrNull(if (isHomeLaunch()) 120_000L else 60_000L) startup@{
                var committed = false
                while (!committed) {
                    if (withContext(Dispatchers.IO) { gatewayIsReady() }) {
                        if (needsProfile) return@startup true
                        startupTitle.setText(R.string.app_loading)
                        val pending = CompletableDeferred<Boolean>()
                        pageCommit = pending
                        // Force a document load when the target differs only by its chat fragment.
                        webView.loadUrl(freshWebUiPage(page, forceReload = webView.url?.let(::isNanobotPage) == true))
                        committed = withTimeoutOrNull(15_000L) { pending.await() } == true
                        pageCommit = null
                        if (!committed) webView.stopLoading()
                    }
                    if (!committed) delay(2_000)
                }
                true
            } == true
            pageCommit = null
            if (loaded && needsProfile) {
                startupProgress.isVisible = false
                startupTitle.setText(R.string.intro_personalize)
                showFirstRunProfile { saved ->
                    firstRunPreferences.edit().remove(PROFILE_SETUP_PENDING).apply()
                    setShellMenuEnabled(true)
                    if (saved) restartGatewayAndOpenChat() else waitForGateway(page)
                }
            } else if (loaded) {
                webView.clearHistory()
                startup.isVisible = false
                refreshLocalChatName()
                if (shellSettings.isVisible) shellSettingsControls.updateRecognitionLanguage()
                if (agentManagement.isVisible && !isRemoteChatActive) updateChatTheme()
                if (ttsEnabled) checkUrlAndAttach()
                requestForegroundHandoff()
                checkAppUpdate(manual = false)
            } else {
                webView.stopLoading()
                startupProgress.isVisible = false
                startupTitle.setText(R.string.gateway_timeout)
                startupHelp.isVisible = true
                startupRetry.isVisible = true
            }
        }
    }

    private fun gatewayIsReady(): Boolean = try {
        val request = Request.Builder().url("http://127.0.0.1:${gatewayPorts.health}/health").build()
        healthClient.newCall(request).execute().use { response ->
            if (response.isSuccessful) {
                val body = JSONObject(response.body?.string().orEmpty())
                body.optBoolean("ready") || body.optString("websocket") == "running"
            } else false
        }
    } catch (_: IOException) {
        false
    } catch (_: org.json.JSONException) {
        false
    }

    private fun extractChatId(url: String): String? {
        try {
            val fragment = url.substringAfter("#")
            if (fragment.isBlank()) return null

            val chatMatch = Regex("""/chat/([^/]+)""").find(fragment)
            if (chatMatch != null) {
                val raw = chatMatch.groupValues[1]
                val decoded = URLDecoder.decode(raw, "UTF-8")
                return decoded.removePrefix("websocket:")
            }

            val tempMatch = Regex("""/temporary/([^/]+)""").find(fragment)
            if (tempMatch != null) {
                return tempMatch.groupValues[1]
            }

            return null
        } catch (e: Exception) {
            return null
        }
    }

    private fun checkUrlAndAttach() {
        if (isRemoteChatActive || voiceChat.isOpen || voiceTurnActive || exportInProgress.get() || startup.isVisible) return
        val url = webView.url
        if (url != null) {
            val chatId = extractChatId(url)
            if (chatId != null && chatId != lastChatId) {
                lastChatId = chatId
                ttsClient?.attachToChat(chatId)
            }
        }
    }

    private fun rememberWebUiPage(url: String?) {
        if (url == null || !isNanobotPage(url)) return
        val route = Uri.parse(url).fragment.orEmpty()
        if (route.isBlank() || route.contains("/temporary/")) return
        if (shellPreferences.getString(WEBUI_URL_STATE, null) != url) {
            shellPreferences.edit().putString(WEBUI_URL_STATE, url).apply()
        }
    }

    private fun isNanobotPage(url: String): Boolean {
        val uri = Uri.parse(url)
        return uri.scheme == "http" && uri.host == "localhost" && uri.port == gatewayPorts.webUi &&
            uri.path?.trimEnd('/') == "/webui"
    }

    private fun systemLanguage() = Resources.getSystem().configuration.locales[0].language

    private fun supportedAppLanguage(language: String?) = appLanguages.any { it.first == language }

    private fun selectedAppLanguage(): String? {
        val current = AppCompatDelegate.getApplicationLocales().get(0)?.language
        return current.takeUnless {
            it == "en" && shellPreferences.getBoolean(SYSTEM_ENGLISH_FALLBACK, false)
        }
    }

    private fun applySystemLanguageFallback() {
        if (selectedAppLanguage() == null) setAppLanguage(null)
    }

    private fun setAppLanguage(language: String?) {
        val englishFallback = language == null && !supportedAppLanguage(systemLanguage())
        val tag = language ?: if (englishFallback) "en" else ""
        if (shellPreferences.getBoolean(SYSTEM_ENGLISH_FALLBACK, false) != englishFallback) {
            shellPreferences.edit().putBoolean(SYSTEM_ENGLISH_FALLBACK, englishFallback).apply()
        }
        val locales = LocaleListCompat.forLanguageTags(tag)
        if (AppCompatDelegate.getApplicationLocales() != locales) {
            AppCompatDelegate.setApplicationLocales(locales)
        }
    }

    private fun updateAppLanguageLabel() {
        val language = selectedAppLanguage() ?: systemLanguage().takeIf(::supportedAppLanguage) ?: "en"
        val name = appLanguages.firstOrNull { it.first == language }?.second
            ?: getString(R.string.app_language_system)
        findViewById<Button>(R.id.shell_settings_language).showCurrentLanguage(getString(R.string.app_language), name)
    }

    private fun updateAssistantActivityMode() {
        val background = AgentBackgroundService.isEnabled(this)
        findViewById<SwitchCompat>(R.id.shell_settings_agent_background).isChecked = background
        val mode = if (background) R.string.assistant_activity_background else R.string.assistant_activity_open
        findViewById<TextView>(R.id.shell_settings_agent_background_summary)
            .text = getString(R.string.assistant_activity_summary, getString(mode))
    }

    private fun chooseAppLanguage() {
        val current = selectedAppLanguage()
        val selected = appLanguages.indexOfFirst { it.first == current } + 1
        val names = listOf(getString(R.string.app_language_system)) + appLanguages.map { it.second }
        showSettingsLanguagePicker(this, R.string.app_language, names, selected) { index ->
            val language = appLanguages.getOrNull(index - 1)?.first
            setAppLanguage(language)
            updateAppLanguageLabel()
        }
    }

    private val agentNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) Toast.makeText(this, R.string.agent_background_notification_denied, Toast.LENGTH_LONG).show()
    }

    private fun startNanobotGateway() {
        if (AgentBackgroundService.isEnabled(this)) {
            ContextCompat.startForegroundService(this, Intent(this, AgentBackgroundService::class.java)
                .putExtra(AgentBackgroundService.EXTRA_HOME_START, isHomeLaunch()))
            if (requestDefaultAgentNotifications) {
                requestDefaultAgentNotifications = false
                if (Build.VERSION.SDK_INT >= 33 &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
                ) agentNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            return
        }
        CoroutineScope(Dispatchers.Main).launch {
            try {
                AgentBackgroundService.startGateway(application as AiLampApplication, if (isHomeLaunch()) 120 else 30)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("AI-Lamp", "Gateway startup failed", error)
            }
        }
    }

    override fun onBackPressed() {
        if (drawerLayout.isDrawerVisible(drawerSurface)) {
            drawerLayout.closeDrawer(drawerSurface)
        } else if (agentPermissions.isVisible) {
            closeAgentPermissions()
        } else if (serviceDiagnostics != null) {
            closeServiceDiagnostics()
        } else if (voiceChat.isOpen) {
            closeVoiceChat()
        } else if (agentManagement.visibility == View.VISIBLE) {
            showAgentManagement(false)
        } else if (shellSettings.visibility == View.VISIBLE) {
            showShellSettings(false)
        } else if (::myAssistantsPage.isInitialized && myAssistantsPage.isOpen) {
            showMyAssistants(false)
        } else if (isRemoteChatActive) {
            if (!remoteChat.goBack()) remoteChat.showLocal()
        } else {
            val page = webView.url
            if (page?.let(::isNanobotPage) == true && !startup.isVisible) {
                webView.evaluateJavascript("""
                    (() => {
                        const dialog = document.querySelector('.background-settings-dialog[data-state="open"]');
                        if (!dialog) return false;
                        dialog.dispatchEvent(new KeyboardEvent("keydown", {
                            key: "Escape", code: "Escape", bubbles: true, cancelable: true
                        }));
                        return true;
                    })();
                """.trimIndent()) { closed ->
                    if (closed != "true" && !isDestroyed && webView.url == page && !shellSettings.isVisible) {
                        navigateBackInWebUi()
                    }
                }
            } else {
                navigateBackInWebUi()
            }
        }
    }

    private fun navigateBackInWebUi() {
        if (startup.isVisible) {
            super.onBackPressed()
            return
        }
        val history = webView.copyBackForwardList()
        for (index in history.currentIndex - 1 downTo 0) {
            val page = history.getItemAtIndex(index)?.url ?: continue
            if (isNanobotPage(page)) {
                webView.goBackOrForward(index - history.currentIndex)
                return
            }
        }
        if (webView.url?.let(::isNanobotPage) == false) {
            val page = shellPreferences.getString(WEBUI_URL_STATE, null)?.takeIf(::isNanobotPage)
            waitForGateway(page ?: webUiUrl)
        } else {
            super.onBackPressed()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        voiceChat.updateAvatarSize()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!isRemoteChatActive && ::voiceChat.isInitialized && voiceChat.handleHeadsetKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onPause() {
        if (::myAssistantsPage.isInitialized) myAssistantsPage.hidePin()
        permissionWatch?.cancel()
        rememberWebUiPage(webView.url)
        webView.pauseVoiceFollow()
        voiceChat.onPanelPaused()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        serviceDiagnostics?.let { outState.putString("diagnostic_page", it.page.name) }
        outState.putBoolean(PERMISSIONS_OPEN, agentPermissions.isVisible && !scopedPermissions)
        outState.putBoolean(MANAGEMENT_OPEN, agentManagement.visibility == View.VISIBLE)
        outState.putBoolean(SETTINGS_OPEN, shellSettings.visibility == View.VISIBLE)
        outState.putBoolean(RESOURCES_OPEN, showingResources)
        if (editingProfile != null || (::myAssistantsPage.isInitialized && myAssistantsPage.isOpen)) {
            outState.putBoolean("my_assistants_open", true)
        }
        if (::remoteChat.isInitialized) remoteChat.deviceId?.let { outState.putString(REMOTE_CHAT_DEVICE, it) }
        outState.putLong(REMOTE_PROFILE_REVISION, shellPreferences.getLong(REMOTE_PROFILE_REVISION, 0))
        webView.url?.takeIf(::isNanobotPage)?.let { outState.putString(WEBUI_URL_STATE, it) }
    }

    override fun onDestroy() {
        AgentBackgroundService.preferences(this).unregisterOnSharedPreferenceChangeListener(backgroundModeListener)
        webImageRequest?.onReceiveValue(null)
        webImageRequest = null
        serviceDiagnostics?.close()
        updateCheckJob?.cancel()
        updateDownloadJob?.cancel()
        AgentVpn.remove(vpnMenuObserver)
        vpnRefresh?.cancel()
        vpnConnect?.cancel()
        pendingQuickVpn = null
        gatewayCheckJob?.cancel()
        exportProgressJob?.cancel()
        if (::remoteChat.isInitialized && remoteChat.isActive) {
            (application as AiLampApplication).remoteAssistantName.value = null
        }
        if (::remoteChat.isInitialized) remoteChat.destroy()
        voiceChat.destroy()
        ttsClient?.stop()
        ttsBridge?.destroy()
        ttsBridge = null
        (webView.parent as? android.view.ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }
}
