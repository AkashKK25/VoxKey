package com.parakeet.voicekeyboard.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

/**
 * 16 kHz mono microphone capture.
 *
 * Every recording is its own [Session] that owns its AudioRecord and its samples, so a quick
 * stop/start can never mix audio from two recordings, and the microphone is always released.
 */
class AudioRecorder {

    enum class StopReason { MAX_DURATION, MIC_ERROR }

    private class Session(val record: AudioRecord) {
        @Volatile
        var stopRequested = false
        val chunks = ArrayList<FloatArray>()
        lateinit var job: Job
    }

    @Volatile
    private var session: Session? = null

    /** True from a successful [start] until stop is requested or the recording ends by itself. */
    @Volatile
    var isRecording: Boolean = false
        private set

    /**
     * Starts capturing. Returns false (and leaves the microphone free) when the microphone cannot
     * be opened, for example because another app or a phone call is using it.
     *
     * @param onAutoStopped called (from a background thread) when the recording ended by itself;
     *   the caller should then call [stopAndCollect] to get what was captured.
     */
    @SuppressLint("MissingPermission")
    fun start(
        scope: CoroutineScope,
        onAmplitude: (Float) -> Unit,
        onAutoStopped: (StopReason) -> Unit,
    ): Boolean {
        if (session != null) {
            if (isRecording) return false
            // A recording that ended by itself and was never collected: drop it, do not block.
            cancel()
        }

        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufBytes == AudioRecord.ERROR || minBufBytes == AudioRecord.ERROR_BAD_VALUE) {
            return false
        }

        val bufferSize = maxOf(minBufBytes * 2, SAMPLE_RATE / 5 * 2)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
            )
        } catch (_: Exception) {
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }

        try {
            record.startRecording()
        } catch (_: Exception) {
            record.release()
            return false
        }
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            // Some devices do not throw when the microphone is busy; they just do not start.
            try {
                record.stop()
            } catch (_: Exception) {
            }
            record.release()
            return false
        }

        val s = Session(record)
        session = s
        isRecording = true

        s.job = scope.launch(Dispatchers.IO) {
            val shortBuf = ShortArray(CHUNK_SAMPLES)
            var totalSamples = 0
            var emptyReads = 0
            var reason: StopReason? = null
            try {
                while (isActive && !s.stopRequested) {
                    val read = record.read(shortBuf, 0, shortBuf.size)
                    if (s.stopRequested) break
                    if (read > 0) {
                        emptyReads = 0
                        val floats = FloatArray(read)
                        var sumSq = 0.0
                        for (i in 0 until read) {
                            val v = shortBuf[i] / 32768.0f
                            floats[i] = v
                            sumSq += v * v
                        }
                        s.chunks.add(floats)
                        totalSamples += read
                        val rms = sqrt(sumSq / read).toFloat().coerceIn(0f, 1f)
                        onAmplitude(rms)

                        if (totalSamples >= MAX_SAMPLES) {
                            reason = StopReason.MAX_DURATION
                            break
                        }
                    } else if (read < 0) {
                        // ERROR_DEAD_OBJECT, ERROR_INVALID_OPERATION, ...: the microphone is gone.
                        reason = StopReason.MIC_ERROR
                        break
                    } else {
                        // 0 samples: do not spin. Give up if it keeps happening.
                        emptyReads++
                        if (emptyReads > MAX_EMPTY_READS) {
                            reason = StopReason.MIC_ERROR
                            break
                        }
                        Thread.sleep(10)
                    }
                }
            } catch (_: InterruptedException) {
                // Cancelled while sleeping.
            } catch (_: Exception) {
                if (!s.stopRequested) reason = StopReason.MIC_ERROR
            } finally {
                releaseQuietly(record)
            }
            if (reason != null && !s.stopRequested) {
                isRecording = false
                try {
                    onAutoStopped(reason)
                } catch (_: Throwable) {
                }
            }
        }
        return true
    }

    /**
     * Stops the recording, waits for the capture loop to finish (so the last bit of speech is
     * included) and returns all samples. Returns an empty array if nothing was recording.
     */
    suspend fun stopAndCollect(): FloatArray {
        val s = session ?: return FloatArray(0)
        isRecording = false
        s.stopRequested = true
        // stop() makes a blocked read() return right away.
        try {
            s.record.stop()
        } catch (_: Exception) {
        }
        withContext(NonCancellable) { s.job.join() }
        if (session === s) session = null

        val totalSize = s.chunks.sumOf { it.size }
        val result = FloatArray(totalSize)
        var offset = 0
        for (chunk in s.chunks) {
            chunk.copyInto(result, offset)
            offset += chunk.size
        }
        return result
    }

    /** Stops and throws the audio away without waiting. Safe from any thread and from onDestroy. */
    fun cancel() {
        val s = session ?: return
        isRecording = false
        s.stopRequested = true
        try {
            s.record.stop()
        } catch (_: Exception) {
        }
        s.job.cancel()
        if (session === s) session = null
    }

    private fun releaseQuietly(record: AudioRecord) {
        try {
            if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
        } catch (_: Exception) {
        }
        try {
            record.release()
        } catch (_: Exception) {
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        private const val CHUNK_SAMPLES = 1600 // 100 ms at 16 kHz
        private const val MAX_SECONDS = 60
        private const val MAX_SAMPLES = SAMPLE_RATE * MAX_SECONDS
        private const val MAX_EMPTY_READS = 100
    }
}
