package com.ailamp.app

import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal class ConnectionDiagnostics(
    private val activity: AppCompatActivity,
    private val scope: CoroutineScope,
    view: View,
    private val status: TextView,
    private val results: LinearLayout,
) {
    private data class Row(val profile: JSONObject, val result: TextView, val button: Button)

    private val checkAll = view.findViewById<Button>(R.id.diagnostics_check_all)
    private val rows = mutableListOf<Row>()

    fun open() {
        checkAll.isVisible = true
        checkAll.isEnabled = false
        status.setText(R.string.diag_reading)
        scope.launch {
            val profiles = AgentVpn.manage(activity, "list").optJSONArray("profiles")
            if (profiles == null || profiles.length() == 0) {
                status.setText(if (profiles == null) R.string.remote_unavailable else R.string.remote_empty)
                return@launch
            }
            for (index in 0 until profiles.length()) {
                addRow(profiles.getJSONObject(index))
            }
            status.text = ""
            checkAll.isEnabled = true
            checkAll.setOnClickListener { check(rows) }
        }
    }

    private fun addRow(profile: JSONObject) {
        val content = activity.layoutInflater.inflate(R.layout.diagnostic_service, results, false) as LinearLayout
        content.findViewById<TextView>(R.id.diagnostic_service_name).text = profile.getString("name")
        val type = when (profile.getString("kind")) {
            "ssh" -> "SSH"
            "http" -> "HTTP"
            "smb" -> "SMB"
            "vpn" -> "VPN"
            "mail" -> activity.getString(R.string.remote_mail)
            else -> profile.getString("kind")
        }
        content.findViewById<TextView>(R.id.diagnostic_service_url).text =
            listOf(type, profile.optString("group")).filter(String::isNotBlank).joinToString(" · ")
        val button = Button(content.context).apply { setText(R.string.diag_check_connection) }
        val row = Row(profile, content.findViewById(R.id.diagnostic_service_result), button)
        row.result.setText(R.string.diag_connection_not_checked)
        row.result.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        content.addView(button, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
        results.addView(content)
        rows.add(row)
        button.setOnClickListener { check(listOf(row)) }
    }

    private fun check(targets: List<Row>) {
        checkAll.isEnabled = false
        rows.forEach { it.button.isEnabled = false }
        status.setText(R.string.diag_checking)
        targets.forEach {
            it.result.setText(R.string.remote_working)
            it.result.setTextColor(ContextCompat.getColor(activity, R.color.shell_accent))
        }
        scope.launch {
            val permits = Semaphore(4)
            coroutineScope {
                for (row in targets) launch {
                    val response = permits.withPermit { probe(row.profile) }
                    showResult(row.result, response)
                }
            }
            status.setText(R.string.diag_done)
            checkAll.isEnabled = true
            rows.forEach { it.button.isEnabled = true }
        }
    }

    private suspend fun probe(profile: JSONObject): JSONObject = try {
        if (profile.getString("kind") == "vpn") {
            JSONObject().put("status", withContext(Dispatchers.IO) { checkVpnCertificate(profile) })
        } else {
            AgentVpn.manage(activity, "test_saved", JSONObject().put("id", profile.getString("id")))
        }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        JSONObject().put("status", "connection")
    }

    private fun checkVpnCertificate(profile: JSONObject): String {
        if (!AgentVpn.isConfigured(profile)) return "invalid"
        val settings = profile.getJSONObject("settings")
        val host = settings.getString("host")
        val port = settings.getString("port").toInt()
        val actual = VpnServerCertificate.fingerprint(host, port)
        val saved = settings.optString("certificate_pin")
        return when {
            saved.isBlank() -> "fingerprint"
            !saved.equals(actual, ignoreCase = true) -> "vpn_certificate_changed"
            else -> "vpn_certificate_ok"
        }
    }

    private fun showResult(label: TextView, response: JSONObject) {
        val code = response.optString("status")
        val message = when (code) {
            "ok" -> R.string.remote_success
            "http" -> R.string.diag_test_rejected
            "fingerprint" -> R.string.remote_trust_needed
            "host_mismatch" -> R.string.remote_host_mismatch
            "auth" -> R.string.remote_auth_failed
            "key" -> R.string.remote_key_failed
            "https_required" -> R.string.remote_https_required
            "credentials_required" -> R.string.remote_credentials_required
            "connection" -> R.string.remote_connection_failed
            "invalid" -> R.string.remote_invalid
            "smb_share" -> R.string.remote_smb_share_failed
            "mail_imap_ok" -> R.string.remote_mail_imap_ok
            "mail_both_ok" -> R.string.diag_mail_both_ok
            "mail_imap_denied" -> R.string.remote_mail_imap_denied
            "mail_imap_failed" -> R.string.remote_mail_imap_failed
            "mail_smtp_failed" -> R.string.remote_mail_smtp_failed
            "mail_tls_failed" -> R.string.remote_mail_tls_failed
            "mail_vault_failed" -> R.string.remote_mail_vault_failed
            "mail_test_failed" -> R.string.remote_mail_test_failed
            "vpn_certificate_changed" -> R.string.remote_vpn_changed_title
            "vpn_certificate_ok" -> R.string.diag_vpn_certificate_ok
            else -> R.string.remote_unavailable
        }
        val detail = activity.getString(message)
        label.text = if (response.has("http"))
            activity.getString(R.string.diag_http_result, detail, response.optInt("http")) else detail
        val color = when (code) {
            "ok", "mail_imap_ok", "mail_both_ok" -> R.color.diagnostic_success
            "fingerprint", "mail_smtp_failed", "vpn_certificate_ok" -> R.color.diagnostic_partial
            else -> R.color.diagnostic_failure
        }
        label.setTextColor(ContextCompat.getColor(activity, color))
    }
}
