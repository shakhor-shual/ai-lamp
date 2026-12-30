package com.ailamp.app

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.abs

/** Supplies a single PCM stream to a segmented recognizer. */
internal class DictationAudioSource {
    private val pipe = ParcelFileDescriptor.createPipe()
    val input: ParcelFileDescriptor = pipe[0]
    private val output = pipe[1]
    private var capture: Job? = null
    @Volatile private var lastAudioActivity = 0L
    @Volatile private var finishRequested = false

    fun hasRecentAudioActivity(now: Long): Boolean {
        val activity = lastAudioActivity
        return activity > 0 && now - activity <= AUDIO_ACTIVITY_WINDOW_MS
    }

    @SuppressLint("MissingPermission")
    fun start(scope: CoroutineScope, headset: Boolean, onFailure: () -> Unit) {
        capture = scope.launch(Dispatchers.IO) {
            var recorder: AudioRecord? = null
            try {
                val bufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_MASK, ENCODING)
                if (bufferSize <= 0) throw IOException("Unsupported dictation audio format")
                val source = if (headset) MediaRecorder.AudioSource.VOICE_COMMUNICATION
                    else MediaRecorder.AudioSource.VOICE_RECOGNITION
                val recording = AudioRecord(source, SAMPLE_RATE, CHANNEL_MASK, ENCODING, bufferSize)
                recorder = recording
                if (recording.state != AudioRecord.STATE_INITIALIZED) throw IOException("Microphone unavailable")
                val fd = output.fileDescriptor
                val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
                Os.fcntlInt(fd, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
                recording.startRecording()
                if (recording.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IOException("Microphone could not start")
                }
                val bytes = ByteArray(640)
                var noiseFloor = 30f
                var activeSamples = 0
                while (isActive) {
                    val draining = finishRequested
                    val count = recording.read(bytes, 0, bytes.size, AudioRecord.READ_NON_BLOCKING)
                    if (count < 0) throw IOException("Dictation microphone read failed: $count")
                    if (count == 0) {
                        if (draining) break
                        delay(10)
                        continue
                    }
                    var amplitude = 0
                    for (index in 0 until count - 1 step 2) {
                        val sample = (bytes[index + 1].toInt() shl 8) or (bytes[index].toInt() and 0xff)
                        amplitude += abs(sample)
                    }
                    val samples = count / 2
                    if (samples > 0) {
                        val level = amplitude.toFloat() / samples
                        // Sustained activity can delay closing the pipe, but only recognized text confirms speech.
                        if (level >= maxOf(90f, noiseFloor * 3f)) {
                            activeSamples += samples
                            if (activeSamples >= SAMPLE_RATE * 60 / 1_000) {
                                lastAudioActivity = SystemClock.elapsedRealtime()
                            }
                        } else {
                            activeSamples = 0
                        }
                        noiseFloor += (level - noiseFloor) * if (level < noiseFloor) 0.1f else 0.004f
                    }
                    var offset = 0
                    var waits = 0
                    while (offset < count && isActive) {
                        val written = try {
                            Os.write(fd, bytes, offset, count - offset)
                        } catch (error: ErrnoException) {
                            if (error.errno != OsConstants.EAGAIN) throw error
                            0
                        }
                        if (written == 0) {
                            if (++waits > 50) throw IOException("Recognizer did not read microphone audio")
                            delay(10)
                        } else {
                            offset += written
                            waits = 0
                        }
                    }
                    // Finish the in-flight write and forward audio still queued by the microphone.
                    if (draining && count < bytes.size) break
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                withContext(Dispatchers.Main) { onFailure() }
            } finally {
                recorder?.let { runCatching { it.release() } }
            }
        }.also { job ->
            job.invokeOnCompletion { runCatching { output.close() } }
        }
    }

    fun finish() {
        finishRequested = true
    }

    fun close(): Job? {
        capture?.cancel()
        runCatching { input.close() }
        if (capture == null) runCatching { output.close() }
        return capture
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val CHANNEL_MASK = AudioFormat.CHANNEL_IN_MONO
        private const val AUDIO_ACTIVITY_WINDOW_MS = 250L
    }
}
