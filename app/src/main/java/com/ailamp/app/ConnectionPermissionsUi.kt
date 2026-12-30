package com.ailamp.app

import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject

internal class ConnectionPermissionsUi(
    private val activity: AppCompatActivity,
    private val scope: CoroutineScope,
) {
    private var refreshJob: kotlinx.coroutines.Job? = null

    fun cancelRefresh() {
        refreshJob?.cancel()
        refreshJob = null
    }

    fun refresh(
        list: LinearLayout,
        request: (suspend (JSONObject?) -> JSONObject)? = null,
    ) {
        cancelRefresh()
        refreshJob = scope.launch {
            val profiles = try {
                (if (request == null) call("list") else request(null)).optJSONArray("profiles")
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
            list.removeAllViews()
            renderAgentPermissions(list, profiles, request)
        }
    }

    private fun getString(id: Int, vararg args: Any) = activity.getString(id, *args)
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
    private fun column() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(8), dp(16), dp(8))
    }
    private suspend fun call(operation: String, data: JSONObject = JSONObject()) =
        AgentVpn.manage(activity, operation, data)

    private fun renderAgentPermissions(
        list: LinearLayout, profiles: org.json.JSONArray?, request: (suspend (JSONObject?) -> JSONObject)?,
    ) {
        val categories = linkedMapOf("mail" to R.string.remote_mail, "ssh" to R.string.remote_ssh,
            "smb" to R.string.remote_smb_networks, "http" to R.string.remote_http_services)
        val rows = profiles?.let { values -> List(values.length(), values::getJSONObject) }.orEmpty()
        if (rows.none { it.optString("kind") in categories }) {
            list.addView(TextView(activity).apply {
                setText(if (profiles == null) R.string.remote_unavailable else R.string.remote_empty)
            })
            return
        }
        for ((type, label) in categories) {
            val matching = rows.filter { it.optString("kind") == type }
            if (matching.isEmpty()) continue
            list.addView(TextView(activity).apply {
                setText(label)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, dp(12), 0, dp(4))
            })
            for (row in matching) list.addView(Button(activity).apply {
                isAllCaps = false
                val name = listOf(row.optString("group"), row.optString("name"))
                    .filter(String::isNotBlank).joinToString(" / ")
                gravity = Gravity.CENTER
                text = profileCardText(name, row)
                setOnClickListener { editAgentPermissions(row, request) { refresh(list, request) } }
            })
        }
    }

    val binaryModes = linkedMapOf("none" to R.string.permission_deny, "allow" to R.string.permission_allow)
    val mailModes = linkedMapOf("none" to R.string.permission_deny,
        "confirm" to R.string.permission_confirm, "allow" to R.string.permission_allow)
    val sshModes = linkedMapOf("none" to R.string.permission_deny,
        "read_only" to R.string.permission_read_only, "full" to R.string.permission_allow)

    fun permissionControl(
        parent: LinearLayout, label: Int, choices: Map<String, Int>, saved: String, enabled: Boolean = true,
    ): () -> String {
        parent.addView(TextView(activity).apply { setText(label) })
        val options = choices.entries.toList()
        val state = TextView(activity)
        val slider = android.widget.SeekBar(activity).apply {
            max = options.lastIndex
            keyProgressIncrement = 1
            progress = if (enabled) options.indexOfFirst { it.key == saved }.coerceAtLeast(0) else 0
            isEnabled = enabled
            minimumHeight = dp(48)
            contentDescription = getString(label)
        }
        fun showState(position: Int) {
            state.setText(options[position].value)
            androidx.core.view.ViewCompat.setStateDescription(slider, state.text)
        }
        showState(slider.progress)
        slider.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(view: android.widget.SeekBar, progress: Int, fromUser: Boolean) {
                showState(progress)
            }
            override fun onStartTrackingTouch(view: android.widget.SeekBar) = Unit
            override fun onStopTrackingTouch(view: android.widget.SeekBar) = Unit
        })
        parent.addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(slider, LinearLayout.LayoutParams(0, -2, 1f))
            addView(state, LinearLayout.LayoutParams(0, -2, 1f))
        })
        return { options[slider.progress].key }
    }

    fun profileCardText(name: String, row: JSONObject): CharSequence {
        fun state(key: String) = if (row.optBoolean(key)) R.string.permission_allow else R.string.permission_deny
        val permissions = when (row.optString("kind")) {
            "mail" -> listOf(
                R.string.remote_mail_read to state("mail_read"),
                R.string.remote_mail_delete to (mailModes[row.optString("mail_delete")] ?: R.string.permission_deny),
                R.string.remote_mail_send to (mailModes[row.optString("mail_send")] ?: R.string.permission_deny),
            )
            "ssh" -> listOf(
                R.string.remote_ssh_access to (sshModes[row.optString("access_mode")] ?: R.string.permission_deny),
            )
            "smb" -> listOf(
                R.string.remote_smb_allow_agent_read to state("smb_read"),
                R.string.remote_smb_allow_agent_write to state("smb_write"),
            )
            "http" -> listOf(R.string.permission_http_access to state("http_request"))
            else -> return name
        }
        return android.text.SpannableStringBuilder(name).apply {
            setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            for ((label, mode) in permissions) {
                val line = getString(R.string.agent_permission_summary, getString(label), getString(mode))
                append("\n")
                val start = length
                append(line)
                setSpan(android.text.style.RelativeSizeSpan(0.86f), start, length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                val status = line.lastIndexOf('(')
                if (status >= 0) setSpan(android.text.style.StyleSpan(android.graphics.Typeface.ITALIC),
                    start + status, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }

    private fun editAgentPermissions(
        profile: JSONObject, request: (suspend (JSONObject?) -> JSONObject)?, refresh: () -> Unit,
    ) {
        val fields = column()
        val values = JSONObject().put("id", profile.getString("id")).put("kind", profile.getString("kind"))
        val collect = mutableListOf<() -> Unit>()
        fun binary(label: Int, key: String) {
            val value = permissionControl(fields, label, binaryModes, if (profile.optBoolean(key)) "allow" else "none")
            collect.add { values.put(key, value() == "allow") }
        }
        fun mode(label: Int, key: String, choices: Map<String, Int>, enabled: Boolean = true) {
            val value = permissionControl(fields, label, choices, profile.optString(key), enabled)
            if (enabled) collect.add { values.put(key, value()) }
        }
        when (profile.optString("kind")) {
            "mail" -> {
                binary(R.string.remote_mail_read, "mail_read")
                mode(R.string.remote_mail_delete, "mail_delete", mailModes)
                val smtp = profile.optBoolean("smtp_configured",
                    profile.optJSONObject("settings")?.optString("smtp_host").orEmpty().isNotBlank())
                mode(R.string.remote_mail_send, "mail_send", mailModes, enabled = smtp)
                if (!smtp) fields.addView(TextView(activity).apply { setText(R.string.remote_mail_action_note) })
            }
            "ssh" -> mode(R.string.remote_ssh_access, "access_mode", sshModes)
            "http" -> binary(R.string.permission_http_access, "http_request")
            "smb" -> {
                binary(R.string.remote_smb_allow_agent_read, "smb_read")
                binary(R.string.remote_smb_allow_agent_write, "smb_write")
            }
        }
        val dialog = AlertDialog.Builder(activity).setTitle(profile.getString("name"))
            .setView(ScrollView(activity).apply { addView(fields) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.remote_save, null).create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        save.setOnClickListener {
            collect.forEach { it() }
            save.isEnabled = false
            scope.launch {
                val result = try {
                    if (request == null) call("agent_permissions", values)
                    else request(values).put("status", "ok")
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (_: Exception) {
                    JSONObject()
                }
                if (!dialog.isShowing) return@launch
                if (result.optString("status") == "ok") {
                    dialog.dismiss()
                    refresh()
                } else {
                    save.isEnabled = true
                    val message = if (result.optString("status") == "unpinned") R.string.remote_exec_unpinned
                        else R.string.remote_unavailable
                    Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun showMailRequests(openSingle: Boolean = false) {
        scope.launch {
            val result = call("mail_pending")
            val entries = result.optJSONArray("requests")
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (entries == null || entries.length() == 0) {
                val message = if (entries == null) R.string.remote_mail_action_error else R.string.remote_mail_pending_empty
                AlertDialog.Builder(activity)
                    .setTitle(R.string.remote_mail_pending)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok, null).show()
                return@launch
            }
            val requests = List(entries.length(), entries::getJSONObject)
            if (openSingle && requests.size == 1) {
                reviewMailRequest(requests.single())
                return@launch
            }
            val labels = requests.map { request ->
                if (request.optString("action") == "send") {
                    getString(R.string.remote_mail_send_preview, request.optString("account"), request.optString("subject"))
                } else {
                    getString(R.string.remote_mail_trash_preview, request.optInt("count"), request.optString("account"))
                }
            }
            AlertDialog.Builder(activity)
                .setTitle(R.string.remote_mail_pending)
                .setItems(labels.toTypedArray()) { _, index -> reviewMailRequest(requests[index]) }
                .setNegativeButton(android.R.string.cancel, null).show()
        }
    }

    private fun reviewMailRequest(request: JSONObject) {
        val sending = request.optString("action") == "send"
        val content = column()
        fun line(label: Int, value: String) {
            content.addView(TextView(activity).apply {
                setText(label)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            content.addView(TextView(activity).apply {
                text = value
                setPadding(0, 0, 0, dp(8))
            })
        }
        fun arrayText(key: String) = request.optJSONArray(key)?.let { values ->
            List(values.length()) { values.optString(it) }.joinToString("\n")
        }.orEmpty()
        line(R.string.remote_mail_address, request.optString("account"))
        val excluded = linkedSetOf<String>()
        if (sending) {
            line(R.string.remote_mail_to, arrayText("to"))
            line(R.string.remote_mail_subject, request.optString("subject"))
            line(R.string.remote_mail_body, request.optString("body"))
            arrayText("attachments").takeIf(String::isNotEmpty)?.let {
                line(R.string.remote_mail_attachments, it)
            }
        } else {
            val count = request.optInt("count")
            val summary = TextView(activity).apply {
                text = getString(R.string.remote_mail_trash_preview, count, request.optString("account"))
            }
            content.addView(summary)
            line(R.string.remote_mail_folder, request.optString("folder"))
            request.optJSONObject("criteria")?.let { criteria ->
                for ((key, label) in listOf(
                    "sender" to R.string.remote_mail_from, "subject" to R.string.remote_mail_subject,
                    "since" to R.string.remote_mail_since, "before" to R.string.remote_mail_before,
                )) {
                    criteria.optString(key).takeIf(String::isNotEmpty)?.let { line(label, it) }
                }
                if (criteria.optBoolean("unread")) content.addView(TextView(activity).apply {
                    setText(R.string.remote_mail_unread)
                })
            }
            request.optJSONArray("sample")?.let { sample ->
                if (sample.length() > 0) content.addView(TextView(activity).apply { setText(R.string.remote_mail_sample) })
                for (index in 0 until sample.length()) {
                    val message = sample.getJSONObject(index)
                    content.addView(CheckBox(activity).apply {
                        text = "${message.optString("from")} \n${message.optString("subject")}"
                        isChecked = true
                        setOnCheckedChangeListener { _, checked ->
                            val uid = message.optString("uid")
                            if (checked) excluded.remove(uid) else excluded.add(uid)
                            summary.text = getString(R.string.remote_mail_trash_preview,
                                count - excluded.size, request.optString("account"))
                        }
                    })
                }
            }
        }
        fun respond(approve: Boolean) {
            scope.launch {
                val data = JSONObject().put("id", request.getString("id"))
                    .put("exclude", org.json.JSONArray(excluded.toList()))
                val result = call(if (approve) "mail_approve" else "mail_reject", data)
                if (activity.isFinishing || activity.isDestroyed) return@launch
                val resource = when (result.optString("status")) {
                    "done" -> R.string.remote_mail_action_done
                    "rejected" -> R.string.remote_mail_action_rejected
                    "partial" -> R.string.remote_mail_action_partial
                    "unknown" -> R.string.remote_mail_action_expired
                    else -> R.string.remote_mail_action_error
                }
                val dialog = AlertDialog.Builder(activity)
                    .setTitle(R.string.remote_mail_pending)
                    .setMessage(getString(resource))
                    .setPositiveButton(android.R.string.ok, null)
                    .create()
                dialog.show()
            }
        }
        AlertDialog.Builder(activity)
            .setTitle(if (sending) R.string.remote_mail_send else R.string.remote_mail_delete)
            .setView(ScrollView(activity).apply { addView(content) })
            .setNegativeButton(R.string.agent_approval_later, null)
            .setNeutralButton(R.string.remote_mail_reject) { _, _ -> respond(false) }
            .setPositiveButton(if (sending) R.string.remote_mail_send else R.string.remote_mail_delete) { _, _ ->
                respond(true)
            }.show()
    }

}
