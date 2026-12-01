package com.ailamp.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.MenuItem
import android.view.View
import android.webkit.WebView
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.appcompat.app.AlertDialog
import android.webkit.WebViewClient
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.widget.TextView
import android.widget.Button
import android.widget.ProgressBar
import android.widget.Toast
import android.widget.SeekBar
import android.widget.EditText
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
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
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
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
        private const val MANAGEMENT_OPEN = "agent_management_open"
        private const val SETTINGS_OPEN = "shell_settings_open"
        private const val PROFILE_SETUP_PENDING = "profile_setup_pending"
        private const val WEBUI_URL_STATE = "webui_url"
        private const val WEBUI_URL = "http://localhost:8766/webui/"
        private const val SYNC_WEB_LANGUAGE = "sync_web_language"
        private const val SYSTEM_ENGLISH_FALLBACK = "system_english_fallback"
        private val appLanguages = listOf(
            "en" to "English", "ru" to "Русский", "pl" to "Polski",
            "de" to "Deutsch", "fr" to "Français", "es" to "Español", "el" to "Ελληνικά",
        )
        private val exportInProgress = AtomicBoolean(false)
        private val exportProgress = MutableStateFlow<ExportProgress?>(null)
    }

    private val firstRunPreferences by lazy { getSharedPreferences("first_run", MODE_PRIVATE) }
    private val shellPreferences by lazy { getSharedPreferences("shell_settings", MODE_PRIVATE) }

    private val exportDestination = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) exportAgent(uri)
    }

    private val importSource = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.agent_import))
                .setMessage(getString(R.string.archive_import_confirm))
                .setNegativeButton(getString(R.string.cancel), null)
                .setPositiveButton(getString(R.string.archive_replace_button)) { _, _ -> importAgent(uri) }
                .show()
        }
    }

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

    private val speechSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) openVoiceChat()
    }

    private var webAudioRequest: PermissionRequest? = null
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

    private lateinit var webView: ChatWebView
    private lateinit var drawerLayout: DrawerLayout
    private lateinit var navView: NavigationView
    private lateinit var shellSettings: View
    private lateinit var agentManagement: View
    private lateinit var voiceChat: VoiceChatPanel
    private lateinit var startup: View
    private lateinit var startupProgress: View
    private lateinit var startupTitle: TextView
    private lateinit var startupHelp: View
    private lateinit var startupRetry: View
    private var pageCommit: CompletableDeferred<Boolean>? = null
    private var blankPage: CompletableDeferred<Unit>? = null
    private var ttsBridge: TtsBridge? = null
    private var ttsClient: TtsClient? = null
    private var ttsEnabled = true
    private var lastChatId: String? = null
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

        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(this))
        }

        drawerLayout = findViewById(R.id.drawer_layout)
        navView = findViewById(R.id.nav_view)
        shellSettings = findViewById(R.id.shell_settings)
        findViewById<View>(R.id.shell_settings_back).setOnClickListener { showShellSettings(false) }
        findViewById<Button>(R.id.shell_settings_language).apply {
            val current = selectedAppLanguage()
            val name = appLanguages.firstOrNull { it.first == current }?.second
                ?: getString(R.string.app_language_system)
            text = getString(R.string.app_language_current, name)
            setOnClickListener { chooseAppLanguage() }
        }
        findViewById<SwitchCompat>(R.id.shell_settings_sync_web_language).apply {
            isChecked = shellPreferences.getBoolean(SYNC_WEB_LANGUAGE, true)
            setOnCheckedChangeListener { _, checked ->
                shellPreferences.edit().putBoolean(SYNC_WEB_LANGUAGE, checked).apply()
                syncWebLanguage()
            }
        }
        findViewById<View>(R.id.shell_settings_text_size).setOnClickListener {
            startActivity(Intent(this, TextSizeSettingsActivity::class.java))
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
        findViewById<View>(R.id.shell_settings_stt).setOnClickListener {
            speechSettings.launch(Intent(this, SttSettingsActivity::class.java))
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
        findViewById<View>(R.id.shell_settings_tts).setOnClickListener {
            startActivity(Intent(this, TtsSettingsActivity::class.java))
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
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
        findViewById<View>(R.id.agent_management_back).setOnClickListener { showAgentManagement(false) }
        val actions = listOf(
            R.id.agent_management_user_profile to {
                startActivity(Intent(this, AgentProfileActivity::class.java)
                    .putExtra(AgentProfileActivity.EDIT_USER, true))
            },
            R.id.agent_management_assistant_profile to {
                startActivity(Intent(this, AgentProfileActivity::class.java))
            },
            R.id.agent_management_export to { chooseExportDestination() },
            R.id.agent_management_import to {
                importSource.launch(arrayOf("application/zip", "application/octet-stream"))
            },
            R.id.agent_management_model to {
                showConnectedModels { embedding -> openModelSetup(embedding = embedding) }
            },
            R.id.agent_management_configs to { openAgentEditor(AgentEditorActivity.CONFIGS) },
            R.id.agent_management_prompts to { openAgentEditor(AgentEditorActivity.PROMPTS) },
            R.id.agent_management_system_prompts to { openAgentEditor(AgentEditorActivity.SYSTEM_PROMPTS) },
        ).map { (id, action) ->
            findViewById<View>(id).apply {
                setOnClickListener { if (!exportInProgress.get()) action() }
            }
        }
        when {
            savedInstanceState?.getBoolean(MANAGEMENT_OPEN) == true -> showAgentManagement(true)
            savedInstanceState?.getBoolean(SETTINGS_OPEN) == true -> showShellSettings(true)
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

        navView.setNavigationItemSelectedListener { item ->
            drawerLayout.closeDrawer(navView)
            handleMenuItem(item)
            true
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        ttsEnabled = VoiceSettings.read(this).enabled
        setupWebView()
        voiceChat = VoiceChatPanel(
            this, findViewById(R.id.voice_chat), ::closeVoiceChat, ::startVoiceInput,
            stopSpeaking = { ttsBridge?.stop() },
            speak = { text, onFinished ->
                val bridge = ttsBridge
                if (bridge == null) onFinished(false) else bridge.speakVoiceReply(text, onFinished)
            },
        )
        val pending = firstRunPreferences.getBoolean(PROFILE_SETUP_PENDING, false)
        if (pending) setShellMenuEnabled(false)
        if (File(filesDir, "nanobot/config.json").exists()) {
            startNanobotGateway()
            val previousPage = savedInstanceState?.getString(WEBUI_URL_STATE)?.takeIf(::isNanobotPage)
            waitForGateway(previousPage ?: WEBUI_URL)
        } else if (pending) {
            openModelSetup(firstRun = true)
        } else {
            openFirstRunIntro()
        }
    }

    private fun handleMenuItem(item: MenuItem) {
        when (item.itemId) {
            R.id.action_voice_chat -> openVoiceChat()
            R.id.action_agent_management -> showAgentManagement(true)
            R.id.action_shell_settings -> showShellSettings(true)
            R.id.action_about -> AlertDialog.Builder(this)
                .setTitle(R.string.about_title)
                .setMessage(getString(R.string.about_description, getString(R.string.about_nanobot_version)))
                .setPositiveButton(android.R.string.ok, null)
                .show()
            R.id.action_service_diagnostics -> {
                startActivity(Intent(this, ServiceDiagnosticsActivity::class.java))
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }
        }
    }

    private fun openVoiceChat() {
        if (voiceChat.isOpen) return
        val url = webView.url ?: return
        val uri = Uri.parse(url)
        val route = uri.encodedFragment.orEmpty()
        val isNewChat = route in setOf("", "/", "/new")
        val chatId = if (route.startsWith("/chat/")) extractChatId(url) else null
        if (!isNanobotPage(url) || (chatId == null && !isNewChat)) {
            Toast.makeText(this, getString(R.string.voice_open_chat), Toast.LENGTH_SHORT).show()
            return
        }
        if (shellSettings.visibility == View.VISIBLE) showShellSettings(false)
        ttsClient?.stop()
        lastChatId = null
        ttsBridge?.setVoiceChat(true)
        WindowCompat.getInsetsController(window, webView).hide(WindowInsetsCompat.Type.ime())
        webView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        setShellMenuEnabled(false)
        voiceChat.open(chatId)
    }

    private fun closeVoiceChat() {
        val newChat = voiceChat.close()
        ttsBridge?.setVoiceChat(false)
        webView.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        setShellMenuEnabled(true)
        if (newChat != null) {
            val route = "/chat/${Uri.encode("websocket:$newChat")}"
            webView.evaluateJavascript("window.location.hash = ${JSONObject.quote(route)};", null)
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

    private fun loadContextWindowSlider() {
        val slider = findViewById<SeekBar>(R.id.agent_context_window_slider)
        val label = findViewById<TextView>(R.id.agent_context_window_label)
        val input = findViewById<EditText>(R.id.agent_context_window_input)
        val minimum = 32_000
        val maximum = 256_000
        val step = 1_000
        slider.setOnSeekBarChangeListener(null)
        input.onFocusChangeListener = null
        input.setOnEditorActionListener(null)
        slider.isEnabled = false
        input.isEnabled = false
        input.error = null
        slider.max = (maximum - minimum) / step

        val dataDir = filesDir.absolutePath
        val setup = Python.getInstance().getModule("model_setup")
        var saved = try {
            setup.callAttr("context_window", dataDir).toInt()
        } catch (_: Exception) {
            input.text.clear()
            label.setText(R.string.agent_context_window_read_failed)
            return
        }

        fun showSaved() {
            input.error = null
            input.setText(saved.toString())
            slider.progress = ((saved - minimum + step / 2) / step).coerceIn(0, slider.max)
        }

        fun save(tokens: Int): Boolean {
            if (tokens != saved) {
                try {
                    setup.callAttr("save_context_window", dataDir, tokens)
                    saved = tokens
                } catch (_: Exception) {
                    showSaved()
                    Toast.makeText(this, R.string.agent_context_window_save_failed, Toast.LENGTH_SHORT).show()
                    return false
                }
            }
            showSaved()
            return true
        }

        fun saveInput(): Boolean {
            val tokens = input.text.toString().toIntOrNull()
            if (tokens == saved) return true
            if (tokens == null || tokens !in minimum..maximum) {
                input.error = getString(R.string.agent_context_window_range, minimum, maximum)
                return false
            }
            return save(tokens)
        }

        label.setText(R.string.agent_context_window_title)
        showSaved()
        slider.isEnabled = true
        input.isEnabled = true
        input.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            if (saveInput()) {
                getSystemService(InputMethodManager::class.java)
                    .hideSoftInputFromWindow(input.windowToken, 0)
                input.clearFocus()
            }
            true
        }
        input.setOnFocusChangeListener { _, focused ->
            if (!focused) saveInput()
        }

        var tracking = false
        var changed = false
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val tokens = minimum + progress * step
                input.error = null
                input.setText(tokens.toString())
                if (tracking) changed = true else save(tokens)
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

    private fun showAgentManagement(open: Boolean) {
        if (open) loadContextWindowSlider()
        agentManagement.visibility = if (open) View.VISIBLE else View.GONE
        webView.visibility = if (open) View.INVISIBLE else View.VISIBLE
        setShellMenuEnabled(!open)
    }

    private fun showShellSettings(open: Boolean) {
        shellSettings.visibility = if (open) View.VISIBLE else View.GONE
        webView.visibility = if (open) View.INVISIBLE else View.VISIBLE
        setShellMenuEnabled(!open)
    }

    private fun setShellMenuEnabled(enabled: Boolean) {
        val mode = if (enabled) DrawerLayout.LOCK_MODE_UNLOCKED else DrawerLayout.LOCK_MODE_LOCKED_CLOSED
        drawerLayout.setDrawerLockMode(mode, navView)
        updateDrawerGestureArea()
    }

    private fun updateDrawerGestureArea() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val width = drawerLayout.width
        if (width == 0 || drawerLayout.getDrawerLockMode(navView) != DrawerLayout.LOCK_MODE_UNLOCKED) {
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
        showFirstRunIntro(returning) {
            firstRunPreferences.edit().putBoolean(PROFILE_SETUP_PENDING, true).apply()
            openModelSetup(firstRun = true)
        }
    }

    private fun openModelSetup(firstRun: Boolean = false, embedding: Boolean = false) {
        CoroutineScope(Dispatchers.Main).launch {
            try {
                showModelSetup(firstRun, embedding, onSaved = {
                    if (firstRun) {
                        startNanobotGateway()
                        waitForGateway()
                    } else {
                        showConnectedModels { next -> openModelSetup(embedding = next) }
                    }
                }, onSkip = {
                    if (firstRun) {
                        firstRunPreferences.edit().remove(PROFILE_SETUP_PENDING).apply()
                        openFirstRunIntro(returning = true)
                    } else {
                        showConnectedModels { next -> openModelSetup(embedding = next) }
                    }
                })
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

    private fun openAgentEditor(section: String) {
        agentEditor.launch(
            Intent(this, AgentEditorActivity::class.java).putExtra(AgentEditorActivity.SECTION, section)
        )
    }

    private fun importAgent(source: Uri) {
        if (!exportInProgress.compareAndSet(false, true)) return
        val context = applicationContext
        exportProgress.value = ExportProgress(R.string.archive_reading)
        CoroutineScope(Dispatchers.Main).launch {
            try {
                withContext(Dispatchers.IO) {
                    val archive = File.createTempFile("alamp-import-", ".zip", context.cacheDir)
                    try {
                        val input = context.contentResolver.openInputStream(source)
                            ?: throw IOException("Cannot open selected archive")
                        input.use { stream -> archive.outputStream().use { stream.copyTo(it) } }
                        exportProgress.value = ExportProgress(R.string.archive_unpack)
                        Python.getInstance().getModule("start_gateway").callAttr(
                            "import_agent", context.filesDir.absolutePath, archive.absolutePath, ExportStageReporter()
                        )
                    } finally {
                        archive.delete()
                    }
                }
                if (!isDestroyed) {
                    lastChatId = null
                    ttsClient?.stop()
                    waitForGateway()
                }
                Toast.makeText(context, getString(R.string.archive_imported), Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Log.w(getString(R.string.app_name), "Agent import failed (${e.javaClass.simpleName})")
                Toast.makeText(context, getString(R.string.archive_import_failed), Toast.LENGTH_LONG).show()
            } finally {
                exportProgress.value = null
                exportInProgress.set(false)
            }
        }
    }

    private fun chooseExportDestination() {
        if (exportInProgress.get()) {
            Toast.makeText(this, getString(R.string.archive_export_busy), Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.agent_export))
            .setMessage(R.string.archive_export_confirm)
            .setNegativeButton(getString(R.string.cancel), null)
            .setPositiveButton(getString(R.string.archive_choose_destination)) { _, _ ->
                val date = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())
                exportDestination.launch("AI-Lamp-agent-$date.zip")
            }
            .show()
    }

    private fun exportAgent(destination: Uri) {
        if (!exportInProgress.compareAndSet(false, true)) return
        val context = applicationContext
        exportProgress.value = ExportProgress(R.string.archive_preparing)
        CoroutineScope(Dispatchers.Main).launch {
            val message = try {
                withContext(Dispatchers.IO) {
                    val archive = File.createTempFile("alamp-agent-", ".zip", context.cacheDir)
                    try {
                        Python.getInstance().getModule("start_gateway").callAttr(
                            "export_agent", context.filesDir.absolutePath, archive.absolutePath, ExportStageReporter()
                        )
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

    override fun onResume() {
        super.onResume()
        applySystemLanguageFallback()
        val preferences = VoiceSettings.preferences(this)
        webView.setKeyboardHidden(preferences.getBoolean(VoiceSettings.HIDE_WEB_KEYBOARD, false))
        val chatZoom = TextSizePreference.WEB_CHAT.read(preferences)
        if (webView.settings.textZoom != chatZoom) webView.settings.textZoom = chatZoom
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

    private fun setupWebView() {
        ttsBridge = TtsBridge(this) { isSpeaking ->
            runOnUiThread {
                if (::voiceChat.isInitialized) voiceChat.onPlaybackChanged(isSpeaking)
            }
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            userAgentString = "Mozilla/5.0 (Linux; Android 10; Lenovo YT-X705L) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36 AI-Lamp/1.0"
        }

        ttsBridge?.let { bridge ->
            webView.addJavascriptInterface(bridge, "TtsBridge")
        }

        webView.webViewClient = object : WebViewClient() {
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
                if (url == "about:blank") {
                    blankPage?.complete(Unit)
                    return
                }
                if (url?.let(::isNanobotPage) == true) syncWebLanguage()
                webView.applyKeyboardSetting()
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
                if (ttsEnabled && url != null && !voiceChat.isOpen) {
                    val chatId = extractChatId(url)
                    if (chatId != null && chatId != lastChatId) {
                        lastChatId = chatId
                        ttsClient?.attachToChat(chatId)
                    }
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView?, title: String?) {
                super.onReceivedTitle(view, title)
            }

            override fun onConsoleMessage(msg: android.webkit.ConsoleMessage?): Boolean {
                return super.onConsoleMessage(msg)
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                request ?: return
                val origin = request.origin
                if (origin.scheme != "http" || origin.host != "localhost" || origin.port != 8766 ||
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
            ttsClient = TtsClient(bridge)
        }
    }

    private fun waitForGateway(page: String = WEBUI_URL) {
        gatewayCheckJob?.cancel()
        if (pageCommit != null || blankPage != null) webView.stopLoading()
        pageCommit = null
        blankPage = null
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
            val loaded = withTimeoutOrNull(60_000) {
                var committed = false
                while (!committed) {
                    if (withContext(Dispatchers.IO) { gatewayIsReady() }) {
                        if (needsProfile) return@withTimeoutOrNull true
                        startupTitle.setText(R.string.app_loading)
                        if (webView.url?.let(::isNanobotPage) == true) {
                            // A fragment-only navigation would not commit a new document.
                            val cleared = CompletableDeferred<Unit>()
                            blankPage = cleared
                            webView.loadUrl("about:blank")
                            cleared.await()
                            blankPage = null
                        }
                        val pending = CompletableDeferred<Boolean>()
                        pageCommit = pending
                        webView.loadUrl(page)
                        committed = pending.await()
                    }
                    if (!committed) delay(2_000)
                }
                true
            } == true
            pageCommit = null
            blankPage = null
            if (loaded && needsProfile) {
                startupProgress.isVisible = false
                startupTitle.setText(R.string.intro_personalize)
                showFirstRunProfile { saved ->
                    firstRunPreferences.edit().remove(PROFILE_SETUP_PENDING).apply()
                    setShellMenuEnabled(true)
                    if (saved) restartGatewayAndOpenChat() else waitForGateway(page)
                }
            } else if (loaded) {
                startup.isVisible = false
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
        val request = Request.Builder().url("http://127.0.0.1:18791/health").build()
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
        if (voiceChat.isOpen) return
        val url = webView.url
        if (url != null) {
            val chatId = extractChatId(url)
            if (chatId != null && chatId != lastChatId) {
                lastChatId = chatId
                ttsClient?.attachToChat(chatId)
            }
        }
    }

    private fun isNanobotPage(url: String): Boolean {
        val uri = Uri.parse(url)
        return uri.scheme == "http" && uri.host == "localhost" && uri.port == 8766 &&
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

    private fun chooseAppLanguage() {
        val current = selectedAppLanguage()
        val selected = appLanguages.indexOfFirst { it.first == current } + 1
        val names = listOf(getString(R.string.app_language_system)) + appLanguages.map { it.second }
        AlertDialog.Builder(this)
            .setTitle(R.string.app_language)
            .setSingleChoiceItems(names.toTypedArray(), selected) { dialog, index ->
                dialog.dismiss()
                val language = appLanguages.getOrNull(index - 1)?.first
                syncWebLanguage(language ?: systemLanguage())
                setAppLanguage(language)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun syncWebLanguage(language: String = selectedAppLanguage() ?: systemLanguage()) {
        if (!::webView.isInitialized || webView.url?.let(::isNanobotPage) != true) return
        val enabled = shellPreferences.getBoolean(SYNC_WEB_LANGUAGE, true)
        val tag = if (supportedAppLanguage(language)) language else "en"
        val command = if (enabled) {
            val locale = JSONObject.quote(tag)
            """
                if (typeof window.aiLampSetWebUiLanguage === "function") {
                    window.aiLampSetWebUiLanguage($locale);
                } else {
                    window.aiLampPendingWebUiLanguage = $locale;
                }
            """.trimIndent()
        } else {
            "delete window.aiLampPendingWebUiLanguage;"
        }
        webView.evaluateJavascript("""
            if (location.origin === "http://localhost:8766" &&
                (location.pathname === "/webui/" || location.pathname === "/webui")) {
                $command
            }
        """.trimIndent(), null)
    }

    private fun startNanobotGateway() {
        val dataDir = filesDir.absolutePath
        CoroutineScope(Dispatchers.Main).launch {
            try {
                withContext(Dispatchers.IO) {
                    Python.getInstance().getModule("start_gateway").callAttr("start_gateway", dataDir)
                }
            } catch (e: Exception) {
                Log.w("AI-Lamp", "Gateway startup failed (${e.javaClass.simpleName})")
            }
        }
    }

    override fun onBackPressed() {
        if (drawerLayout.isDrawerVisible(navView)) {
            drawerLayout.closeDrawer(navView)
        } else if (voiceChat.isOpen) {
            closeVoiceChat()
        } else if (agentManagement.visibility == View.VISIBLE) {
            showAgentManagement(false)
        } else if (shellSettings.visibility == View.VISIBLE) {
            showShellSettings(false)
        } else if (webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        voiceChat.updateAvatarSize()
    }

    override fun onPause() {
        voiceChat.pauseRecording()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(MANAGEMENT_OPEN, agentManagement.visibility == View.VISIBLE)
        outState.putBoolean(SETTINGS_OPEN, shellSettings.visibility == View.VISIBLE)
        webView.url?.takeIf(::isNanobotPage)?.let { outState.putString(WEBUI_URL_STATE, it) }
    }

    override fun onDestroy() {
        gatewayCheckJob?.cancel()
        exportProgressJob?.cancel()
        voiceChat.destroy()
        ttsClient?.stop()
        ttsBridge?.destroy()
        ttsBridge = null
        super.onDestroy()
    }
}
