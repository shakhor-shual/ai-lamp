package com.ailamp.app

import android.content.Context
import org.json.JSONObject
import java.io.File

internal object AgentProfileFiles {
    private val idPattern = Regex("AMI-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

    fun configDirectory(context: Context): File {
        val directory = File(context.filesDir, "agent-profiles")
        val active = File(directory, "active")
        if (!active.exists()) return File(context.filesDir, "nanobot")
        val id = active.readText().trim()
        require(id.matches(idPattern))
        return File(directory, "$id/nanobot")
    }

    fun configDirectory(context: Context, profileId: String): File {
        require(profileId.matches(idPattern))
        val directory = File(context.filesDir, "agent-profiles")
        val initial = File(directory, "initial.json")
        return if (initial.isFile && JSONObject(initial.readText()).optString("id") == profileId) {
            File(context.filesDir, "nanobot")
        } else {
            File(directory, "$profileId/nanobot")
        }
    }
}
