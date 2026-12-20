package com.ailamp.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** Sections of the existing agent config that are carried in every bundle. */
internal object PortableAgentSettings {
    private const val SECTION = "android_preferences"

    fun readConfig(context: Context, directory: File = AgentProfileFiles.configDirectory(context)): JSONObject = runCatching {
        JSONObject(File(directory, "alamp_config.json").readText())
    }.getOrDefault(JSONObject())

    fun readDeviceConfig(context: Context): JSONObject = runCatching {
        JSONObject(File(context.filesDir, "nanobot/alamp_config.json").readText())
    }.getOrDefault(JSONObject())

    fun read(context: Context, directory: File = AgentProfileFiles.configDirectory(context)): JSONObject =
        readConfig(context, directory).optJSONObject(SECTION) ?: JSONObject()

    @Synchronized
    fun update(
        context: Context, directory: File = AgentProfileFiles.configDirectory(context), change: (JSONObject) -> Unit,
    ): Boolean = runCatching {
        val file = File(directory, "alamp_config.json")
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
