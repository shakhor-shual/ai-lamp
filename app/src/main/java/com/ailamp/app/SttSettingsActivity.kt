package com.ailamp.app

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import java.text.Collator
import java.util.Locale

class SttSettingsActivity : AppCompatActivity() {
    private val preferences by lazy { VoiceSettings.preferences(this) }
    private lateinit var languageButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_stt_settings)
        findViewById<View>(R.id.stt_back).setOnClickListener { finish() }
        bindVoiceSwitch(R.id.voice_keep_screen_on, VoiceSettings.KEEP_VOICE_SCREEN_ON, true)
        bindVoiceSwitch(R.id.voice_headset_background, VoiceSettings.HEADSET_BACKGROUND, false)
        languageButton = findViewById(R.id.voice_recognition_language)
        updateRecognitionLanguage()
        languageButton.setOnClickListener { chooseRecognitionLanguage() }
        bindDictationPause()
        findViewById<View>(R.id.open_voice_chat).setOnClickListener {
            setResult(RESULT_OK)
            finish()
        }
    }

    private fun bindDictationPause() {
        val slider = findViewById<SeekBar>(R.id.voice_dictation_pause)
        val label = findViewById<TextView>(R.id.voice_dictation_pause_label)
        fun showValue(seconds: Int) {
            val value = if (seconds == 0) getString(R.string.stt_single_phrase)
                else getString(R.string.stt_pause_seconds, seconds)
            label.text = getString(R.string.tts_value_label, getString(R.string.stt_dictation_pause), value)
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

    private fun bindVoiceSwitch(id: Int, key: String, default: Boolean) {
        findViewById<SwitchCompat>(id).apply {
            isChecked = preferences.getBoolean(key, default)
            setOnCheckedChangeListener { _, checked -> preferences.edit().putBoolean(key, checked).apply() }
        }
    }

    private fun updateRecognitionLanguage() {
        val locale = Locale.forLanguageTag(VoiceSettings.recognitionLanguage(this))
        val name = locale.getDisplayName(resources.configuration.locales[0])
        languageButton.text = getString(R.string.tts_value_label, getString(R.string.stt_language), name)
    }

    private fun chooseRecognitionLanguage() {
        val displayLocale = resources.configuration.locales[0]
        val locales = Locale.getISOLanguages().map(Locale::forLanguageTag)
            .sortedWith(compareBy(Collator.getInstance(displayLocale)) { it.getDisplayLanguage(displayLocale) })
        val selected = preferences.getString(VoiceSettings.RECOGNITION_LANGUAGE, null)
        val choices = listOf(getString(R.string.stt_same_as_tts)) + locales.map { it.getDisplayLanguage(displayLocale) }

        AlertDialog.Builder(this)
            .setTitle(R.string.stt_language)
            .setSingleChoiceItems(choices.toTypedArray(), locales.indexOfFirst { it.toLanguageTag() == selected } + 1) { dialog, index ->
                preferences.edit().putString(
                    VoiceSettings.RECOGNITION_LANGUAGE, locales.getOrNull(index - 1)?.toLanguageTag()
                ).apply()
                updateRecognitionLanguage()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
