package com.ailamp.app

import android.content.Context
import com.chaquo.python.Python
import org.json.JSONObject
import java.security.MessageDigest

internal object UserFamily {
    fun read(context: Context): JSONObject = exchange(context, null)

    fun request(context: Context, nonce: String): JSONObject {
        val family = read(context)
        return JSONObject().put("nonce", nonce).put("family", family)
            .put("proof", LanAgentTransfer.signPairResponse(challenge(family, nonce, "request")))
    }

    fun accept(context: Context, peer: LanAgentTransfer.Peer, nonce: String, response: JSONObject) {
        val family = response.getJSONObject("family")
        LanAgentTransfer.verifyPairResponse(peer, challenge(family, nonce, "reply"), response)
        exchange(context, family.toString())
    }

    private fun challenge(family: JSONObject, nonce: String, purpose: String): String {
        val id = family.getString("user_uuid")
        val created = family.getLong("user_created_at")
        val text = "ailamp-family-$purpose-v1:$nonce:$id:$created"
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .take(24).joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun exchange(context: Context, family: String?): JSONObject {
        AgentBackgroundService.initializePython(context.applicationContext as AiLampApplication)
        return JSONObject(Python.getInstance().getModule("user_family")
            .callAttr("exchange", context.filesDir.absolutePath, family).toString())
    }
}
