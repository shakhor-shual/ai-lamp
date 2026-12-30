package com.ailamp.app

import android.view.View
import android.widget.TextView
import androidx.core.view.isVisible

internal class ChatSessionHeader(val view: View, onSwitch: () -> Unit, onClose: (() -> Unit)? = null) {
    private val current = view.findViewById<TextView>(R.id.chat_session_title)
    private val alternate = view.findViewById<TextView>(R.id.chat_session_switch)
    private val context = view.context
    private val mode = if (onClose == null) R.string.remote_chat_local else R.string.remote_chat_remote

    init {
        val icon = if (onClose == null) R.drawable.ic_chat_local_home else R.drawable.ic_remote_cloud
        current.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, icon, 0)
        alternate.setOnClickListener { onSwitch() }
        view.findViewById<View>(R.id.chat_session_close).apply {
            isVisible = onClose != null
            if (onClose != null) setOnClickListener { onClose() }
        }
    }

    fun render(name: String, otherName: String?, busy: Boolean) {
        current.text = name
        current.contentDescription = "$name, ${context.getString(mode)}"
        alternate.isVisible = otherName != null
        alternate.text = otherName
        alternate.isEnabled = !busy
        alternate.contentDescription = otherName?.let { context.getString(R.string.assistant_return_to_name, it) }
    }
}
