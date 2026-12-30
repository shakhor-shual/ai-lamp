package com.ailamp.app

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.res.ColorStateList
import android.graphics.Color
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ImageButton
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class DdnsProfilesPage(
    private val activity: AppCompatActivity, private val list: LinearLayout, private val refreshButton: ImageButton,
) {
    private val ddns = (activity.application as AiLampApplication).wireGuard.ddns
    private var activeProfile: WireGuardDdns.Profile? = null
    private var records: WireGuardDdns.PublishedAddresses? = null
    private lateinit var lastUpdateLabel: TextView
    private lateinit var domainLabel: TextView
    private lateinit var summary: LinearLayout
    private var refreshAnimation: ObjectAnimator? = null
    private var updatingProfileId: String? = null
    private var lookupRevision = 0

    fun bind() {
        activity.lifecycleScope.launch {
            ddns.revision.collect {
                val previous = activeProfile
                render()
                if (activeProfile != previous) records = null
                renderSummary()
                refreshRecords()
            }
        }
        activity.lifecycleScope.launch { ddns.status.collect { renderSummary() } }
        activity.lifecycleScope.launch {
            while (isActive) {
                delay(30_000)
                refreshRecords()
            }
        }
    }

    private fun render() = with(activity) {
        list.removeAllViews()
        val profiles = ddns.profiles()
        val active = ddns.activeProfileId()
        activeProfile = profiles.firstOrNull { it.id == active }
        lastUpdateLabel = TextView(this).apply {
            textSize = 14f
            setSingleLine()
            ellipsize = android.text.TextUtils.TruncateAt.END
            val spacing = (6 * resources.displayMetrics.density).toInt()
            setPadding(0, 0, 0, spacing)
        }.also(list::addView)
        domainLabel = TextView(this).apply {
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextIsSelectable(true)
        }.also(list::addView)
        summary = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }.also(list::addView)
        list.addView(button(R.string.ddns_pick_profile) {
            val names = listOf(getString(R.string.ddns_no_active_profile)) + profiles.map { it.settings.host }
            AlertDialog.Builder(this).setTitle(R.string.ddns_pick_profile)
                .setSingleChoiceItems(names.toTypedArray(), profiles.indexOfFirst { it.id == active } + 1) { dialog, index ->
                    dialog.dismiss()
                    lifecycleScope.launch { change { ddns.select(profiles.getOrNull(index - 1)?.id) } }
                }.setNegativeButton(android.R.string.cancel, null).show()
        }.apply {
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_settings_destination, 0)
            isEnabled = profiles.isNotEmpty()
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(activity, R.color.shell_accent))
            setTextColor(Color.WHITE)
            alpha = if (isEnabled) 1f else 0.55f
        })
        if (profiles.isEmpty()) {
            list.addView(TextView(this).apply { setText(R.string.remote_empty) })
        }
        for (profile in profiles) {
            val settings = profile.settings
            list.addView(button { edit(profile) }.apply {
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_settings_destination, 0)
                text = "${settings.provider.label} · ${settings.host}"
            })
        }
    }

    private fun renderSummary() {
        if (!::summary.isInitialized) return
        val profile = activeProfile
        lastUpdateLabel.isVisible = profile != null
        domainLabel.isVisible = profile != null
        domainLabel.text = profile?.settings?.host
        summary.isVisible = profile != null
        refreshButton.isVisible = profile != null
        refreshButton.isEnabled = updatingProfileId == null
        if (profile == null) return
        val result = ddns.status.value
        val lastUpdated = maxOf(result.ipv4?.updatedAt ?: 0L, result.ipv6?.updatedAt ?: 0L)
        lastUpdateLabel.text = if (lastUpdated > 0) {
            val time = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(lastUpdated))
            activity.getString(R.string.ddns_last_update_summary, time)
        } else activity.getString(R.string.ddns_no_update_yet)
        val addresses = records
        summary.removeAllViews()
        addAddress("IPv4", addresses?.ipv4, result.ipv4, 17f)
        val hasIpv6 = ddns.hasPublicIpv6()
        addAddress("IPv6", addresses?.ipv6.takeIf { hasIpv6 }, result.ipv6.takeIf { hasIpv6 }, 14f)
    }

    private fun addAddress(
        family: String, addresses: List<String>?, record: WireGuardDdns.RecordStatus?, size: Float,
    ) = with(activity) {
        val density = resources.displayMetrics.density
        val section = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val spacing = (3 * density).toInt()
            setPadding(0, spacing, 0, spacing)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = true
        }
        row.addView(TextView(this).apply {
            text = "$family:"
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = (8 * density).toInt() })
        row.addView(TextView(this).apply {
            text = when {
                addresses == null -> getString(R.string.ddns_address_unknown)
                addresses.isEmpty() -> getString(R.string.ddns_address_unpublished)
                else -> addresses.joinToString("\n")
            }
            textSize = size
            if (!addresses.isNullOrEmpty()) typeface = android.graphics.Typeface.MONOSPACE
            breakStrategy = android.text.Layout.BREAK_STRATEGY_SIMPLE
            setTextIsSelectable(true)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        section.addView(row)
        record?.error?.let { error ->
            section.addView(TextView(this).apply {
                text = listOfNotNull(getString(error), record.providerReply).joinToString(" · ")
                textSize = 14f
            })
        }
        summary.addView(section)
    }

    fun updateActive() {
        val profile = activeProfile ?: return
        activity.lifecycleScope.launch { update(profile) }
    }

    private suspend fun refreshRecords() {
        val profile = activeProfile ?: return
        val revision = ++lookupRevision
        val addresses = try {
            ddns.publishedAddresses(profile.settings.host)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            WireGuardDdns.PublishedAddresses(null, null)
        }
        if (activeProfile == profile && revision == lookupRevision) {
            records = addresses
            renderSummary()
        }
    }

    private suspend fun update(profile: WireGuardDdns.Profile) {
        if (updatingProfileId != null) return
        updatingProfileId = profile.id
        renderSummary()
        refreshAnimation = ObjectAnimator.ofFloat(refreshButton, View.ROTATION, 0f, 360f).apply {
            duration = 850L
            interpolator = android.view.animation.LinearInterpolator()
            repeatCount = ValueAnimator.INFINITE
            start()
        }
        try {
            ddns.updateNow(profile.id)
            refreshRecords()
        } finally {
            refreshAnimation?.cancel()
            refreshAnimation = null
            refreshButton.rotation = 0f
            updatingProfileId = null
            if (!activity.isDestroyed) renderSummary()
        }
    }

    private suspend fun change(action: suspend () -> Unit): Boolean = try {
        action()
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        Toast.makeText(activity, R.string.remote_unavailable, Toast.LENGTH_SHORT).show()
        false
    }

    private fun column() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val horizontal = (16 * resources.displayMetrics.density).toInt()
        val vertical = horizontal / 2
        setPadding(horizontal, vertical, horizontal, vertical)
    }

    private fun button(label: Int? = null, action: () -> Unit) = Button(activity).apply {
        isAllCaps = false
        if (label != null) setText(label)
        setOnClickListener { action() }
    }

    fun edit(profile: WireGuardDdns.Profile? = null): Unit = with(activity) {
        val saved = profile?.settings
        val providers = WireGuardDdns.Provider.entries
        val form = column()
        val provider = Spinner(this).apply {
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item,
                providers.map { it.label })
            setSelection(saved?.provider?.ordinal ?: 0)
        }
        val host = EditText(this).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setHint(R.string.wireguard_ddns_host)
            setText(saved?.host.orEmpty())
        }
        val user = EditText(this).apply {
            setSingleLine()
            setHint(R.string.wireguard_ddns_user)
            setText(saved?.user.orEmpty())
        }
        val secret = EditText(this).apply {
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
        }
        var originalCredential: String? = null
        val showCredential = android.widget.CheckBox(this).apply {
            setOnCheckedChangeListener { _, shown ->
                secret.transformationMethod = if (shown) null
                    else android.text.method.PasswordTransformationMethod.getInstance()
                secret.setSelection(secret.length())
            }
        }
        fun sameSavedAccount(): Boolean = saved != null &&
            provider.selectedItemPosition == saved.provider.ordinal &&
            host.text.toString().trim().equals(saved.host, ignoreCase = true) &&
            (saved.provider != WireGuardDdns.Provider.NO_IP || user.text.toString().trim() == saved.user)
        fun refreshFields() {
            val noIp = provider.selectedItemPosition == WireGuardDdns.Provider.NO_IP.ordinal
            user.isVisible = noIp
            secret.setHint(if (noIp) R.string.wireguard_ddns_password else R.string.wireguard_ddns_token)
            showCredential.setText(if (noIp) R.string.remote_show_password else R.string.wireguard_ddns_show_token)
            val sameAccount = sameSavedAccount()
            val original = originalCredential ?: return
            if (sameAccount && secret.text.isEmpty()) secret.setText(original)
            if (!sameAccount && secret.text.toString() == original) {
                showCredential.isChecked = false
                secret.text.clear()
            }
        }
        provider.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) =
                refreshFields()
        }
        host.doAfterTextChanged { refreshFields() }
        user.doAfterTextChanged { refreshFields() }
        for (view in listOf(provider, host, user, secret, showCredential)) form.addView(view)
        refreshFields()
        val builder = AlertDialog.Builder(this).setTitle(R.string.wireguard_ddns_title)
            .setView(ScrollView(this).apply { addView(form) })
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.remote_save, null)
        if (profile != null) builder.setNeutralButton(R.string.remote_delete, null)
        val dialog = builder.create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener {
            originalCredential = null
            secret.text.clear()
        }
        dialog.show()
        if (profile != null) lifecycleScope.launch {
            val value = try {
                ddns.savedCredential(profile)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (dialog.isShowing && secret.text.isEmpty()) {
                    secret.error = getString(R.string.wireguard_ddns_credential_unavailable)
                }
                null
            }
            if (dialog.isShowing) {
                originalCredential = value
                refreshFields()
            }
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val selected = providers[provider.selectedItemPosition]
            val settings = WireGuardDdns.Settings(selected, host.text.toString().trim().lowercase(java.util.Locale.ROOT),
                if (selected == WireGuardDdns.Provider.NO_IP) user.text.toString().trim() else "")
            val password = secret.text.toString().trim()
                .takeUnless { sameSavedAccount() && it == originalCredential }.orEmpty()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            lifecycleScope.launch {
                try {
                    ddns.save(profile?.id, settings, password)
                    dialog.dismiss()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    host.error = getString(R.string.wireguard_ddns_invalid)
                } finally {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                }
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            if (profile != null) AlertDialog.Builder(activity)
                .setMessage(getString(R.string.ddns_delete_confirm, profile.settings.host))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.remote_delete) { _, _ ->
                    lifecycleScope.launch {
                        if (change { ddns.remove(profile.id) }) dialog.dismiss()
                    }
                }.show()
        }
        Unit
    }

}
