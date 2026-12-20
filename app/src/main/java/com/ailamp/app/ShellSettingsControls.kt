package com.ailamp.app

import android.graphics.Typeface
import android.os.Build
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.chaquo.python.Python
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.Collator
import java.util.Locale

internal class ShellSettingsControls(
    private val activity: AppCompatActivity,
    private val onTextSizeChanged: () -> Unit,
    private val onHeadsetChanged: (Boolean) -> Unit,
) {
    private val preferences = VoiceSettings.preferences(activity)
    private val languageButton = activity.findViewById<Button>(R.id.voice_recognition_language)
    private val componentsButton = activity.findViewById<Button>(R.id.shell_settings_voice_components)
    private var languageRefresh: Job? = null

    fun bind() {
        activity.findViewById<View>(R.id.shell_settings_lan_web_access).setOnClickListener {
            showLanWebAccess()
        }
        activity.findViewById<View>(R.id.shell_settings_dictation).setOnClickListener {
            showVoiceOptions(R.string.shell_dictation_options, dictationSettings())
        }
        activity.findViewById<View>(R.id.shell_settings_voice_display).setOnClickListener {
            showVoiceOptions(R.string.shell_voice_display_heading, voiceDisplaySettings())
        }
        updateRecognitionLanguage()
        languageButton.setOnClickListener { chooseRecognitionLanguage() }
        bindLanguageComponents()
    }

    private fun showLanWebAccess() {
        val access = (activity.application as AiLampApplication).lanWebAccess
        val size = (180 * activity.resources.displayMetrics.density).toInt()
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, 0, padding, 0)
        }
        val toggle = SwitchCompat(activity).apply {
            setText(R.string.lan_web_access_enable)
            isChecked = access.enabled
        }
        val browser = SwitchCompat(activity).apply {
            setText(R.string.lan_web_access_browser)
            isChecked = access.allowBrowser
        }
        val details = TextView(activity).apply { setTextIsSelectable(true) }
        val qr = android.widget.ImageView(activity).apply {
            contentDescription = activity.getString(R.string.lan_web_access_qr)
            isVisible = false
        }
        content.addView(toggle)
        content.addView(browser)
        content.addView(TextView(activity).apply { setText(R.string.lan_web_access_note) })
        content.addView(details)
        content.addView(qr, LinearLayout.LayoutParams(size, size).apply {
            gravity = android.view.Gravity.CENTER_HORIZONTAL
        })
        val devices = Button(activity).apply {
            setText(R.string.remote_management_devices)
            isAllCaps = false
            setOnClickListener { showManagementDevices() }
        }
        val pair = Button(activity).apply {
            setText(R.string.remote_management_pair)
            isAllCaps = false
            setOnClickListener { showManagementPairingCode() }
        }
        content.addView(pair)
        content.addView(devices)
        fun render(status: LanWebAccess.Status) {
            browser.isEnabled = access.enabled
            details.text = when {
                !access.enabled -> ""
                status.url != null -> activity.getString(R.string.lan_web_access_address, status.url)
                status.failed -> activity.getString(R.string.lan_web_access_failed)
                else -> activity.getString(R.string.lan_web_access_waiting)
            }
            qr.isVisible = false
            pair.isEnabled = status.url != null
            devices.isEnabled = status.url != null
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.lan_web_access_title)
            .setView(ScrollView(activity).apply { addView(content) })
            .setPositiveButton(android.R.string.ok, null)
            .show()
        val updates = activity.lifecycleScope.launch {
            access.status.collectLatest { status ->
                render(status)
                val url = status.url ?: return@collectLatest
                if (!access.enabled || !access.allowBrowser) return@collectLatest
                val bitmap = withContext(Dispatchers.IO) {
                    runCatching {
                        val png = Python.getInstance().getModule("lan_web_proxy").callAttr("qr_png", url).toString()
                        val bytes = android.util.Base64.decode(png, android.util.Base64.DEFAULT)
                        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }.getOrNull()
                }
                qr.setImageBitmap(bitmap)
                qr.isVisible = bitmap != null && access.enabled && access.allowBrowser
            }
        }
        toggle.setOnCheckedChangeListener { _, checked ->
            access.setEnabled(checked)
            render(LanWebAccess.Status())
        }
        browser.setOnCheckedChangeListener { _, checked ->
            access.setBrowserAllowed(checked)
            render(LanWebAccess.Status())
        }
        dialog.setOnDismissListener { updates.cancel() }
    }

    private fun showManagementDevices() {
        activity.lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    org.json.JSONArray(Python.getInstance().getModule("remote_management")
                        .callAttr("local_devices").toString())
                }.getOrNull()
            }
            if (saved == null) {
                Toast.makeText(activity, R.string.remote_unavailable, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val rows = List(saved.length(), saved::getJSONObject)
            val names = rows.map { it.getString("name") } + activity.getString(R.string.remote_management_pair)
            AlertDialog.Builder(activity).setTitle(R.string.remote_management_devices)
                .setItems(names.toTypedArray()) { _, index ->
                    val device = rows.getOrNull(index)
                    if (device == null) showManagementPairingCode()
                    else AlertDialog.Builder(activity)
                        .setMessage(activity.getString(R.string.remote_management_revoke_confirm, device.getString("name")))
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.remote_management_revoke) { _, _ ->
                            activity.lifecycleScope.launch {
                                val revoked = withContext(Dispatchers.IO) {
                                    runCatching {
                                        Python.getInstance().getModule("remote_management")
                                            .callAttr("local_revoke", device.getString("id"))
                                    }.isSuccess
                                }
                                if (revoked) showManagementDevices()
                                else Toast.makeText(activity, R.string.remote_unavailable, Toast.LENGTH_SHORT).show()
                            }
                        }.show()
                }.setNegativeButton(android.R.string.cancel, null).show()
        }
    }

    private fun showManagementPairingCode() {
        val address = (activity.application as AiLampApplication).lanWebAccess.status.value.url ?: return
        activity.lifecycleScope.launch {
            val code = withContext(Dispatchers.IO) {
                runCatching {
                    Python.getInstance().getModule("remote_management").callAttr("local_pairing_code").toString()
                }.getOrNull()
            }
            if (code != null) {
                val value = TextView(activity).apply {
                    text = activity.getString(R.string.remote_management_code, address, code)
                    setTextIsSelectable(true)
                    val margin = (24 * resources.displayMetrics.density).toInt()
                    setPadding(margin, 0, margin, 0)
                }
                AlertDialog.Builder(activity).setTitle(R.string.remote_management_pair).setView(value)
                    .setPositiveButton(android.R.string.ok, null).show()
                    .window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }

    private fun voiceDisplaySettings(): View {
        val content = activity.layoutInflater.inflate(R.layout.settings_voice_display, null)
        bindVoiceSwitch(content.findViewById(R.id.shell_settings_lock_orientation), VoiceSettings.LOCK_ORIENTATION, true)
        bindVoiceSwitch(content.findViewById(R.id.voice_keep_screen_on), VoiceSettings.KEEP_VOICE_SCREEN_ON, true)
        bindVoiceSwitch(content.findViewById(R.id.shell_settings_mic_right), VoiceSettings.DOCK_MIC_RIGHT, false)
        bindTransparency(content)
        bindSizeControl(content.findViewById(R.id.text_size_dictation), R.string.text_size_dictation, TextSizePreference.DICTATION)
        bindSizeControl(content.findViewById(R.id.text_size_reply), R.string.text_size_reply, TextSizePreference.REPLY)
        return content
    }

    private fun dictationSettings(): View {
        val content = activity.layoutInflater.inflate(R.layout.settings_voice_dictation, null)
        bindVoiceSwitch(content.findViewById(R.id.shell_settings_auto_send), VoiceSettings.AUTO_SEND, false)
        bindDictationPause(content)
        bindDictationMuteWindow(content)
        content.findViewById<SwitchCompat>(R.id.voice_headset_background).apply {
            isChecked = preferences.getBoolean(VoiceSettings.HEADSET_BACKGROUND, false)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean(VoiceSettings.HEADSET_BACKGROUND, checked).apply()
                onHeadsetChanged(checked)
            }
        }
        return content
    }

    fun showVoiceChatSettings(onDismiss: () -> Unit) {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val sections = listOf(
                R.string.shell_dictation_options to dictationSettings(),
                R.string.shell_voice_display_heading to voiceDisplaySettings(),
            )
            for ((title, controls) in sections) {
                val heading = TextView(activity).apply {
                    setText(title)
                    setTextAppearance(android.R.style.TextAppearance_Material_Subhead)
                    setTypeface(typeface, Typeface.BOLD)
                    val inset = (24 * resources.displayMetrics.density).toInt()
                    setPaddingRelative(inset, inset / 2, inset, inset / 4)
                }
                androidx.core.view.ViewCompat.setAccessibilityHeading(heading, true)
                addView(heading)
                addView(controls)
            }
        }
        showVoiceOptions(R.string.voice_controls_settings, content, onDismiss)
    }

    private fun showVoiceOptions(title: Int, content: View, onDismiss: () -> Unit = {}) {
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(ScrollView(activity).apply { addView(content) })
            .setOnDismissListener { onDismiss() }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun bindTransparency(content: View) {
        val slider = content.findViewById<SeekBar>(R.id.shell_settings_dock_transparency)
        val label = content.findViewById<TextView>(R.id.shell_settings_dock_transparency_label)
        val title = activity.getString(R.string.voice_controls_transparency)
        fun showValue(value: Int) {
            label.text = activity.getString(R.string.text_size_percent, title, value)
        }
        slider.max = VoiceSettings.DOCK_MAX_TRANSPARENCY
        slider.progress = preferences.getInt(VoiceSettings.DOCK_TRANSPARENCY, 0)
        showValue(slider.progress)
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) {
                showValue(progress)
                if (fromUser) preferences.edit().putInt(VoiceSettings.DOCK_TRANSPARENCY, progress).apply()
            }

            override fun onStartTrackingTouch(view: SeekBar) = Unit
            override fun onStopTrackingTouch(view: SeekBar) = Unit
        })
    }

    private fun bindLanguageComponents() {
        val button = componentsButton
        button.setOnClickListener {
            button.isEnabled = false
            button.setText(R.string.voice_weights_loading)
            activity.lifecycleScope.launch {
                val message = try {
                    val status = withContext(Dispatchers.IO) {
                        installLanguageComponents(VoiceSettings.recognitionLanguage(activity))
                    }
                    when (status) {
                        "installed", "style_installed" -> R.string.voice_weights_installed
                        "current" -> R.string.voice_weights_current
                        else -> R.string.voice_weights_unavailable
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w("AILampVoice", "Voice component installation failed: ${error.javaClass.simpleName}")
                    R.string.voice_weights_failed
                } finally {
                    button.setText(R.string.shell_voice_components)
                    button.isEnabled = true
                    updateRecognitionLanguage()
                }
                Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun installLanguageComponents(language: String): String {
        if (!Python.isStarted()) return "unavailable"
        val python = Python.getInstance()
        val pack = python.getModule("start_gateway")
            .callAttr("install_agent_voice_pack", language).toString()
        if (pack in setOf("installed", "style_installed", "current")) return pack
        val result = python.getModule("voice_weight_store").callAttr("install_json",
            File(activity.filesDir, "voice-weights").absolutePath, language)
        return JSONObject(result.toString()).getString("status")
    }

    private fun bindDictationPause(content: View) {
        val slider = content.findViewById<SeekBar>(R.id.voice_dictation_pause)
        val label = content.findViewById<TextView>(R.id.voice_dictation_pause_label)
        fun showValue(seconds: Int) {
            val value = if (seconds == 0) activity.getString(R.string.stt_single_phrase)
                else activity.getString(R.string.stt_pause_seconds, seconds)
            label.text = activity.getString(R.string.tts_value_label, activity.getString(R.string.stt_dictation_pause), value)
        }
        slider.progress = preferences.getInt(
            VoiceSettings.DICTATION_PAUSE, VoiceSettings.DEFAULT_DICTATION_PAUSE,
        ).coerceIn(0, slider.max)
        showValue(slider.progress)
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) {
                showValue(progress)
                if (fromUser) preferences.edit().putInt(VoiceSettings.DICTATION_PAUSE, progress).apply()
            }

            override fun onStartTrackingTouch(view: SeekBar) = Unit
            override fun onStopTrackingTouch(view: SeekBar) = Unit
        })
    }

    private fun bindDictationMuteWindow(content: View) {
        val slider = content.findViewById<SeekBar>(R.id.voice_mute_window)
        val label = content.findViewById<TextView>(R.id.voice_mute_window_label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            slider.isVisible = false
            label.isVisible = false
            return
        }
        fun showValue(seconds: Int) {
            val value = if (seconds == 0) activity.getString(R.string.voice_mute_window_off)
                else activity.getString(R.string.stt_pause_seconds, seconds)
            label.text = activity.getString(R.string.tts_value_label,
                activity.getString(R.string.voice_mute_during_dictation), value)
        }
        slider.max = VoiceSettings.MAX_DICTATION_MUTE_SECONDS
        slider.progress = VoiceSettings.dictationMuteSeconds(preferences)
        showValue(slider.progress)
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) {
                showValue(progress)
                if (fromUser) preferences.edit().putInt(VoiceSettings.DICTATION_MUTE_SECONDS, progress).apply()
            }

            override fun onStartTrackingTouch(view: SeekBar) = Unit
            override fun onStopTrackingTouch(view: SeekBar) = Unit
        })
    }

    private fun bindVoiceSwitch(control: SwitchCompat, key: String, default: Boolean) {
        control.isChecked = preferences.getBoolean(key, default)
        control.setOnCheckedChangeListener { _, checked -> preferences.edit().putBoolean(key, checked).apply() }
    }

    fun updateRecognitionLanguage() {
        languageRefresh?.cancel()
        languageRefresh = activity.lifecycleScope.launch {
            val profile = withContext(Dispatchers.IO) { VoiceSettings.assistantSpeechProfile() }
            val language = VoiceSettings.speechLocale(activity, profile?.language)
                .getDisplayName(activity.resources.configuration.locales[0])
            languageButton.showCurrentLanguage(activity.getString(R.string.stt_language), language)
            if (componentsButton.isEnabled) {
                componentsButton.showCurrentLanguage(activity.getString(R.string.shell_voice_components), language)
            }
        }
    }

    private fun chooseRecognitionLanguage() {
        activity.lifecycleScope.launch {
            languageButton.isEnabled = false
            val profile = try {
                withContext(Dispatchers.IO) { VoiceSettings.assistantSpeechProfile() }
            } finally {
                languageButton.isEnabled = true
            }
            if (profile == null) {
                Toast.makeText(activity, R.string.profile_error, Toast.LENGTH_LONG).show()
                return@launch
            }
            showSpeechLanguagePicker(activity, profile.language) { selected ->
                if (selected != profile.language) saveRecognitionLanguage(profile, selected)
            }
        }
    }

    private fun saveRecognitionLanguage(profile: VoiceSettings.SpeechProfile, selected: String?) {
        activity.lifecycleScope.launch {
            languageButton.isEnabled = false
            try {
                val fields = VoiceSettings.speechLanguageFields(activity, selected).put("ami_uuid", profile.id)
                withContext(Dispatchers.IO) {
                    Python.getInstance().getModule("start_gateway")
                        .callAttr("agent_profile", "save_language", fields.toString())
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("AILampVoice", "Speech language save failed: ${error.javaClass.simpleName}")
                Toast.makeText(activity, R.string.profile_error, Toast.LENGTH_LONG).show()
            } finally {
                languageButton.isEnabled = true
                updateRecognitionLanguage()
            }
        }
    }

    private fun bindSizeControl(row: View, titleId: Int, setting: TextSizePreference) {
        val label = row.findViewById<TextView>(R.id.text_size_label)
        val preview = row.findViewById<TextView>(R.id.text_size_preview)
        val slider = row.findViewById<SeekBar>(R.id.text_size_slider)
        val title = activity.getString(titleId)
        label.text = title

        fun render(value: Int) {
            preview.textSize = value.toFloat()
        }

        val size = setting.read(preferences)
        slider.isSaveEnabled = false
        slider.contentDescription = title
        slider.max = (setting.max - setting.min) / setting.step
        slider.progress = (size - setting.min) / setting.step
        render(size)
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val value = setting.min + progress * setting.step
                render(value)
                if (fromUser) {
                    setting.write(preferences, value)
                    onTextSizeChanged()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }

}

internal fun Button.showSpeechLanguage(language: String?) {
    val locale = VoiceSettings.speechLocale(context, language)
    showCurrentLanguage(context.getString(R.string.stt_language), locale.getDisplayName(resources.configuration.locales[0]))
}

internal fun showSpeechLanguagePicker(activity: AppCompatActivity, current: String?, onSelected: (String?) -> Unit) {
    val displayLocale = activity.resources.configuration.locales[0]
    val selected = current?.let { Locale.forLanguageTag(it.replace('_', '-')) }?.takeIf { it.language.isNotBlank() }
    val locales = (Locale.getISOLanguages().map(Locale::forLanguageTag) + listOfNotNull(selected))
        .distinctBy(Locale::toLanguageTag)
        .sortedWith(compareBy(Collator.getInstance(displayLocale)) { it.getDisplayName(displayLocale) })
    val systemLanguage = VoiceSettings.speechLocale(activity, null).getDisplayName(displayLocale)
    val names = listOf(activity.getString(R.string.profile_language_system_named, systemLanguage)) +
        locales.map { it.getDisplayName(displayLocale) }
    showSettingsLanguagePicker(activity, R.string.stt_language, names, locales.indexOfFirst { it == selected } + 1) { index ->
        onSelected(locales.getOrNull(index - 1)?.toLanguageTag())
    }
}

internal fun Button.showCurrentLanguage(title: String, language: String) {
    val value = SpannableString("($language)")
    value.setSpan(RelativeSizeSpan(0.82f), 0, value.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    value.setSpan(StyleSpan(Typeface.ITALIC), 0, value.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    text = TextUtils.concat(title, "\n", value)
}

internal fun showSettingsLanguagePicker(
    activity: AppCompatActivity,
    title: Int,
    names: List<String>,
    selected: Int,
    onSelected: (Int) -> Unit,
) {
    val header = activity.layoutInflater.inflate(R.layout.settings_language_picker_header, null)
    header.findViewById<TextView>(R.id.settings_language_title).setText(title)
    AlertDialog.Builder(activity)
        .setCustomTitle(header)
        .setSingleChoiceItems(names.toTypedArray(), selected) { dialog, index ->
            dialog.dismiss()
            onSelected(index)
        }
        .setNegativeButton(R.string.cancel, null)
        .show()
}
