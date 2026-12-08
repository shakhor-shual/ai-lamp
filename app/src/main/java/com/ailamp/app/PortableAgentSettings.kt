package com.ailamp.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** Sections of the existing agent config that are carried in every bundle. */
internal object PortableAgentSettings {
    private const val SECTION = "android_preferences"

    private fun config(context: Context) = File(context.filesDir, "nanobot/alamp_config.json")

    fun readConfig(context: Context): JSONObject = runCatching {
        JSONObject(config(context).readText())
    }.getOrDefault(JSONObject())

    fun read(context: Context): JSONObject = readConfig(context).optJSONObject(SECTION) ?: JSONObject()

    @Synchronized
    fun update(context: Context, change: (JSONObject) -> Unit): Boolean = runCatching {
        val file = config(context)
        val original = file.readText()
        val document = JSONObject(original)
        val settings = document.optJSONObject(SECTION) ?: JSONObject()
        val before = settings.toString()
        change(settings)
        if (settings.toString() != before) {
            document.put(SECTION, settings)
            val temporary = File.createTempFile(".alamp-settings-", ".json", file.parentFile)
            try {
                temporary.writeText(document.toString(2) + "\n")
                if (file.readText() != original || !temporary.renameTo(file)) {
                    throw IOException("Agent configuration changed during save")
                }
            } finally {
                temporary.delete()
            }
        }
        true
    }.getOrDefault(false)
}
