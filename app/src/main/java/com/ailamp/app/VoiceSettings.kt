package com.ailamp.app

import android.content.Context
import android.content.Intent
import org.json.JSONObject
import android.speech.tts.TextToSpeech
import androidx.core.app.LocaleManagerCompat
import java.util.Locale

internal data class VoiceSettings(
    val enabled: Boolean,
    val engine: String?,
    val language: String,
    val voice: String?,
    val rate: Float,
    val pitch: Float,
    val fallbackVoice: String? = null,
) {
    fun applyTo(tts: TextToSpeech): Boolean {
        val locale = Locale.forLanguageTag(language)
        val available = if (voice != null || fallbackVoice != null) tts.voices.orEmpty() else emptySet()
        val selected = listOfNotNull(voice, fallbackVoice).any { name ->
            val candidate = available.firstOrNull {
                it.name == name && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
            }
            candidate != null && tts.setVoice(candidate) == TextToSpeech.SUCCESS
        }
        val supported = selected ||
            tts.setLanguage(locale) >= TextToSpeech.LANG_AVAILABLE
        tts.setSpeechRate(rate)
        tts.setPitch(pitch)
        return supported
    }

    companion object {
        const val HIDE_WEB_KEYBOARD = "hide_web_keyboard"
        const val LOCK_ORIENTATION = "voice_lock_orientation"
        const val DOCK_MIC_RIGHT = "voice_dock_mic_right"
        const val DOCK_TRANSPARENCY = "voice_dock_transparency"
        const val DOCK_MAX_TRANSPARENCY = 60
        const val KEEP_VOICE_SCREEN_ON = "voice_keep_screen_on"
        const val HEADSET_BACKGROUND = "voice_headset_background"
        const val DICTATION_PAUSE = "voice_dictation_pause_seconds"
        const val DEFAULT_DICTATION_PAUSE = 3
        const val RECOGNITION_LANGUAGE = "stt_language"

        fun lockOrientation(context: Context) = preferences(context).getBoolean(LOCK_ORIENTATION, true)

        fun preferences(context: Context) = context.getSharedPreferences("ai-lamp", Context.MODE_PRIVATE)

        fun recognitionLanguage(context: Context): String =
            preferences(context).getString(RECOGNITION_LANGUAGE, null) ?: read(context).language

        private val keys = setOf("tts_engine", "tts_lang", "tts_voice", "tts_speed", "tts_pitch")

        fun seedPortable(context: Context) {
            val saved = preferences(context).all.filterKeys { it in keys }
            if (saved.isEmpty()) return
            PortableAgentSettings.update(context) { settings ->
                if (!settings.has("voice")) {
                    settings.put("voice", JSONObject(saved))
                }
            }
        }

        fun save(context: Context, vararg changes: Pair<String, Any?>) {
            val saved = preferences(context).all.filterKeys { it in keys }
            val written = PortableAgentSettings.update(context) { settings ->
                val voice = settings.optJSONObject("voice") ?: JSONObject(saved)
                for ((key, value) in changes) voice.put(key, value ?: JSONObject.NULL)
                settings.put("voice", voice)
            }
            preferences(context).edit().apply {
                for ((key, value) in changes) {
                    when (value) {
                        null -> remove(key)
                        is String -> putString(key, value)
                        is Float -> putFloat(key, value)
                    }
                }
            }.apply()
            if (!written) android.widget.Toast.makeText(context,
                R.string.archive_portable_settings_failed, android.widget.Toast.LENGTH_SHORT).show()
        }

        fun read(context: Context): VoiceSettings = preferences(context).run {
            val portable = PortableAgentSettings.read(context).optJSONObject("voice")
            fun string(key: String): String? =
                if (portable?.has(key) == true) {
                    if (portable.isNull(key)) null else portable.opt(key) as? String
                } else getString(key, null)
            fun number(key: String, min: Float, max: Float): Float =
                (portable?.optDouble(key, Double.NaN)?.toFloat()?.takeIf(Float::isFinite)
                    ?: getFloat(key, 1f)).coerceIn(min, max)
            val engine = string("tts_engine")
            val localEngine = getString("tts_engine", null)
            fun installed(name: String) = context.packageManager.resolveService(
                Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE).setPackage(name), 0
            ) != null
            val selectedEngine = engine?.let { if (installed(it)) it else localEngine?.takeIf(::installed) }
            val voice = string("tts_voice")
            VoiceSettings(
                getBoolean("tts_enabled", true),
                selectedEngine,
                string("tts_lang")
                    ?: (LocaleManagerCompat.getSystemLocales(context)[0] ?: Locale.ENGLISH).toLanguageTag(),
                voice,
                number("tts_speed", 0.3f, 3f),
                number("tts_pitch", 0.5f, 2f),
                fallbackVoice = if (voice != null) getString("tts_voice", null)?.takeUnless { it == voice } else null,
            )
        }
    }
}
