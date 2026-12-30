package com.ailamp.app

import android.accounts.AccountManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.content.ClipData
import android.content.ClipboardManager
import android.net.VpnService
import androidx.activity.result.contract.ActivityResultContracts
import android.widget.Switch
import android.widget.CheckBox
import vn.unlimit.softether.model.ConnectionConfig
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.autofill.AutofillManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class RemoteConnectionsActivity : AppCompatActivity() {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private lateinit var list: LinearLayout
    private var ddnsPage: DdnsProfilesPage? = null
    private var addButton: ImageButton? = null
    private var groups = emptyList<String>()
    private data class VpnRequest(val config: ConnectionConfig, val pin: String, val reconnect: Boolean)
    private var pendingVpn: VpnRequest? = null
    private val vpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = pendingVpn
        pendingVpn = null
        if (result.resultCode == RESULT_OK && request != null) {
            AgentVpn.start(this, request.config, request.pin, request.reconnect)
        }
    }

    private var mailAccountSelection: ((String) -> Unit)? = null
    private val mailAccountPicker =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val accept = mailAccountSelection
            mailAccountSelection = null
            if (result.resultCode == RESULT_OK && accept != null) {
                val address = result.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME).orEmpty().trim()
                if (android.util.Patterns.EMAIL_ADDRESS.matcher(address).matches()) {
                    accept(address)
                } else {
                    Toast.makeText(this, R.string.remote_mail_enter_manually, Toast.LENGTH_SHORT).show()
                }
            }
        }

    private fun chooseMailAddress(googleOnly: Boolean, accept: (String) -> Unit) {
        val accountTypes = if (googleOnly) arrayOf("com.google") else null
        mailAccountSelection = accept
        val picker = AccountManager.newChooseAccountIntent(null, null, accountTypes, null, null, null, null)
        try {
            mailAccountPicker.launch(picker)
        } catch (_: ActivityNotFoundException) {
            mailAccountSelection = null
            Toast.makeText(this, R.string.remote_mail_enter_manually, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openMailSetupGuide(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.remote_mail_browser_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        const val EXTRA_KIND = "connection_kind"
        const val EXTRA_VPN_PROFILE = "open_vpn_profile"
        const val EXTRA_OPEN_APPROVALS = "open_approvals"
    }

    private val kind by lazy {
        when (val value = intent.getStringExtra(EXTRA_KIND)) {
            "http", "vpn", "smb", "mail", "permissions", "ddns" -> value
            else -> "ssh"
        }
    }

    private val pageTitle get() = when (kind) {
        "permissions" -> R.string.agent_permissions
        "mail" -> R.string.remote_mail
        "http" -> R.string.remote_http_services
        "vpn" -> R.string.remote_vpn_connections
        "ddns" -> R.string.wireguard_ddns_title
        "smb" -> R.string.remote_smb_networks
        else -> R.string.remote_ssh
    }

    private val formTitle get() = when (kind) {
        "mail" -> R.string.remote_mail
        "http" -> R.string.remote_http
        "vpn" -> R.string.remote_softether
        "smb" -> R.string.remote_smb_networks
        else -> R.string.remote_ssh
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (kind == "permissions") {
            startActivity(MainActivity.permissionsIntent(this, intent.getBooleanExtra(EXTRA_OPEN_APPROVALS, false)))
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(this@RemoteConnectionsActivity, R.color.shell_surface))
        }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, 0, 0)
        }
        header.addView(TextView(this).apply {
            setText(pageTitle)
            textSize = 22f
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(ImageButton(this, null, 0, R.style.EditorAction).apply {
            setImageResource(R.drawable.ic_shell_back)
            contentDescription = getString(R.string.back_to_chat)
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        root.addView(header)
        list = column()
        val content = FrameLayout(this)
        content.addView(ScrollView(this).apply {
            if (kind != "permissions") {
                setPadding(0, 0, 0, dp(80))
                clipToPadding = false
            }
            addView(list)
        }, FrameLayout.LayoutParams(-1, -1))
        if (kind != "permissions") {
            val add = floatingAction(android.R.drawable.ic_input_add,
                if (kind == "smb") R.string.remote_smb_discover else R.string.remote_add) {
                when (kind) {
                    "smb" -> discoverSmb()
                    "vpn" -> chooseNewVpnProfile()
                    "ddns" -> ddnsPage?.edit()
                    else -> edit(JSONObject())
                }
            }
            addButton = add
            content.addView(add, floatingPosition(16))
        }
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        when (kind) {
            "vpn" -> scope.launch {
                (application as AiLampApplication).wireGuard.clientRevision.drop(1).collect { refresh() }
            }
            "ddns" -> {
                val refresh = floatingAction(R.drawable.ic_diagnostic_refresh, R.string.ddns_update_now) {
                    ddnsPage?.updateActive()
                }
                content.addView(refresh, floatingPosition(84))
                ddnsPage = DdnsProfilesPage(this, list, refresh).also { it.bind() }
            }
            else -> refresh()
        }
    }

    private fun floatingAction(icon: Int, label: Int, action: () -> Unit) = ImageButton(this).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        contentDescription = getString(label)
        background = RippleDrawable(
            ColorStateList.valueOf(0x33FFFFFF),
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ContextCompat.getColor(this@RemoteConnectionsActivity, R.color.shell_accent))
            },
            null,
        )
        elevation = dp(6).toFloat()
        scaleType = android.widget.ImageView.ScaleType.CENTER
        setOnClickListener { action() }
    }

    private fun floatingPosition(end: Int) =
        FrameLayout.LayoutParams(dp(56), dp(56), Gravity.BOTTOM or Gravity.END).apply {
            marginEnd = dp(end)
            bottomMargin = dp(16)
        }

    private fun discoverSmb() {
        val content = column()
        val status = TextView(this).apply {
            setText(R.string.remote_smb_searching)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        content.addView(status)
        val picker = AlertDialog.Builder(this)
            .setTitle(R.string.remote_smb_discover)
            .setView(ScrollView(this).apply { addView(content) })
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.remote_smb_manual) { _, _ -> edit(JSONObject()) }
            .create()
        picker.show()
        val manual = picker.getButton(AlertDialog.BUTTON_NEUTRAL).apply { isVisible = false }
        val job = scope.launch {
            val devices = try {
                SmbDiscovery.find(this@RemoteConnectionsActivity)
            } catch (_: SecurityException) {
                status.setText(R.string.remote_unavailable)
                manual.isVisible = true
                return@launch
            } catch (_: IllegalStateException) {
                status.setText(R.string.remote_unavailable)
                manual.isVisible = true
                return@launch
            }
            if (!picker.isShowing) return@launch
            status.isVisible = devices.isEmpty()
            manual.isVisible = devices.isEmpty()
            status.setText(R.string.remote_smb_nothing_found)
            for (device in devices) {
                content.addView(Button(this@RemoteConnectionsActivity).apply {
                    val address = if (device.port == 445) device.host else "${device.host}:${device.port}"
                    text = if (device.name == address) address else "${device.name}\n$address"
                    isAllCaps = false
                    setOnClickListener {
                        picker.dismiss()
                        edit(JSONObject().put("name", device.name).put("settings",
                            JSONObject().put("host", device.host).put("port", device.port).put("auth", "none")), browseShares = true)
                    }
                })
            }
        }
        picker.setOnDismissListener { job.cancel() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(8), dp(16), dp(8))
    }

    private suspend fun call(operation: String, data: JSONObject = JSONObject()): JSONObject =
        AgentVpn.manage(this, operation, data)

    private fun refresh(): kotlinx.coroutines.Job = scope.launch {
        addButton?.isEnabled = false
        val response = call("list")
        val profiles = response.optJSONArray("profiles")
        groups = response.optJSONArray("groups")?.let { names ->
            List(names.length()) { names.getString(it) }
        }.orEmpty()
        addButton?.isEnabled = true
        list.removeAllViews()
        val wireGuard = (application as AiLampApplication).wireGuard
        val managedVpn = if (kind == "vpn") wireGuard.clientProfiles() else emptyList()
        val importedVpn = kind == "vpn" && runCatching { wireGuard.readClient() != null }.getOrDefault(false)
        val hasServer = kind == "vpn" && wireGuard.hasListener()
        val matching = profiles?.let { items ->
            (0 until items.length()).map(items::getJSONObject).filter { it.optString("kind") == kind }
        }.orEmpty()
        val selected = intent.getStringExtra(EXTRA_VPN_PROFILE)
        if (selected != null) {
            intent.removeExtra(EXTRA_VPN_PROFILE)
            matching.firstOrNull { it.optString("id") == selected }?.let { edit(it, connectVpn = true) }
        }
        if (kind == "vpn") {
            val available = matching.filter(AgentVpn::isConfigured)
            val preferred = AgentVpn.preferredProfile(this@RemoteConnectionsActivity)
            val vpnIds = available.map { it.getString("id") } + managedVpn.map { "wg:${it.id}" } +
                listOfNotNull("wg:import".takeIf { importedVpn }, AgentWireGuard.SERVER_PROFILE.takeIf { hasServer })
            val selectedIndex = vpnIds.indexOf(preferred)
            val names = available.map { item ->
                listOf(item.optString("group"), item.getString("name")).filter(String::isNotBlank).joinToString(" / ")
            } + managedVpn.map { "WireGuard · ${it.name}" } +
                listOfNotNull(getString(R.string.wireguard_client_title).takeIf { importedVpn },
                    getString(R.string.wireguard_server_title).takeIf { hasServer })
            list.addView(Button(this@RemoteConnectionsActivity).apply {
                setText(R.string.remote_vpn_pick_action)
                isAllCaps = false
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_settings_destination, 0)
                isEnabled = vpnIds.isNotEmpty()
                backgroundTintList = android.content.res.ColorStateList.valueOf(
                    ContextCompat.getColor(this@RemoteConnectionsActivity, R.color.shell_accent)
                )
                setTextColor(android.graphics.Color.WHITE)
                alpha = if (isEnabled) 1f else 0.55f
                setOnClickListener {
                    AlertDialog.Builder(this@RemoteConnectionsActivity)
                        .setTitle(R.string.remote_vpn_pick_action)
                        .setSingleChoiceItems(names.toTypedArray(), if (vpnIds.size == 1) 0 else selectedIndex) { dialog, index ->
                            AgentVpn.selectProfile(this@RemoteConnectionsActivity, vpnIds[index])
                            dialog.dismiss()
                            refresh()
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            })
            if (hasServer) list.addView(Button(this@RemoteConnectionsActivity).apply {
                setText(R.string.wireguard_server_title)
                isAllCaps = false
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_settings_destination, 0)
                setOnClickListener { openWireGuard(Intent().putExtra(WireGuardActivity.EXTRA_SERVER, true)) }
            })
            managedVpn.forEach { profile ->
                list.addView(Button(this@RemoteConnectionsActivity).apply {
                    text = "WireGuard · ${profile.name}"
                    isAllCaps = false
                    setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_settings_destination, 0)
                    setOnClickListener { openWireGuard(Intent().putExtra(WireGuardActivity.EXTRA_CLIENT_ID, profile.id)) }
                })
            }
            if (importedVpn) list.addView(Button(this@RemoteConnectionsActivity).apply {
                setText(R.string.wireguard_client_title)
                isAllCaps = false
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_settings_destination, 0)
                setOnClickListener { openWireGuard(Intent()) }
            })
        }
        if (matching.isEmpty() && managedVpn.isEmpty() && !importedVpn && !hasServer) {
            list.addView(TextView(this@RemoteConnectionsActivity).apply {
                setText(if (profiles == null) R.string.remote_unavailable else R.string.remote_empty)
            })
            return@launch
        }
        for (item in matching) {
            val title = listOf(item.optString("group"), item.getString("name")).filter(String::isNotBlank)
                .joinToString(" / ")
            list.addView(Button(this@RemoteConnectionsActivity).apply {
                isAllCaps = false
                gravity = Gravity.CENTER
                text = title
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_settings_destination, 0)
                setOnClickListener { edit(item) }
            })
        }
    }

    override fun onResume() {
        super.onResume()
        if (kind == "vpn" && ::list.isInitialized) refresh()
    }

    private fun chooseNewVpnProfile() {
        val hasServer = (application as AiLampApplication).wireGuard.hasListener()
        val entries = listOf(R.string.vpn_add_softether) +
            listOfNotNull(R.string.wireguard_server_title.takeUnless { hasServer })
        if (entries.size == 1) {
            edit(JSONObject())
            return
        }
        AlertDialog.Builder(this).setTitle(R.string.remote_add)
            .setItems(entries.map { getString(it) }.toTypedArray()) { _, index ->
                if (entries[index] == R.string.wireguard_server_title) {
                    openWireGuard(Intent().putExtra(WireGuardActivity.EXTRA_SERVER, true))
                } else edit(JSONObject())
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun openWireGuard(options: Intent) {
        startActivity(options.setClass(this, WireGuardActivity::class.java))
    }

    private fun edit(item: JSONObject, connectVpn: Boolean = false, browseShares: Boolean = false) {
        val form = column().apply {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
        }
        val settings = item.optJSONObject("settings") ?: JSONObject()
        fun endpoint(values: JSONObject): Pair<String, Int?> =
            values.optString("host").trim().lowercase(java.util.Locale.ROOT) to
                values.optString("port").trim().toIntOrNull()

        var trustedEndpoint = endpoint(settings)
        var trustedFingerprint = settings.optString("fingerprint")
        var vpnPinEndpoint = endpoint(settings)
        var vpnPin = settings.optString("certificate_pin")
        var profileId = item.optString("id")
        val filledSecrets = mutableMapOf<String, String>()
        val secretToggles = mutableMapOf<String, CheckBox>()
        fun vpnBinding(values: JSONObject) = listOf(
            endpoint(values).first, endpoint(values).second.toString(),
            values.optString("hub").trim(), values.optString("username").trim()
        )
        var savedVpnBinding = vpnBinding(settings)
        val savedSlots = item.optJSONArray("slots")
        val open = linkedMapOf<String, EditText>()
        val secrets = linkedMapOf<String, EditText>()
        fun field(label: Int, initial: String, secret: Boolean = false, multiline: Boolean = false,
                  numeric: Boolean = false): EditText {
            val input = EditText(this).apply {
                setHint(label)
                inputType = when {
                    numeric -> InputType.TYPE_CLASS_NUMBER
                    secret && !multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    else -> InputType.TYPE_CLASS_TEXT
                }
                isSingleLine = !multiline
                isSaveEnabled = !secret
                if (kind == "mail" && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                }
                if (secret) transformationMethod = PasswordTransformationMethod.getInstance()
                setText(initial)
            }
            form.addView(input)
            return input
        }
        fun setting(key: String, label: Int, default: String = "", numeric: Boolean = false) {
            open[key] = field(label, settings.optString(key, default), numeric = numeric)
        }
        fun secret(key: String, label: Int, multiline: Boolean = false, showLabel: Int? = null) {
            val stored = savedSlots != null && (0 until savedSlots.length()).any { savedSlots.optString(it) == key }
            secrets[key] = field(label, "", secret = true, multiline = multiline).also {
                if (stored) it.hint = getString(R.string.remote_secret_saved, getString(label))
            }
            if (showLabel != null) {
                val field = secrets.getValue(key)
                secretToggles[key] = CheckBox(this).apply {
                    setText(showLabel)
                    setOnCheckedChangeListener { _, visible ->
                        field.transformationMethod = if (visible) null else PasswordTransformationMethod.getInstance()
                        field.setSelection(field.text.length)
                    }
                    form.addView(this)
                }
            }
        }

        val name = field(R.string.remote_name, item.optString("name")).apply { isVisible = kind != "mail" }
        val selectedGroup = item.optString("group")
        val availableGroups = groups
        val newGroupPosition = availableGroups.size + 1
        val groupChoice = Spinner(this).apply {
            contentDescription = getString(R.string.remote_group)
            adapter = ArrayAdapter(this@RemoteConnectionsActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf(getString(R.string.remote_no_group)) + availableGroups + getString(R.string.remote_new_group))
            setSelection((availableGroups.indexOf(selectedGroup) + 1).coerceAtLeast(0))
        }
        if (kind != "mail") form.addView(groupChoice)
        val newGroup = field(R.string.remote_group_name, "").apply { isVisible = false }
        groupChoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                newGroup.isVisible = position == newGroupPosition
            }
        }
        val description = field(R.string.remote_description, item.optString("description"))
        data class MailPreset(val id: String, val name: String, val help: Int,
                              val guide: String? = null, val language: String? = null)
        val savedMailPreset = settings.optString("preset")
        val appLanguage = resources.configuration.locales[0].language
        val availableMailPresets = listOf(
            MailPreset("gmail", "Gmail", R.string.remote_mail_gmail_help,
                "https://support.google.com/accounts/answer/185833"),
            MailPreset("icloud", "iCloud", R.string.remote_mail_icloud_help, "https://support.apple.com/102525"),
            MailPreset("yahoo", "Yahoo Mail", R.string.remote_mail_yahoo_help,
                "https://help.yahoo.com/kb/imap-settings-sln4075.html"),
            MailPreset("yandex", "Yandex", R.string.remote_mail_yandex_help,
                "https://yandex.ru/support/yandex-360/customers/mail/ru/mail-clients/others", "ru"),
            MailPreset("mailru", "Mail.ru", R.string.remote_mail_mailru_help,
                "https://help.mail.ru/mail/login/mailer/", "ru"),
            MailPreset("wp", "WP Poczta", R.string.remote_mail_wp_help,
                "https://pomoc.wp.pl/jak-skonfigurowac-program-pocztowy", "pl"),
            MailPreset("onet", "Onet Poczta", R.string.remote_mail_onet_help,
                "https://pomoc.poczta.onet.pl/programy-pocztowe/adresy-serwerow-potrzebne-do-konfiguracji/x0e6sqz", "pl"),
            MailPreset("custom", getString(R.string.remote_mail_custom), R.string.remote_mail_custom_help),
        ).filter { it.language == null || it.language == appLanguage || it.id == savedMailPreset }
        val mailPreset = Spinner(this)
        val smtpSecurity = Spinner(this)
        val mailPasswordHelp = TextView(this)
        val mailSetupGuide = Button(this).apply { setText(R.string.remote_mail_setup_guide) }
        if (kind == "mail") {
            mailPreset.contentDescription = getString(R.string.remote_mail_provider)
            mailPreset.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
                availableMailPresets.map { it.name })
            form.addView(mailPreset)
            mailPreset.setSelection(availableMailPresets.indexOfFirst { it.id == savedMailPreset }.coerceAtLeast(0))
            setting("username", R.string.remote_mail_address)
            val address = open.getValue("username").apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            }
            form.addView(Button(this).apply {
                setText(R.string.remote_mail_choose_account)
                setOnClickListener {
                    val preset = mailPreset.selectedItemPosition
                    chooseMailAddress(googleOnly = availableMailPresets[preset].id == "gmail") { selected ->
                        if (address.isAttachedToWindow && mailPreset.selectedItemPosition == preset &&
                            address.text.toString().trim() != selected
                        ) {
                            address.setText(selected)
                            secrets["password"]?.text?.clear()
                        }
                    }
                }
            })
            setting("imap_host", R.string.remote_mail_imap_host)
            setting("imap_port", R.string.remote_mail_imap_port, "993", numeric = true)
            setting("smtp_host", R.string.remote_mail_smtp_host)
            setting("smtp_port", R.string.remote_mail_smtp_port, "465", numeric = true)
            smtpSecurity.contentDescription = getString(R.string.remote_mail_smtp_security)
            smtpSecurity.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
                listOf("TLS", "STARTTLS"))
            form.addView(smtpSecurity)
            smtpSecurity.setSelection(if (settings.optString("smtp_security") == "starttls") 1 else 0)
            form.addView(mailPasswordHelp)
            form.addView(mailSetupGuide)
            secret("password", R.string.remote_mail_password, showLabel = R.string.remote_show_password)
            fun updateMailFields() {
                val provider = availableMailPresets[mailPreset.selectedItemPosition.coerceAtLeast(0)]
                val custom = provider.id == "custom"
                for (key in listOf("imap_host", "imap_port", "smtp_host", "smtp_port")) {
                    open.getValue(key).isVisible = custom
                }
                smtpSecurity.isVisible = custom
                val url = provider.guide
                mailPasswordHelp.setText(provider.help)
                mailSetupGuide.isVisible = url != null
                mailSetupGuide.setOnClickListener(if (url == null) null else View.OnClickListener {
                    openMailSetupGuide(url)
                })
                secrets["password"]?.hint = getString(
                    if (custom) R.string.remote_password else R.string.remote_mail_password
                )
            }
            mailPreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) =
                    updateMailFields()
            }
            updateMailFields()
        } else if (kind == "http") {
            setting("url", R.string.remote_url)
            setting("test_path", R.string.remote_test_path, "/")
        } else {
            setting("host", R.string.remote_host)
            val defaultPort = when (kind) {
                "ssh" -> "22"
                "smb" -> "445"
                else -> "443"
            }
            if (kind != "smb") setting("port", R.string.remote_port, defaultPort, numeric = true)
            setting("username", R.string.remote_username)
            if (kind == "ssh") {
                setting("directory", R.string.remote_directory)
            } else if (kind == "smb") {
                setting("share", R.string.remote_smb_share)
            } else {
                setting("hub", R.string.remote_hub)
                setting("routes", R.string.remote_vpn_routes)
            }
        }
        val authOptions = when (kind) {
            "ssh" -> linkedMapOf("password" to R.string.remote_password, "key" to R.string.remote_private_key)
            "http" -> linkedMapOf("none" to R.string.remote_no_auth, "bearer" to R.string.remote_bearer,
                "header" to R.string.remote_header_auth)
            "smb" -> linkedMapOf("password" to R.string.remote_password, "none" to R.string.remote_smb_anonymous)
            else -> linkedMapOf("password" to R.string.remote_password)
        }
        val auth = Spinner(this).apply {
            adapter = ArrayAdapter(this@RemoteConnectionsActivity, android.R.layout.simple_spinner_dropdown_item,
                authOptions.values.map { getString(it) })
            setSelection(authOptions.keys.indexOf(settings.optString("auth")).coerceAtLeast(0))
        }
        if (kind != "vpn" && kind != "mail") form.addView(auth)
        when (kind) {
            "ssh" -> {
                secret("password", R.string.remote_password, showLabel = R.string.remote_show_password)
                secret("private_key", R.string.remote_private_key, multiline = true)
                secret("key_passphrase", R.string.remote_key_passphrase, showLabel = R.string.remote_show_passphrase)
            }
            "http" -> {
                setting("header", R.string.remote_header)
                secret("api_token", R.string.remote_token, showLabel = R.string.remote_show_token)
            }
            "mail" -> Unit
            else -> secret("password", R.string.remote_password, showLabel = R.string.remote_show_password)
        }
        if (kind == "smb") {
            val advanced = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                isVisible = false
            }
            form.addView(CheckBox(this).apply {
                setText(R.string.remote_smb_advanced)
                setOnCheckedChangeListener { _, expanded -> advanced.isVisible = expanded }
            })
            form.addView(advanced)
            setting("port", R.string.remote_port, "445", numeric = true)
            setting("domain", R.string.remote_smb_domain)
            setting("directory", R.string.remote_directory)
            for (key in listOf("port", "domain", "directory")) {
                val field = open.getValue(key)
                form.removeView(field)
                advanced.addView(field)
            }
        }
        fun updateAuthFields() {
            val mode = authOptions.keys.elementAt(auth.selectedItemPosition.coerceAtLeast(0))
            secrets["password"]?.isVisible = mode == "password"
            secrets["private_key"]?.isVisible = mode == "key"
            secrets["key_passphrase"]?.isVisible = mode == "key"
            secrets["api_token"]?.isVisible = mode != "none"
            secretToggles.forEach { (key, toggle) ->
                toggle.isVisible = secrets.getValue(key).isVisible
                if (!toggle.isVisible) toggle.isChecked = false
            }
            open["header"]?.isVisible = mode == "header"
            if (kind == "smb") {
                open["username"]?.isVisible = mode == "password"
                open["domain"]?.isVisible = mode == "password"
            }
        }
        auth.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) =
                updateAuthFields()
        }
        updateAuthFields()

        val autoReconnect = Switch(this).apply {
            setText(R.string.remote_vpn_auto_reconnect)
            isChecked = settings.optBoolean("auto_reconnect")
        }
        if (kind == "vpn") form.addView(autoReconnect)
        val udpAcceleration = Switch(this).apply {
            setText(R.string.remote_vpn_udp_option)
            isChecked = settings.optBoolean("udp_acceleration")
        }
        val udpStatus = TextView(this)
        if (kind == "vpn") form.addView(udpAcceleration)

        val journal = TextView(this).apply {
            setTextIsSelectable(true)
            maxLines = 6
            movementMethod = android.text.method.ScrollingMovementMethod.getInstance()
        }
        val copyLog = Button(this).apply { setText(R.string.remote_vpn_copy_log) }
        val status = TextView(this).apply {
            setTextIsSelectable(true)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        form.addView(status)
        val test = Button(this).apply { setText(R.string.remote_test) }
        form.addView(test)
        val showShares = Button(this).apply { setText(R.string.remote_smb_list_shares) }
        if (kind == "smb") form.addView(showShares)
        if (kind == "vpn") {
            form.addView(udpStatus)
            form.addView(journal)
            form.addView(copyLog)
        }
        val vpnObserver: () -> Unit = {
            status.text = AgentVpn.label(this)
            udpStatus.isVisible = AgentVpn.active
            udpStatus.text = AgentVpn.udpLabel(this)
            test.setText(if (AgentVpn.active) R.string.remote_vpn_disconnect else R.string.remote_vpn_connect)
            journal.text = AgentVpn.journal()
            journal.post {
                val lastLine = journal.layout?.height ?: 0
                journal.scrollTo(0, (lastLine - journal.height).coerceAtLeast(0))
            }
            copyLog.isEnabled = journal.text.isNotEmpty()
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(if (kind == "vpn") R.string.softether_client_title else formTitle)
            .setView(ScrollView(this).apply { addView(form) })
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.remote_save, null)
        if (item.has("id")) builder.setNeutralButton(R.string.remote_delete, null)
        val dialog = builder.create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        fun cancelMailAutofill() {
            if (kind == "mail" && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                dialog.context.getSystemService(AutofillManager::class.java)?.cancel()
            }
        }
        dialog.setOnDismissListener {
            cancelMailAutofill()
            if (kind == "vpn") AgentVpn.remove(vpnObserver)
            filledSecrets.clear()
            secrets.values.forEach { it.text.clear() }
        }
        if (kind == "vpn") AgentVpn.observe(vpnObserver)
        if (kind == "mail" && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            dialog.window?.decorView?.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        dialog.show()
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val delete = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        if (profileId.isNotBlank() && secretToggles.isNotEmpty()) {
            scope.launch {
                val result = call("load_form_secrets", JSONObject().put("id", profileId).put("kind", kind))
                val saved = result.optJSONObject("secrets") ?: return@launch
                if (!dialog.isShowing) return@launch
                if (kind == "mail" &&
                    (open.getValue("username").text.toString().trim() != settings.optString("username") ||
                        availableMailPresets[mailPreset.selectedItemPosition].id != settings.optString("preset"))) return@launch
                for (key in secretToggles.keys) {
                    val field = secrets.getValue(key)
                    val value = saved.optString(key)
                    if (field.text.isEmpty() && value.isNotEmpty()) {
                        filledSecrets[key] = value
                        field.setText(value)
                    }
                }
            }
        }

        fun payload(): JSONObject {
            val publicSettings = JSONObject()
            open.forEach { (key, field) -> if (field.isVisible) publicSettings.put(key, field.text.toString()) }
            if (kind == "vpn") {
                publicSettings.put("auto_reconnect", autoReconnect.isChecked)
                publicSettings.put("udp_acceleration", udpAcceleration.isChecked)
                if (endpoint(publicSettings) == vpnPinEndpoint) publicSettings.put("certificate_pin", vpnPin)
            }
            if (kind == "mail") {
                publicSettings.put("preset", availableMailPresets[mailPreset.selectedItemPosition].id)
                publicSettings.put("smtp_enabled", true)
                publicSettings.put("smtp_security", if (smtpSecurity.selectedItemPosition == 1) "starttls" else "tls")
            }
            publicSettings.put("auth", authOptions.keys.elementAt(auth.selectedItemPosition.coerceAtLeast(0)))
            if (kind == "ssh" && endpoint(publicSettings) == trustedEndpoint) {
                publicSettings.put("fingerprint", trustedFingerprint)
            }
            val privateSettings = JSONObject()
            secrets.forEach { (key, field) ->
                if (field.isVisible) {
                    val value = field.text.toString()
                    val usesAutofill = value == filledSecrets[key]
                    privateSettings.put(key, if (usesAutofill) "" else value)
                }
            }
            val group = when (val position = groupChoice.selectedItemPosition) {
                newGroupPosition -> newGroup.text.toString()
                else -> availableGroups.getOrNull(position - 1).orEmpty()
            }
            return JSONObject().put("id", profileId)
                .put("name", name.text.toString()).put("group", group)
                .put("description", description.text.toString()).put("kind", kind)
                .put("settings", publicSettings).put("secrets", privateSettings)
        }

        val statusDefaultColor = status.textColors
        fun run(operation: String, data: JSONObject) {
            save.isEnabled = false
            delete.isEnabled = false
            test.isEnabled = false
            cancelMailAutofill()
            status.setTextColor(statusDefaultColor)
            status.setText(R.string.remote_working)
            scope.launch {
                val result = call(operation, data)
                if (!dialog.isShowing) {
                    if (operation != "test") refresh()
                    return@launch
                }
                save.isEnabled = true
                delete.isEnabled = true
                test.isEnabled = true
                val code = result.optString("status")
                if (code == "ok" && operation != "test") {
                    dialog.dismiss()
                    refresh()
                    return@launch
                }
                if (code == "fingerprint") {
                    val tested = data.getJSONObject("settings")
                    val fingerprint = result.getString("fingerprint")
                    val message = getString(R.string.remote_verify_fingerprint,
                        tested.getString("host"), tested.getString("port"), fingerprint)
                    status.setText(R.string.remote_trust_needed)
                    status.setTextColor(ContextCompat.getColor(this@RemoteConnectionsActivity, R.color.diagnostic_partial))
                    AlertDialog.Builder(this@RemoteConnectionsActivity)
                        .setTitle(R.string.remote_trust_title)
                        .setMessage(message)
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.remote_trust_action) { _, _ ->
                            trustedEndpoint = endpoint(tested)
                            trustedFingerprint = fingerprint
                            val current = payload()
                            if (endpoint(current.getJSONObject("settings")) == trustedEndpoint) run("test", current)
                        }.show()
                    return@launch
                }
                if (kind == "smb" && operation == "test" && code in setOf("auth", "smb_share") &&
                    data.getJSONObject("settings").optString("auth") == "none") {
                    auth.setSelection(authOptions.keys.indexOf("password"))
                    status.setText(R.string.remote_smb_guest_share_unavailable)
                    open.getValue("username").requestFocus()
                    return@launch
                }
                val resource = when (code) {
                    "ok" -> R.string.remote_success
                    "http" -> R.string.remote_http_status
                    "host_mismatch" -> R.string.remote_host_mismatch
                    "unpinned" -> R.string.remote_exec_unpinned
                    "auth" -> R.string.remote_auth_failed
                    "key" -> R.string.remote_key_failed
                    "https_required" -> R.string.remote_https_required
                    "credentials_required" -> R.string.remote_credentials_required
                    "connection" -> R.string.remote_connection_failed
                    "mail_tls_failed" -> R.string.remote_mail_tls_failed
                    "mail_vault_failed" -> R.string.remote_mail_vault_failed
                    "mail_test_failed" -> R.string.remote_mail_test_failed
                    "unavailable" -> if (kind == "mail" && operation == "test")
                        R.string.remote_mail_test_failed else R.string.remote_unavailable
                    "mail_imap_ok" -> R.string.remote_mail_imap_ok
                    "mail_both_ok" -> R.string.remote_mail_both_ok
                    "mail_imap_denied" -> R.string.remote_mail_imap_denied
                    "mail_imap_failed" -> R.string.remote_mail_imap_failed
                    "mail_smtp_failed" -> R.string.remote_mail_smtp_failed
                    "smb_share" -> R.string.remote_smb_share_failed
                    "invalid_vpn_routes" -> R.string.remote_vpn_invalid_routes
                    "invalid" -> R.string.remote_invalid
                    "conflict" -> R.string.remote_conflict
                    else -> R.string.remote_unavailable
                }
                status.text = when {
                    code == "http" || (code == "ok" && result.has("http")) ->
                        getString(R.string.remote_http_status, result.optInt("http"))
                    else -> getString(resource)
                }
                val color = when (code) {
                    "ok", "mail_imap_ok", "mail_both_ok" -> R.color.diagnostic_success
                    "mail_smtp_failed" -> R.color.diagnostic_partial
                    else -> R.color.diagnostic_failure
                }
                status.setTextColor(ContextCompat.getColor(this@RemoteConnectionsActivity, color))
                if (code == "host_mismatch") {
                    AlertDialog.Builder(this@RemoteConnectionsActivity)
                        .setMessage(R.string.remote_host_mismatch)
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.remote_reset_trust) { _, _ ->
                            trustedFingerprint = ""
                            run("test", payload())
                        }.show()
                }
            }
        }
        fun listSmbShares() {
            val data = payload()
            val values = data.getJSONObject("settings")
            val host = values.optString("host").trim()
            val port = values.optString("port").trim().toIntOrNull()
            if (host.isBlank() || host.any { it.isWhitespace() || it in "/@" } || port == null || port !in 1..65535) {
                status.setText(R.string.remote_invalid)
                return
            }
            val anonymous = values.optString("auth") == "none"
            val username = values.optString("username").trim()
            val domain = values.optString("domain").trim()
            val sameAccount = endpoint(values) == endpoint(settings) &&
                username == settings.optString("username") && domain == settings.optString("domain")
            val entered = data.getJSONObject("secrets").optString("password")
            val password = if (entered.isEmpty() && sameAccount) filledSecrets["password"].orEmpty() else entered
            if (!anonymous && (username.isBlank() || password.isEmpty())) {
                status.setText(R.string.remote_credentials_required)
                return
            }
            showShares.isEnabled = false
            test.isEnabled = false
            save.isEnabled = false
            status.setText(R.string.remote_smb_loading_shares)
            scope.launch {
                val shares = withContext(Dispatchers.IO) {
                    try {
                        SmbConnectionCheck().listShares(host, port, domain, username, password, anonymous)
                    } catch (_: Exception) {
                        null
                    }
                }
                if (!dialog.isShowing) return@launch
                showShares.isEnabled = true
                test.isEnabled = true
                save.isEnabled = true
                if (payload().toString() != data.toString()) {
                    status.setText(R.string.remote_smb_list_again)
                    return@launch
                }
                if (shares.isNullOrEmpty()) {
                    if (anonymous) {
                        auth.setSelection(authOptions.keys.indexOf("password"))
                        status.setText(R.string.remote_smb_guest_list_unavailable)
                        open.getValue("username").requestFocus()
                    } else {
                        status.setText(if (shares == null) R.string.remote_smb_list_failed else R.string.remote_smb_list_empty)
                    }
                    return@launch
                }
                status.text = ""
                AlertDialog.Builder(this@RemoteConnectionsActivity)
                    .setTitle(R.string.remote_smb_list_shares)
                    .setItems(shares.toTypedArray()) { _, index ->
                        open.getValue("share").setText(shares[index])
                        run("test", payload())
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }

        showShares.setOnClickListener { listSmbShares() }
        if (browseShares) showShares.performClick()

        fun validateVpnFields(data: JSONObject, connecting: Boolean): Boolean {
            val values = data.getJSONObject("settings")
            val missing = buildList {
                if (!connecting && data.optString("name").isBlank()) add(R.string.remote_name)
                if (values.optString("host").isBlank()) add(R.string.remote_host)
                if (values.optString("port").isBlank()) add(R.string.remote_port)
                if (values.optString("hub").isBlank()) add(R.string.remote_hub)
                if (values.optString("username").isBlank()) add(R.string.remote_username)
                if (connecting && values.optString("routes").isBlank()) add(R.string.remote_vpn_routes_label)
                val hasSavedPassword = profileId.isNotBlank() && vpnBinding(values) == savedVpnBinding &&
                    (0 until (savedSlots?.length() ?: 0)).any { savedSlots?.optString(it) == "password" }
                if (connecting && data.getJSONObject("secrets").optString("password").isEmpty() && !hasSavedPassword) {
                    add(R.string.remote_password)
                }
            }
            if (missing.isNotEmpty()) {
                status.text = getString(R.string.remote_vpn_missing, missing.joinToString(", ") { getString(it) })
                return false
            }
            if (values.optString("port").trim().toIntOrNull() !in 1..65535) {
                status.setText(R.string.remote_vpn_invalid_port)
                return false
            }
            if (values.optString("host").trim().any { it.isWhitespace() || it in "/@" }) {
                status.setText(R.string.remote_vpn_invalid_host)
                return false
            }
            return true
        }

        fun launchVpn(vpn: JSONObject, password: String, displayName: String, pin: String) {
            val config = AgentVpn.config(this, vpn, password, displayName)
            val request = VpnRequest(config, pin, vpn.optBoolean("auto_reconnect"))
            val permission = VpnService.prepare(this)
            if (permission == null) AgentVpn.start(this, config, pin, request.reconnect)
            else {
                pendingVpn = request
                vpnPermission.launch(permission)
            }
        }

        save.setOnClickListener {
            val data = payload()
            if (kind != "vpn" || validateVpnFields(data, connecting = false)) run("save", data)
        }
        test.setOnClickListener {
            when {
                kind != "vpn" -> run("test", payload())
                AgentVpn.active -> AgentVpn.stop(this)
                else -> {
                    val data = payload()
                    if (!validateVpnFields(data, connecting = true)) return@setOnClickListener
                    test.isEnabled = false
                    status.setText(R.string.remote_working)
                    scope.launch {
                        val result = call("prepare_vpn", data)
                        if (!dialog.isShowing) return@launch
                        if (result.optString("status") != "ok") {
                            test.isEnabled = true
                            status.setText(when (result.optString("status")) {
                                "credentials_required" -> R.string.remote_credentials_required
                                "invalid_vpn_routes" -> R.string.remote_vpn_invalid_routes
                                else -> R.string.remote_unavailable
                            })
                            return@launch
                        }
                        val vpn = result.getJSONObject("settings")
                        val host = vpn.getString("host")
                        val port = vpn.getString("port").toInt()
                        val profileName = data.optString("name").ifBlank { host }
                        val storedPin = vpn.optString("certificate_pin")
                        status.setText(R.string.remote_vpn_reading_certificate)
                        var certificateError: String? = null
                        val pin = withContext(Dispatchers.IO) {
                            try {
                                VpnServerCertificate.fingerprint(host, port)
                            } catch (error: java.io.IOException) {
                                certificateError = "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
                                null
                            }
                        }
                        if (!dialog.isShowing) return@launch
                        test.isEnabled = true
                        if (pin == null) {
                            status.text = listOfNotNull(
                                getString(R.string.remote_vpn_certificate_failed, host, port),
                                certificateError
                            ).joinToString("\n")
                            return@launch
                        }
                        if (payload().toString() != data.toString()) {
                            status.setText(R.string.remote_vpn_fields_changed)
                            return@launch
                        }
                        val password = result.getString("password")
                        if (storedPin == pin) {
                            launchVpn(vpn, password, profileName, pin)
                            return@launch
                        }
                        val message = if (storedPin.isEmpty()) {
                            getString(R.string.remote_vpn_trust_first, host, port, VpnServerCertificate.display(pin))
                        } else {
                            getString(R.string.remote_vpn_trust_changed, host, port,
                                VpnServerCertificate.display(storedPin), VpnServerCertificate.display(pin))
                        }
                        status.setText(R.string.remote_trust_needed)
                        AlertDialog.Builder(this@RemoteConnectionsActivity)
                            .setTitle(if (storedPin.isEmpty()) R.string.remote_vpn_trust_title else R.string.remote_vpn_changed_title)
                            .setMessage(message)
                            .setNegativeButton(R.string.cancel, null)
                            .setPositiveButton(R.string.remote_trust_action) { _, _ ->
                                if (payload().toString() != data.toString()) {
                                    status.setText(R.string.remote_vpn_fields_changed)
                                    return@setPositiveButton
                                }
                                test.isEnabled = false
                                save.isEnabled = false
                                delete.isEnabled = false
                                data.put("name", profileName)
                                data.getJSONObject("settings").put("certificate_pin", pin)
                                scope.launch saveTrust@ {
                                    val saved = call("save", data)
                                    if (!dialog.isShowing) return@saveTrust
                                    test.isEnabled = true
                                    save.isEnabled = true
                                    delete.isEnabled = dialog.getButton(AlertDialog.BUTTON_NEUTRAL).text.isNotEmpty()
                                    if (saved.optString("status") != "ok") {
                                        status.setText(if (saved.optString("status") == "conflict") R.string.remote_conflict else R.string.remote_unavailable)
                                        return@saveTrust
                                    }
                                    profileId = saved.getString("id")
                                    savedVpnBinding = vpnBinding(vpn)
                                    vpnPinEndpoint = endpoint(vpn)
                                    vpnPin = pin
                                    if (name.text.isBlank()) name.setText(profileName)
                                    refresh()
                                    launchVpn(vpn, password, profileName, pin)
                                }
                            }.show()
                    }
                }
            }
        }
        if (connectVpn) test.performClick()
        copyLog.setOnClickListener {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("VPN", AgentVpn.journal()))
        }
        delete.setOnClickListener {
            AlertDialog.Builder(this)
                .setMessage(R.string.remote_delete_confirm)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.remote_delete) { _, _ ->
                    run("delete", JSONObject().put("id", item.getString("id")))
                }.show()
        }
    }

    override fun finish() {
        super.finish()
        if (kind == "permissions" && android.os.Build.VERSION.SDK_INT < 34) {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
