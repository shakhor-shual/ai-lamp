package com.ailamp.app

import android.content.Context
import android.content.Intent
import android.speech.tts.TextToSpeech
import androidx.core.app.LocaleManagerCompat
import com.chaquo.python.Python
import org.json.JSONObject
import java.io.File
import java.util.Locale

internal data class VoiceSettings(
    val enabled: Boolean,
    val engine: String?,
    val language: String,
    val voice: String?,
    val rate: Float,
    val pitch: Float,
) {
    data class SpeechProfile(val id: String, val language: String?, val name: String?)

    fun applyTo(tts: TextToSpeech): Boolean {
        val locale = Locale.forLanguageTag(language)
        val selected = voice?.let { name ->
            val candidate = tts.voices.orEmpty().firstOrNull {
                it.name == name && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
            }
            candidate != null && tts.setVoice(candidate) == TextToSpeech.SUCCESS
        } ?: false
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
        const val AUTO_SEND = "voice_chat_auto_send"
        private const val MUTE_DURING_DICTATION = "voice_mute_during_dictation"
        const val DICTATION_MUTE_SECONDS = "voice_dictation_mute_seconds"
        const val MAX_DICTATION_MUTE_SECONDS = 3

        fun dictationMuteSeconds(preferences: android.content.SharedPreferences): Int {
            val previous = if (preferences.getBoolean(MUTE_DURING_DICTATION, false))
                MAX_DICTATION_MUTE_SECONDS else 0
            return preferences.getInt(DICTATION_MUTE_SECONDS, previous).coerceIn(0, MAX_DICTATION_MUTE_SECONDS)
        }
        const val DICTATION_PAUSE = "voice_dictation_pause_seconds"
        const val DEFAULT_DICTATION_PAUSE = 3

        fun lockOrientation(context: Context) = preferences(context).getBoolean(LOCK_ORIENTATION, true)

        fun preferences(context: Context) = context.getSharedPreferences("ai-lamp", Context.MODE_PRIVATE)

        fun activeAssistantName(context: Context): String? = runCatching {
            if (!Python.isStarted()) return null
            val value = Python.getInstance().getModule("start_gateway")
                .callAttr("active_assistant_name", context.filesDir.absolutePath)
            value?.toString()?.trim()?.takeIf(String::isNotEmpty)
        }.getOrNull()

        fun assistantSpeechProfile(): SpeechProfile? = runCatching {
            if (!Python.isStarted()) return null
            val data = Python.getInstance().getModule("start_gateway")
                .callAttr("read_agent_speech_settings")?.toString() ?: return null
            val profile = JSONObject(data)
            val id = (profile.opt("ami_uuid") as? String)?.takeIf(String::isNotBlank) ?: return null
            SpeechProfile(
                id,
                (profile.opt("agent_language") as? String)?.takeIf(String::isNotBlank),
                (profile.opt("agent_name") as? String)?.takeIf(String::isNotBlank),
            )
        }.getOrNull()

        fun speechLocale(context: Context, language: String?): Locale =
            language?.let { Locale.forLanguageTag(it.replace('_', '-')) }?.takeIf { it.language.isNotBlank() }
                ?: LocaleManagerCompat.getSystemLocales(context)[0] ?: Locale.ENGLISH

        fun recognitionLanguage(context: Context): String =
            speechLocale(context, assistantSpeechProfile()?.language).toLanguageTag()

        fun speechLanguageFields(context: Context, language: String?): JSONObject {
            val locale = speechLocale(context, language)
            val template = locale.language.takeIf { it in setOf("en", "pl", "ru", "de", "fr", "es", "el") } ?: "en"
            return JSONObject()
                .put("agent_language", language ?: JSONObject.NULL)
                .put("template_locale", template)
                .put("language_label", locale.getDisplayLanguage(Locale.forLanguageTag(template)))
        }

        private val keys = setOf("tts_enabled", "tts_engine", "tts_lang", "tts_voice", "tts_speed", "tts_pitch")

        private fun legacyVoice(context: Context, directory: File) =
            if (directory == File(context.filesDir, "nanobot")) preferences(context).all.filterKeys { it in keys }
            else emptyMap()

        fun seedPortable(context: Context) {
            val directory = AgentProfileFiles.configDirectory(context)
            val saved = legacyVoice(context, directory)
            if (saved.isEmpty()) return
            PortableAgentSettings.update(context, directory) { settings ->
                if (!settings.has("voice")) settings.put("voice", JSONObject(saved))
            }
        }

        fun save(
            context: Context, vararg changes: Pair<String, Any?>,
            directory: File = AgentProfileFiles.configDirectory(context),
        ) {
            val written = savePortableVoice(context, directory, changes.toList())
            if (!written) android.widget.Toast.makeText(context,
                R.string.archive_portable_settings_failed, android.widget.Toast.LENGTH_SHORT).show()
        }

        fun savePortableVoice(context: Context, directory: File, changes: List<Pair<String, Any?>>): Boolean =
            PortableAgentSettings.update(context, directory) { settings ->
                val voice = settings.optJSONObject("voice") ?: JSONObject(legacyVoice(context, directory))
                for ((key, value) in changes) voice.put(key, value ?: JSONObject.NULL)
                settings.put("voice", voice)
            }

        fun portableVoice(context: Context, directory: File): JSONObject =
            PortableAgentSettings.read(context, directory).optJSONObject("voice")
                ?: JSONObject(legacyVoice(context, directory))

        fun read(
            context: Context, directory: File = AgentProfileFiles.configDirectory(context),
        ): VoiceSettings {
            val voice = PortableAgentSettings.read(context, directory).optJSONObject("voice")
                ?: JSONObject(legacyVoice(context, directory))
            fun string(key: String) = voice.opt(key) as? String
            fun number(key: String, min: Float, max: Float): Float =
                (voice.optDouble(key, 1.0).toFloat().takeIf(Float::isFinite) ?: 1f).coerceIn(min, max)
            fun installed(name: String) = context.packageManager.resolveService(
                Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE).setPackage(name), 0
            ) != null
            return VoiceSettings(
                voice.optBoolean("tts_enabled", true),
                string("tts_engine")?.takeIf(::installed),
                string("tts_lang")
                    ?: (LocaleManagerCompat.getSystemLocales(context)[0] ?: Locale.ENGLISH).toLanguageTag(),
                string("tts_voice"),
                number("tts_speed", 0.3f, 3f),
                number("tts_pitch", 0.5f, 2f),
            )
        }
    }
}
