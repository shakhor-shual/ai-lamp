package com.ailamp.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.chaquo.python.Python
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class MyAssistantsPage(
    private val activity: MainActivity,
    private val loadProfiles: suspend () -> List<Profile>,
    private val addProfile: (Int) -> Unit,
    private val openProfile: (Profile, Int) -> Unit,
    private val requestWifiNamePermission: () -> Unit,
    private val onWifiTrustChanged: () -> Unit,
    private val remoteHost: () -> String?,
    private val onClose: () -> Unit,
) {
    data class Profile(val id: String, val name: String, val active: Boolean, val running: Boolean)

    private val app = activity.application as AiLampApplication
    private val registry = app.groupRegistry
    private val access = app.lanWebAccess
    private val client = RemoteAgentClient(activity)
    private val host = activity.findViewById<View>(R.id.my_assistants)
    private val scroll = host.findViewById<ScrollView>(R.id.my_assistants_scroll)
    private val devices = host.findViewById<LinearLayout>(R.id.my_devices_body)
    private val profiles = host.findViewById<LinearLayout>(R.id.my_profiles_body)
    val isOpen get() = host.isVisible

    private val wifi = app.trustedWifi
    private val wifiTrust = SwitchCompat(activity).apply {
        minHeight = dp(52)
        switchPadding = dp(12)
        setPaddingRelative(dp(12), dp(6), dp(12), dp(6))
        setText(R.string.group_wifi)
        setTextAppearance(R.style.ShellMenuText)
    }
    private val wifiStatus = TextView(activity).apply { setPaddingRelative(dp(12), 0, dp(12), dp(8)) }
    private val wifiPermission = button(R.string.trusted_wifi_allow, requestWifiNamePermission)
    private var wifiUpdates: Job? = null

    private val trustedDevices = column().apply { setPaddingRelative(dp(12), 0, 0, 0) }
    private val deviceRows = column()
    private val discoveryStatus = TextView(activity)
    private val newcomers = column()
    private val addDevice = addButton(R.string.group_add_other_device) { scan(includeNearby = true) }
    private val manualAddress = button(R.string.remote_manual_address) { pairDevice() }
    private val showPin = button(R.string.group_show_join_pin) { togglePin() }
    private val pin = TextView(activity).apply {
        textSize = 26f
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
    }
    private val pinHint = TextView(activity).apply {
        setText(R.string.group_pin_hint)
        gravity = Gravity.CENTER
    }

    private var inactiveProfilesExpanded = false
    private var profileRows = emptyList<Profile>()
    private var registered = emptyMap<String, String>()
    private var discovered = emptyList<RemoteDiscovery.Found>()
    private var showingNearby = false
    private var search: Job? = null
    private var profileLoad: Job? = null
    private var observations: Job? = null
    private var statusUpdates: Job? = null
    private var pinJob: Job? = null
    private var securedForPin = false

    init {
        host.findViewById<View>(R.id.my_assistants_back).setOnClickListener { onClose() }
        devices.addView(wifiTrust)
        devices.addView(wifiStatus)
        devices.addView(wifiPermission)
        val trustedDevicesHeading = button(R.string.group_trusted_devices) {}
        androidx.core.view.ViewCompat.setAccessibilityHeading(trustedDevicesHeading, true)
        trustedDevicesHeading.setOnClickListener {
            trustedDevices.isVisible = !trustedDevices.isVisible
            if (!trustedDevices.isVisible) resetDeviceSearch()
            updateSectionHeading(trustedDevicesHeading, trustedDevices.isVisible)
        }
        trustedDevices.isVisible = false
        updateSectionHeading(trustedDevicesHeading, expanded = false)
        devices.addView(trustedDevicesHeading)
        devices.addView(trustedDevices)
        trustedDevices.addView(deviceRows)
        trustedDevices.addView(addDevice)
        trustedDevices.addView(discoveryStatus)
        trustedDevices.addView(newcomers)
        trustedDevices.addView(manualAddress)
        devices.addView(showPin)
        devices.addView(pin)
        devices.addView(pinHint)
        resetDeviceSearch()
        pin.isVisible = false
        pinHint.isVisible = false
    }

    fun show(open: Boolean) {
        host.isVisible = open
        if (!open) {
            resetDeviceSearch()
            profileLoad?.cancel()
            observations?.cancel()
            statusUpdates?.cancel()
            wifiUpdates?.cancel()
            hidePin()
            return
        }
        scroll.scrollTo(0, 0)
        val remote = remoteHost()
        host.findViewById<TextView>(R.id.my_assistants_title).text = if (remote == null)
            activity.getString(R.string.ai_group) else activity.getString(R.string.assistants_on_host, remote)
        host.findViewById<View>(R.id.my_devices_heading).isVisible = remote == null
        if (remote != null) {
            devices.isVisible = false
        }
        renderDevices()
        renderProfiles()
        refreshProfiles()
        if (remote == null) scan(includeNearby = false)
        observations?.cancel()
        observations = activity.lifecycleScope.launch {
            registry.members.collectLatest {
                registered = registry.registeredNames()
                if (isOpen) {
                    renderDevices()
                    renderNearby()
                }
            }
        }
        statusUpdates?.cancel()
        statusUpdates = activity.lifecycleScope.launch {
            access.status.collectLatest { updateNetwork(it) }
        }
        updateNetwork(access.status.value)
        wifiUpdates?.cancel()
        if (remote == null) {
            refreshWifiRow()
            wifiUpdates = activity.lifecycleScope.launch {
                wifi.current.collectLatest(::renderWifi)
            }
        }
    }

    fun refreshWifiRow() {
        if (!isOpen || remoteHost() != null) return
        wifi.refreshSsid()
        renderWifi(wifi.current.value)
    }

    private fun renderWifi(current: TrustedWifi.Current) {
        val ssid = current.ssid
        wifiTrust.setOnCheckedChangeListener(null)
        wifiTrust.isEnabled = ssid != null
        wifiTrust.isChecked = current.trusted
        val title = activity.getString(R.string.group_wifi)
        if (ssid != null) {
            wifiTrust.showMenuSummary(title, ssid)
            wifiTrust.setOnCheckedChangeListener { _, checked ->
                wifi.setCurrentTrusted(ssid, checked)
                renderWifi(wifi.current.value)
                onWifiTrustChanged()
            }
        } else {
            wifiTrust.text = title
            wifiStatus.setText(if (current.connected) R.string.trusted_wifi_unknown else R.string.trusted_wifi_disconnected)
        }
        wifiStatus.isVisible = ssid == null
        wifiPermission.isVisible = current.connected && ssid == null &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
    }

    fun refreshProfiles() {
        profileLoad?.cancel()
        profileLoad = activity.lifecycleScope.launch {
            profileRows = try {
                loadProfiles()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                emptyList()
            }
            if (isOpen) {
                renderDevices()
                renderProfiles()
            }
        }
    }

    fun networkSectionChanged(expanded: Boolean) {
        if (!expanded) {
            resetDeviceSearch()
            hidePin()
        }
        updateNetwork(access.status.value)
    }

    private fun resetDeviceSearch() {
        search?.cancel()
        search = null
        showingNearby = false
        discovered = emptyList()
        renderNearby()
        addDevice.setText(R.string.group_add_other_device)
        addDevice.isEnabled = true
        discoveryStatus.isVisible = false
    }

    private fun scan(includeNearby: Boolean) {
        resetDeviceSearch()
        showingNearby = includeNearby
        addDevice.setText(if (includeNearby) R.string.remote_search_retry else R.string.group_add_other_device)
        renderNearby()
        discoveryStatus.setText(R.string.remote_searching)
        discoveryStatus.isVisible = includeNearby
        addDevice.isEnabled = !includeNearby
        search = activity.lifecycleScope.launch {
            try {
                if (includeNearby) {
                    val found = registry.find()
                    registry.refresh(found)
                    ensureActive()
                    discovered = found
                } else {
                    registry.refresh(force = true)
                }
                ensureActive()
                registered = registry.registeredNames()
                renderDevices()
                renderNearby()
                if (includeNearby && newcomers.childCount == 0)
                    discoveryStatus.setText(R.string.group_no_new_devices)
                else discoveryStatus.isVisible = false
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (isActive && includeNearby) discoveryStatus.setText(R.string.remote_unavailable)
            } finally {
                if (isActive) addDevice.isEnabled = true
            }
        }
    }

    private fun renderDevices() {
        deviceRows.removeAllViews()
        val local = profileRows.firstOrNull { it.active }
        val localStatus = when {
            local == null -> activity.getString(R.string.assistant_no_running)
            local.running -> activity.getString(R.string.group_device_running, local.name)
            else -> activity.getString(R.string.group_device_selected, local.name)
        }
        deviceRows.addView(label(R.string.assistant_this_device, localStatus))
        val current = registry.members.value.associateBy { it.device.id }
        val linked = client.devices().associateBy { it.id }
        val names = (linked.mapValues { it.value.name } + registered).mapValues { (id, name) ->
            client.displayName(id, name)
        }
        if (names.isEmpty()) deviceRows.addView(TextView(activity).apply { setText(R.string.group_devices_empty) })
        for ((id, name) in names.entries.sortedBy { it.value.lowercase() }) {
            val member = current[id]
            val active = member?.agents?.firstOrNull { it.active }
            val label = active?.name.orEmpty().ifBlank { activity.getString(R.string.voice_assistant) }
            val status = when {
                member?.reachable != true -> activity.getString(R.string.group_device_offline)
                !member.rosterKnown -> activity.getString(R.string.group_device_roster_unavailable)
                active == null -> activity.getString(R.string.group_device_online)
                active.running -> activity.getString(R.string.group_device_running, label)
                else -> activity.getString(R.string.group_device_selected, label)
            }
            deviceRows.addView(actionRow(name, status, opensSettings = true) {
                val origin = member?.device?.origin ?: linked[id]?.origin
                editTrustedDevice(id, name, origin?.toString())
            })
        }
    }

    private fun renderNearby() {
        newcomers.removeAllViews()
        manualAddress.isVisible = showingNearby
        if (!showingNearby) return
        val linked = client.devices().mapTo(mutableSetOf()) { it.id }.apply { addAll(registered.keys) }
        discovered.filter { it.device.id !in linked }.sortedBy { it.device.name.lowercase() }.forEach { record ->
            newcomers.addView(actionRow(record.device.name, null) { pairDevice(discovered = record.device) })
        }
    }

    private fun renderProfiles() {
        profiles.removeAllViews()
        val locale = activity.resources.configuration.locales[0]
        val collator = java.text.Collator.getInstance(locale)
        val current = profileRows.firstOrNull { it.active }
        if (current != null) {
            val activeAssistant = activity.layoutInflater.inflate(R.layout.assistant_name_action, profiles, false) as Button
            activeAssistant.text = current.name
            activeAssistant.setOnClickListener { openProfile(current, profileRows.size) }
            profiles.addView(activeAssistant)
        }
        val inactive = profileRows.filter { it != current }
            .sortedWith { first, second -> collator.compare(first.name, second.name) }
        val list = column().apply { setPaddingRelative(dp(12), 0, 0, 0) }
        val heading = button(R.string.group_inactive_profiles) {}
        heading.setOnClickListener {
            inactiveProfilesExpanded = !inactiveProfilesExpanded
            list.isVisible = inactiveProfilesExpanded
            updateSectionHeading(heading, inactiveProfilesExpanded)
        }
        updateSectionHeading(heading, inactiveProfilesExpanded)
        profiles.addView(heading)
        list.isVisible = inactiveProfilesExpanded
        for (profile in inactive) {
            list.addView(actionRow(profile.name, null, opensSettings = true) { openProfile(profile, profileRows.size) })
        }
        list.addView(addButton(R.string.agent_profile_add) { addProfile(profileRows.size + 1) })
        profiles.addView(list)
    }

    private fun updateSectionHeading(heading: Button, expanded: Boolean) {
        val icon = if (expanded) R.drawable.ic_section_collapse else R.drawable.ic_section_expand
        heading.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, icon, 0)
        val state = if (expanded) R.string.agent_section_expanded else R.string.agent_section_collapsed
        androidx.core.view.ViewCompat.setStateDescription(heading, activity.getString(state))
    }

    private fun editTrustedDevice(id: String, name: String, address: String?) {
        val fields = column().apply { setPadding(dp(20), 0, dp(20), 0) }
        val nameInput = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSingleLine()
            setHint(R.string.group_device_display_name)
            setText(name)
            filters = arrayOf(InputFilter.LengthFilter(80))
        }
        fields.addView(nameInput)
        fields.addView(TextView(activity).apply {
            setText(R.string.group_device_current_address)
            setPadding(0, dp(12), 0, 0)
        })
        fields.addView(TextView(activity).apply {
            text = address ?: activity.getString(R.string.group_device_address_unknown)
            setTextIsSelectable(address != null)
            setPadding(0, dp(4), 0, dp(8))
        })
        AlertDialog.Builder(activity)
            .setTitle(R.string.group_trusted_device)
            .setView(ScrollView(activity).apply { addView(fields) })
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.remote_chat_forget) { _, _ -> confirmExclusion(id, name) }
            .setPositiveButton(R.string.remote_save) { _, _ ->
                val updated = nameInput.text.toString().trim()
                if (updated != name) {
                    client.setDisplayName(id, updated)
                    renderDevices()
                }
            }
            .show()
    }

    private fun confirmExclusion(id: String, name: String) {
        AlertDialog.Builder(activity)
            .setMessage(activity.getString(R.string.remote_management_revoke_confirm, name))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.remote_chat_forget) { _, _ ->
                activity.lifecycleScope.launch {
                    try {
                        registry.exclude(id)
                        client.setDisplayName(id, "")
                        registered = registry.registeredNames()
                        renderDevices()
                        renderNearby()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        toast(R.string.remote_unavailable)
                    }
                }
            }.show()
    }

    private fun pairDevice(discovered: RemoteAgentClient.Device? = null) {
        val fields = column().apply { setPadding(dp(20), 0, dp(20), 0) }
        val name = EditText(activity).apply {
            setSingleLine()
            setHint(R.string.remote_chat_device_name)
            setText(discovered?.name)
        }
        val address = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            setHint(R.string.remote_chat_address)
            setText(discovered?.origin?.toString())
        }
        val pinEntry = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(6))
            setSingleLine()
            setHint(R.string.remote_chat_pairing_code)
        }
        fields.addView(TextView(activity).apply { setText(R.string.remote_chat_pairing_hint) })
        if (discovered != null) fields.addView(label(discovered.name, null))
        else {
            fields.addView(name)
            fields.addView(address)
        }
        fields.addView(pinEntry)
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.remote_chat_add_device)
            .setView(ScrollView(activity).apply { addView(fields) })
            .setPositiveButton(android.R.string.ok, null).setNegativeButton(android.R.string.cancel, null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val origin = RemoteAgentClient.parseAddress(address.text.toString())
            if (origin == null) {
                address.error = activity.getString(R.string.remote_chat_invalid_address)
                return@setOnClickListener
            }
            val code = pinEntry.text.toString()
            if (!code.matches(Regex("[0-9]{6}"))) {
                pinEntry.error = activity.getString(R.string.remote_chat_pairing_code)
                return@setOnClickListener
            }
            val deviceName = name.text.toString().trim().take(80)
            pinEntry.text.clear()
            dialog.dismiss()
            activity.lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val session = client.pair(origin, deviceName, code, discovered)
                        try {
                            client.saveAgents(session.device, session.agents())
                            if (discovered == null && deviceName.isNotBlank()) {
                                client.setDisplayName(session.device.id, deviceName)
                            }
                        } finally {
                            runCatching { session.close() }
                        }
                    }
                    if (isOpen) scan(includeNearby = false)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: RemoteAgentClient.PairingRejected) {
                    toast(R.string.remote_chat_pin_rejected)
                } catch (_: Exception) {
                    toast(R.string.remote_chat_failed)
                }
            }
        }
    }

    private fun updateNetwork(status: LanWebAccess.Status) {
        showPin.isEnabled = status.url != null
        if (status.url == null) hidePin()
    }

    private fun togglePin() {
        if (pin.isVisible) {
            hidePin()
            return
        }
        if (pinJob?.isActive == true || !showPin.isEnabled) return
        pinJob = activity.lifecycleScope.launch {
            val code = withContext(Dispatchers.IO) {
                runCatching {
                    Python.getInstance().getModule("remote_management").callAttr("local_pairing_code").toString()
                }.getOrNull()
            }
            if (!isOpen || !devices.isVisible || !showPin.isEnabled) return@launch
            if (code == null) {
                toast(R.string.remote_unavailable)
                return@launch
            }
            val flag = WindowManager.LayoutParams.FLAG_SECURE
            if ((activity.window.attributes.flags and flag) == 0) {
                activity.window.addFlags(flag)
                securedForPin = true
            }
            pin.text = code
            pin.isVisible = true
            pinHint.isVisible = true
            showPin.setText(R.string.group_hide_pin)
            delay(300_000)
            hidePin()
        }
    }

    fun hidePin() {
        pinJob?.cancel()
        pinJob = null
        pin.text = ""
        pin.isVisible = false
        pinHint.isVisible = false
        showPin.setText(R.string.group_show_join_pin)
        if (securedForPin) {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            securedForPin = false
        }
    }

    private fun actionRow(name: String, status: String?, opensSettings: Boolean = false, clicked: () -> Unit) =
        label(name, status, opensSettings).apply {
            val selectable = android.util.TypedValue()
            activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, selectable, true)
            if (selectable.resourceId != 0) setBackgroundResource(selectable.resourceId)
            isFocusable = true
            setOnClickListener { clicked() }
        }

    private fun label(id: Int, subtitle: String?) = label(activity.getString(id), subtitle)

    private fun label(name: String, subtitle: String?, opensSettings: Boolean = false) = column().apply {
        minimumHeight = dp(52)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(8), dp(12), dp(8))
        addView(TextView(activity).apply {
            text = name
            applyListNameStyle()
            if (opensSettings) {
                compoundDrawablePadding = dp(8)
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_settings_destination, 0)
            }
        })
        subtitle?.let { addView(TextView(activity).apply { text = it }) }
    }

    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

    private fun button(id: Int, clicked: () -> Unit) =
        (activity.layoutInflater.inflate(R.layout.my_assistants_action, host as LinearLayout, false) as Button).apply {
        setText(id)
        setOnClickListener { clicked() }
    }

    private fun TextView.applyListNameStyle() {
        textSize = 16f
        setTypeface(typeface, Typeface.BOLD)
    }

    private fun addButton(id: Int, clicked: () -> Unit) = button(id, clicked).apply {
        applyListNameStyle()
        setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_add_small, 0, 0, 0)
    }

    private fun toast(id: Int) = Toast.makeText(activity, id, Toast.LENGTH_LONG).show()

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
}
