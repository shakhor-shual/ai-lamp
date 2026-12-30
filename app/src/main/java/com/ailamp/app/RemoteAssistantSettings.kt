package com.ailamp.app

import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

internal class RemoteAssistantSettings(
    private val activity: MainActivity,
    private val remote: RemoteChatPanel,
    private val profile: RemoteAgentClient.Agent? = null,
) {
    fun create(done: () -> Unit = {}) {
        val name = field(activity.getString(R.string.profile_name))
        form(activity.getString(R.string.agent_profile_create), listOf(name)) {
            val value = name.text.toString().trim()
            if (value.isEmpty() || value.length > 120) false
            else { remote.createAssistant(value, done); true }
        }
    }

    private fun settings(section: String, changes: JSONObject? = null, name: String? = null,
                         result: (JSONObject) -> Unit = {}) {
        remote.settings(section, changes, name, profile, result)
    }

    fun profile(user: Boolean, title: String, onSaved: (JSONObject) -> Unit = {}) = settings("personalization") { profile ->
        val prefix = if (user) "user" else "agent"
        val name = field(activity.getString(R.string.profile_name), profile.string("${prefix}_name"))
        val genders = listOf("", "female", "male")
        val gender = Spinner(activity).apply {
            adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, listOf(
                "—", activity.getString(R.string.profile_gender_female), activity.getString(R.string.profile_gender_male),
            ))
            setSelection(genders.indexOf(profile.string("${prefix}_gender")).coerceAtLeast(0))
        }
        val language = field(activity.getString(R.string.profile_language), profile.string("agent_language"))
        val formLabel = if (user) R.string.profile_user_address_form else R.string.intro_speech_form
        val controls = mutableListOf<View>(name, label(formLabel), gender)
        if (!user) controls.add(language)
        form(title, controls, if (user) null else ({
            settings("voice") { voice -> voice(voice) }
        })) {
            if (name.length() > 120 || (!user && language.length() > 120)) return@form false
            val changes = JSONObject()
                .put("${prefix}_name", nullable(name.text.toString().trim()))
                .put("${prefix}_gender", nullable(genders[gender.selectedItemPosition]))
            if (!user) changes.put("agent_language", nullable(language.text.toString().trim()))
            settings("personalization", changes, result = onSaved)
            true
        }
    }

    private fun voice(current: JSONObject) {
        val labels = mapOf("tts_engine" to R.string.tts_engine, "tts_lang" to R.string.tts_language,
            "tts_voice" to R.string.tts_voice, "tts_speed" to R.string.tts_speed, "tts_pitch" to R.string.tts_pitch)
        val fields = labels.mapValues { (key, label) -> field(activity.getString(label), current.string(key)) }
        val enabled = CheckBox(activity).apply {
            setText(R.string.voice_enable_reply_audio)
            isChecked = current.optBoolean("tts_enabled")
        }
        form(activity.getString(R.string.voice_settings_title), listOf(enabled) + fields.values) {
            val changes = JSONObject().put("tts_enabled", enabled.isChecked)
            for ((key, input) in fields) {
                val value = input.text.toString().trim()
                if (value == current.string(key)) continue
                val setting = when (key) {
                    "tts_speed" -> value.toDoubleOrNull()?.takeIf { it in 0.3..3.0 } ?: return@form false
                    "tts_pitch" -> value.toDoubleOrNull()?.takeIf { it in 0.5..2.0 } ?: return@form false
                    else -> if (value.length > 256) return@form false else nullable(value)
                }
                changes.put(key, setting)
            }
            settings("voice", changes)
            true
        }
    }

    fun prompts(section: String, title: String) = settings(section) { settings ->
        val list = settings.getJSONArray("files")
        val names = List(list.length()) { list.getString(it) }
        choose(title, names) { index ->
            val name = names[index]
            settings(section, name = name) { file ->
                val input = field(name, file.getString("text")).apply {
                    isSingleLine = false
                    minLines = 6
                    gravity = android.view.Gravity.TOP
                }
                form(name, listOf(input)) {
                    settings(section, JSONObject().put("revision", file.getString("revision"))
                        .put("text", input.text.toString()), name)
                    true
                }
            }
        }
    }

    private fun choose(title: String, rows: List<String>, select: (Int) -> Unit) {
        AlertDialog.Builder(activity).setTitle(title)
            .apply {
                if (rows.isEmpty()) setMessage(R.string.remote_settings_empty)
                else setItems(rows.toTypedArray()) { _, index -> select(index) }
            }.setNegativeButton(android.R.string.cancel, null).show()
            .window?.decorView?.setBackgroundColor(ContextCompat.getColor(activity, R.color.remote_surface))
    }

    private fun form(title: String, controls: List<View>, voice: (() -> Unit)? = null, save: () -> Boolean) {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val inset = (resources.displayMetrics.density * 20).toInt()
            setPadding(inset, 0, inset, inset)
            controls.forEach { addView(it) }
        }
        val dialog = AlertDialog.Builder(activity).setTitle(title)
            .setView(ScrollView(activity).apply { addView(content) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok, null)
            .apply { voice?.let { setNeutralButton(R.string.voice_settings_title) { _, _ -> it() } } }.show()
        dialog.window?.decorView?.setBackgroundColor(ContextCompat.getColor(activity, R.color.remote_surface))
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (save()) dialog.dismiss()
        }
    }

    private fun field(hint: String, value: String = "") = EditText(activity).apply {
        this.hint = hint
        setText(value)
        setSingleLine()
    }

    private fun label(id: Int) = TextView(activity).apply { setText(id) }
    private fun nullable(value: String): Any = value.takeIf(String::isNotEmpty) ?: JSONObject.NULL
    private fun JSONObject.string(key: String) = if (isNull(key)) "" else optString(key)
    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList()
        else List(length()) { getJSONObject(it) }
}
