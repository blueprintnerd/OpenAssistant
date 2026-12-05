package com.blueprintnerd.openassistant.speech

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.sqrt

data class SttCallbacks(
    val onPartialResult: (String) -> Unit,
    val onAmplitude: (Float) -> Unit,
    val onFinalResult: (String) -> Unit,
    val onError: (String) -> Unit,
)

class SherpaSttEngine(
    private val modelManager: ModelManager,
) {
    @Volatile
    private var recognizer: OfflineRecognizer? = null

    @Volatile
    private var lastInitError: String? = null

    @Volatile
    private var stopRequested = false

    fun isModelReady(): Boolean = modelManager.isInstalled(ModelKind.ASR)

    @Synchronized
    private fun ensureRecognizer(): OfflineRecognizer? {
        recognizer?.let { return it }
        lastInitError = null
        if (!modelManager.isInstalled(ModelKind.ASR)) {
            lastInitError = "Download the Voice Pack in OpenAssistant first."
            return null
        }

        val dir = modelManager.getModelDir(ModelKind.ASR)
        val encoder = modelManager.findFileContaining(dir, "encoder", ".onnx", preferInt8 = true)
        val decoder = modelManager.findFileContaining(dir, "decoder", ".onnx", preferInt8 = true)
        val tokens = modelManager.findFileContaining(dir, "tokens", ".txt", preferInt8 = false)
        if (encoder == null || decoder == null || tokens == null) {
            lastInitError = "Voice Pack files are incomplete. Try re-downloading."
            return null
        }

        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = encoder.absolutePath,
                    decoder = decoder.absolutePath,
                    language = "en",
                    task = "transcribe",
                ),
                tokens = tokens.absolutePath,
                numThreads = 4,
                debug = false,
                provider = "cpu",
                modelType = "whisper",
            ),
            decodingMethod = "greedy_search",
        )

        return try {
            OfflineRecognizer(assetManager = null, config = config).also {
                recognizer = it
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to initialize Sherpa Whisper OfflineRecognizer", t)
            lastInitError = "Voice engine error: ${t.message ?: t::class.java.simpleName}"
            null
        }
    }

    fun requestStop() {
        stopRequested = true
    }

    @SuppressLint("MissingPermission")
    suspend fun listenOnce(
        maxDurationMs: Long = 12_000L,
        waitForMicReleaseMs: Long = 0L,
        callbacks: SttCallbacks,
    ) = withContext(Dispatchers.IO) {
        stopRequested = false
        if (waitForMicReleaseMs > 0L) {
            delay(waitForMicReleaseMs)
        }

        val rec = ensureRecognizer()
        if (rec == null) {
            val err = lastInitError ?: "Voice Pack is not downloaded yet."
            withContext(Dispatchers.Main) { callbacks.onError(err) }
            return@withContext
        }

        var audioRecord: AudioRecord? = null
        var agc: AutomaticGainControl? = null
        var ns: NoiseSuppressor? = null

        try {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val bufBytes = if (minBuf > 0) (minBuf * 2).coerceAtLeast(SAMPLE_RATE / 2) else SAMPLE_RATE

            audioRecord = createAudioRecord(MediaRecorder.AudioSource.MIC, bufBytes)
                ?: createAudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, bufBytes)

            val activeRec = audioRecord
            if (activeRec == null || activeRec.state != AudioRecord.STATE_INITIALIZED) {
                withContext(Dispatchers.Main) {
                    callbacks.onError("Could not access microphone. Check mic permission.")
                }
                return@withContext
            }

            val sessionId = activeRec.audioSessionId
            if (AutomaticGainControl.isAvailable()) {
                agc = runCatching { AutomaticGainControl.create(sessionId)?.apply { enabled = true } }.getOrNull()
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = runCatching { NoiseSuppressor.create(sessionId)?.apply { enabled = true } }.getOrNull()
            }

            // Record clean PCM chunks with a 400ms pre-roll buffer + adaptive silence endpointing
            val chunkSamples = 1600 // 100ms at 16kHz
            val buffer = ShortArray(chunkSamples)
            val preRoll = ArrayDeque<FloatArray>(5)
            val captured = mutableListOf<FloatArray>()

            val startMs = System.currentTimeMillis()
            var speechStarted = false
            var speechFrames = 0
            var silentMsAfterSpeech = 0L
            var noiseFloor = 0.012f
            var calibrationFrames = 0

            activeRec.startRecording()
            while (currentCoroutineContext().isActive && !stopRequested) {
                val elapsed = System.currentTimeMillis() - startMs
                if (elapsed > maxDurationMs) break
                if (!speechStarted && elapsed > 5_500L) break

                val read = activeRec.read(buffer, 0, buffer.size)
                if (read <= 0) {
                    delay(20)
                    continue
                }

                var sumSq = 0.0
                val floats = FloatArray(read) { i ->
                    val v = buffer[i] / 32768.0f
                    sumSq += v * v
                    v
                }
                val rms = sqrt(sumSq / read).toFloat()
                val amp = (rms * 6.0f).coerceIn(0f, 1f)
                withContext(Dispatchers.Main) { callbacks.onAmplitude(amp) }

                // Calibrate ambient room noise over initial 300ms
                if (calibrationFrames < 3) {
                    noiseFloor = if (calibrationFrames == 0) rms else (noiseFloor * 0.6f + rms * 0.4f)
                    calibrationFrames++
                    if (preRoll.size >= 4) preRoll.removeFirst()
                    preRoll.addLast(floats)
                    continue
                }

                val speechThreshold = maxOf(0.015f, noiseFloor * 2.4f)
                if (!speechStarted) {
                    if (rms > speechThreshold) {
                        speechFrames++
                        if (preRoll.size >= 4) preRoll.removeFirst()
                        preRoll.addLast(floats)
                        if (speechFrames >= 2) {
                            speechStarted = true
                            captured.addAll(preRoll)
                            preRoll.clear()
                        }
                    } else {
                        speechFrames = 0
                        noiseFloor = noiseFloor * 0.92f + rms * 0.08f
                        if (preRoll.size >= 4) preRoll.removeFirst()
                        preRoll.addLast(floats)
                    }
                } else {
                    captured.add(floats)
                    if (rms < speechThreshold * 0.85f) {
                        silentMsAfterSpeech += 100L
                        if (silentMsAfterSpeech >= 1_100L) {
                            break
                        }
                    } else {
                        silentMsAfterSpeech = 0L
                    }
                }
            }

            runCatching { activeRec.stop() }
            withContext(Dispatchers.Main) { callbacks.onAmplitude(0f) }

            if (captured.isEmpty()) {
                withContext(Dispatchers.Main) { callbacks.onFinalResult("") }
                return@withContext
            }

            // Concatenate utterance and peak-normalize cleanly (zero clipping!)
            val totalLen = captured.sumOf { it.size }
            val utterance = FloatArray(totalLen)
            var offset = 0
            var peak = 0f
            for (chunk in captured) {
                for (s in chunk) {
                    val a = abs(s)
                    if (a > peak) peak = a
                }
                chunk.copyInto(utterance, offset)
                offset += chunk.size
            }
            if (peak in 0.005f..0.45f) {
                val scale = (0.80f / peak).coerceAtMost(8.0f)
                for (i in utterance.indices) {
                    utterance[i] = (utterance[i] * scale).coerceIn(-1.0f, 1.0f)
                }
            }

            val stream = rec.createStream()
            val text = try {
                stream.acceptWaveform(utterance, SAMPLE_RATE)
                rec.decode(stream)
                cleanWhisperText(rec.getResult(stream).text)
            } finally {
                runCatching { stream.release() }
            }

            withContext(Dispatchers.Main) {
                callbacks.onFinalResult(text)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "STT capture failed", t)
            withContext(Dispatchers.Main) {
                callbacks.onAmplitude(0f)
                callbacks.onError(t.message ?: "Speech recognition error (${t::class.java.simpleName})")
            }
        } finally {
            agc?.let { runCatching { it.release() } }
            ns?.let { runCatching { it.release() } }
            audioRecord?.let {
                runCatching { it.stop() }
                runCatching { it.release() }
            }
        }
    }

    private fun cleanWhisperText(raw: String): String {
        val trimmed = raw
            .replace(Regex("""\[[^\]]*]"""), "")
            .replace(Regex("""\([^)]*\)"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
        return if (trimmed.equals("you", ignoreCase = true) || trimmed.equals("thank you.", ignoreCase = true)) {
            ""
        } else {
            trimmed
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(source: Int, bufferSize: Int): AudioRecord? = runCatching {
        val rec = AudioRecord(
            source,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferSize,
        )
        if (rec.state == AudioRecord.STATE_INITIALIZED) {
            rec
        } else {
            rec.release()
            null
        }
    }.getOrNull()

    @Synchronized
    fun release() {
        recognizer?.let { runCatching { it.release() } }
        recognizer = null
    }

    companion object {
        private const val TAG = "SherpaSttEngine"
        private const val SAMPLE_RATE = 16000
    }
}
