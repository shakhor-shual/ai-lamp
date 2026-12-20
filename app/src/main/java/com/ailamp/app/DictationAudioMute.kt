package com.ailamp.app

import android.content.Context
import android.media.AudioManager
import android.util.Log
import java.io.File

/** Keeps ownership of only the streams muted by the current dictation. */
internal class DictationAudioMute(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    // Keep recovery markers outside backups, on the device whose audio was changed.
    private val recoveryDir = context.noBackupFilesDir

    fun mute() {
        val manager = audio ?: return
        if (manager.isVolumeFixed) return
        for (stream in streams) {
            val marker = marker(stream)
            try {
                if (manager.isStreamMute(stream) || !marker.createNewFile()) continue
                manager.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
                if (!manager.isStreamMute(stream)) marker.delete()
            } catch (error: Exception) {
                Log.w("AILampVoice", "Could not mute dictation stream $stream", error)
            }
        }
    }

    fun restore() {
        val manager = audio ?: return
        for (stream in streams) {
            val marker = marker(stream)
            if (!marker.exists()) continue
            try {
                if (manager.isStreamMute(stream)) manager.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
                if (!manager.isStreamMute(stream)) marker.delete()
            } catch (error: RuntimeException) {
                Log.w("AILampVoice", "Could not restore dictation stream $stream", error)
            }
        }
    }

    private fun marker(stream: Int) = File(recoveryDir, "dictation-muted-stream-$stream")

    private companion object {
        // Google recognition cues can use notification audio, as on the Lenovo tablet.
        val streams = listOf(AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_MUSIC, AudioManager.STREAM_SYSTEM)
    }
}
