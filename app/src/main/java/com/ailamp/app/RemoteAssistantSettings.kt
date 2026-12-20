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
) {
    fun create() {
        val name = field(activity.getString(R.string.profile_name))
        form(activity.getString(R.string.agent_profile_create), listOf(name)) {
            val value = name.text.toString().trim()
            if (value.isEmpty() || value.length > 120) false
            else { remote.createAssistant(value); true }
        }
    }

    fun profile(user: Boolean, title: String) = remote.settings("personalization") { profile ->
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
        val controls = mutableListOf<View>(name, label(R.string.profile_gender), gender)
        if (!user) controls.add(language)
        form(title, controls, if (user) null else ({
            remote.settings("voice") { voice -> voice(voice) }
        })) {
            if (name.length() > 120 || (!user && language.length() > 120)) return@form false
            val changes = JSONObject()
                .put("${prefix}_name", nullable(name.text.toString().trim()))
                .put("${prefix}_gender", nullable(genders[gender.selectedItemPosition]))
            if (!user) changes.put("agent_language", nullable(language.text.toString().trim()))
            remote.settings("personalization", changes)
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
            remote.settings("voice", changes)
            true
        }
    }

    fun models(title: String) = remote.settings("models") { settings ->
        val kinds = listOf("chat", "embedding")
        val rows = kinds.flatMap { kind -> settings.optJSONArray(kind).objects().map { kind to it } }
        choose(title, rows.map { (kind, row) ->
            (if (row.optBoolean("active")) "✓  " else "") + "[$kind] ${row.string("id")} · ${row.string("model")}"
        }) { index ->
            val (kind, row) = rows[index]
            if (!row.optBoolean("active")) remote.settings("models", JSONObject().put("kind", kind).put("id", row.string("id")))
        }
    }

    fun permissions(title: String) = remote.settings("permissions") { settings ->
        val rows = settings.optJSONArray("profiles").objects()
        choose(title, rows.map { it.string("name").ifBlank { it.string("id") } }) { index ->
            val row = rows[index]
            val name = row.string("name")
            val kind = row.string("kind")
            val changes = JSONObject().put("id", row.string("id")).put("kind", kind)
            if (kind == "ssh") {
                val modes = listOf("none", "read_only", "full")
                choose(name, modes.map { if (it == row.string("access_mode")) "✓  $it" else it }) {
                    remote.settings("permissions", changes.put("access_mode", modes[it]))
                }
                return@choose
            }
            val labels = when (kind) {
                "mail" -> mapOf("mail_read" to R.string.remote_mail_read, "mail_send" to R.string.remote_mail_send,
                    "mail_delete" to R.string.remote_mail_delete)
                "smb" -> mapOf("smb_read" to R.string.remote_smb_allow_agent_read,
                    "smb_write" to R.string.remote_smb_allow_agent_write)
                "http" -> mapOf("http_request" to R.string.permission_http_access)
                else -> return@choose
            }
            val controls = labels.mapValues { (key, label) ->
                CheckBox(activity).apply { setText(label); isChecked = row.optBoolean(key) }
            }
            form(name, controls.values.toList()) {
                controls.forEach { (key, control) -> changes.put(key, control.isChecked) }
                remote.settings("permissions", changes)
                true
            }
        }
    }

    fun prompts(section: String, title: String) = remote.settings(section) { settings ->
        val list = settings.getJSONArray("files")
        val names = List(list.length()) { list.getString(it) }
        choose(title, names) { index ->
            val name = names[index]
            remote.settings(section, name = name) { file ->
                val input = field(name, file.getString("text")).apply {
                    isSingleLine = false
                    minLines = 6
                    gravity = android.view.Gravity.TOP
                }
                form(name, listOf(input)) {
                    remote.settings(section, JSONObject().put("revision", file.getString("revision"))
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
