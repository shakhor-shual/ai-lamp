package com.ailamp.app

import android.content.Context
import android.util.AttributeSet
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView
import org.json.JSONObject

class ChatWebView(context: Context, attrs: AttributeSet? = null) : WebView(context, attrs) {
    private val keyboardScript by lazy {
        context.assets.open("chat_keyboard.js").bufferedReader().use { it.readText() }
    }
    private val voiceFollowScript by lazy {
        context.assets.open("chat_voice_follow.js").bufferedReader().use { it.readText() }
    }
    private var voiceFollowChatId: String? = null
    private var voiceCatchUpChatId: String? = null
    private var keyboardHidden = false
    internal var keyboardOrigin: String? = null

    fun setKeyboardHidden(hidden: Boolean) {
        if (keyboardHidden == hidden) return
        keyboardHidden = hidden
        applyKeyboardSetting()
        if (hidden) {
            val inputMethods = context.getSystemService(InputMethodManager::class.java)
            windowToken?.let { inputMethods?.hideSoftInputFromWindow(it, 0) }
        }
    }

    fun followVoiceReply(chatId: String?) {
        if (voiceFollowChatId == chatId) return
        voiceFollowChatId = chatId
        if (chatId != null) {
            voiceCatchUpChatId = chatId.takeUnless { hasWindowFocus() }
        }
        applyVoiceFollow()
    }

    fun pauseVoiceFollow() {
        voiceFollowChatId?.let { voiceCatchUpChatId = it }
    }

    fun resumeVoiceFollow() {
        if (!hasWindowFocus()) return
        val chatId = voiceCatchUpChatId ?: return
        voiceCatchUpChatId = null
        runVoiceFollow(chatId, catchUp = voiceFollowChatId != chatId)
    }

    fun applyVoiceFollow() {
        runVoiceFollow(voiceFollowChatId)
    }

    private fun runVoiceFollow(chat: String?, catchUp: Boolean = false) {
        val origin = (context.applicationContext as AiLampApplication).gatewayPorts.webOrigin
        val chatId = chat?.let(JSONObject::quote) ?: "null"
        evaluateJavascript("$voiceFollowScript($chatId, ${JSONObject.quote(origin)}, $catchUp);", null)
    }

    fun applyKeyboardSetting() {
        val origin = keyboardOrigin ?: (context.applicationContext as AiLampApplication).gatewayPorts.webOrigin
        evaluateJavascript("$keyboardScript($keyboardHidden, ${JSONObject.quote(origin)});", null)
    }
}
