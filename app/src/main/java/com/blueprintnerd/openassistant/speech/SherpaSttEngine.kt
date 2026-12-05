package com.blueprintnerd.openassistant.speech

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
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
    private var recognizer: OnlineRecognizer? = null

    @Volatile
    private var lastInitError: String? = null

    @Volatile
    private var stopRequested = false

    fun isModelReady(): Boolean = modelManager.isInstalled(ModelKind.ASR)

    @Synchronized
    private fun ensureRecognizer(): OnlineRecognizer? {
        recognizer?.let { return it }
        lastInitError = null
        if (!modelManager.isInstalled(ModelKind.ASR)) {
            lastInitError = "Download the Voice Pack in OpenAssistant first."
            return null
        }

        val dir = modelManager.getModelDir(ModelKind.ASR)
        // Prefer full-precision encoder for much higher accuracy on quiet/noisy speech
        val encoder = modelManager.findFile(dir, "encoder", ".onnx", preferInt8 = false)
        val decoder = modelManager.findFile(dir, "decoder", ".onnx", preferInt8 = false)
        val joiner = modelManager.findFile(dir, "joiner", ".onnx", preferInt8 = false)
        val tokens = File(dir, "tokens.txt").takeIf { it.exists() }
        if (encoder == null || decoder == null || joiner == null || tokens == null) {
            lastInitError = "Voice Pack files are incomplete. Try re-downloading in Settings."
            return null
        }

        val config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = encoder.absolutePath,
                    decoder = decoder.absolutePath,
                    joiner = joiner.absolutePath,
                ),
                tokens = tokens.absolutePath,
                numThreads = 2,
                debug = false,
                provider = "cpu",
                modelType = "",
            ),
            endpointConfig = EndpointConfig(
                rule1 = EndpointRule(mustContainNonSilence = false, minTrailingSilence = 4.5f, minUtteranceLength = 0f),
                rule2 = EndpointRule(mustContainNonSilence = true, minTrailingSilence = 1.6f, minUtteranceLength = 0f),
                rule3 = EndpointRule(mustContainNonSilence = false, minTrailingSilence = 0f, minUtteranceLength = 20f),
            ),
            enableEndpoint = true,
            decodingMethod = "greedy_search",
            maxActivePaths = 4,
        )

        return try {
            OnlineRecognizer(assetManager = null, config = config).also {
                recognizer = it
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to initialize Sherpa OnlineRecognizer", t)
            lastInitError = "Voice engine error: ${t.message ?: t::class.java.simpleName}"
            null
        }
    }

    fun requestStop() {
        stopRequested = true
    }

    @SuppressLint("MissingPermission")
    suspend fun listenOnce(
        maxDurationMs: Long = 14_000L,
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
        var stream: com.k2fsa.sherpa.onnx.OnlineStream? = null

        try {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val bufBytes = if (minBuf > 0) (minBuf * 2).coerceAtLeast(SAMPLE_RATE / 2) else SAMPLE_RATE

            // Use MIC first (normal hardware gain + AGC); fall back to VOICE_RECOGNITION
            audioRecord = createAudioRecord(MediaRecorder.AudioSource.MIC, bufBytes)
                ?: createAudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, bufBytes)

            val activeRec = audioRecord
            if (activeRec == null || activeRec.state != AudioRecord.STATE_INITIALIZED) {
                withContext(Dispatchers.Main) {
                    callbacks.onError("Could not access microphone. Check mic permission.")
                }
                return@withContext
            }

            // Enable hardware Automatic Gain Control & Noise Suppression when available
            val sessionId = activeRec.audioSessionId
            if (AutomaticGainControl.isAvailable()) {
                agc = runCatching { AutomaticGainControl.create(sessionId)?.apply { enabled = true } }.getOrNull()
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = runCatching { NoiseSuppressor.create(sessionId)?.apply { enabled = true } }.getOrNull()
            }

            stream = rec.createStream()
            val activeStream = stream
            val buffer = ShortArray(1600) // 100ms chunks
            val startMs = System.currentTimeMillis()
            var lastPartial = ""
            var smoothGain = 2.0f

            activeRec.startRecording()
            while (currentCoroutineContext().isActive && !stopRequested) {
                if (System.currentTimeMillis() - startMs > maxDurationMs) break

                val read = activeRec.read(buffer, 0, buffer.size)
                if (read <= 0) {
                    delay(20)
                    continue
                }

                // Compute raw RMS and adapt software gain gently for quiet microphones
                var rawSumSq = 0.0
                for (i in 0 until read) {
                    val v = buffer[i] / 32768.0
                    rawSumSq += v * v
                }
                val rawRms = sqrt(rawSumSq / read).toFloat()
                if (rawRms > 0.004f) {
                    val desired = (0.14f / rawRms).coerceIn(1.0f, 6.0f)
                    smoothGain = smoothGain * 0.85f + desired * 0.15f
                }

                val floats = FloatArray(read) { i ->
                    ((buffer[i] / 32768.0f) * smoothGain).coerceIn(-1.0f, 1.0f)
                }
                val amp = (rawRms * smoothGain * 3.5f).coerceIn(0f, 1f)
                withContext(Dispatchers.Main) { callbacks.onAmplitude(amp) }

                activeStream.acceptWaveform(floats, SAMPLE_RATE)
                while (rec.isReady(activeStream)) {
                    rec.decode(activeStream)
                }

                val text = rec.getResult(activeStream).text.trim()
                if (text.isNotEmpty() && text != lastPartial) {
                    lastPartial = text
                    withContext(Dispatchers.Main) { callbacks.onPartialResult(text) }
                }

                if (rec.isEndpoint(activeStream)) {
                    break
                }
            }

            // Feed 0.5s of tail silence so Zipformer flushes the final words cleanly
            activeStream.acceptWaveform(FloatArray(SAMPLE_RATE / 2), SAMPLE_RATE)
            activeStream.inputFinished()
            while (rec.isReady(activeStream)) {
                rec.decode(activeStream)
            }
            val finalText = rec.getResult(activeStream).text.trim().ifEmpty { lastPartial }
            withContext(Dispatchers.Main) {
                callbacks.onAmplitude(0f)
                callbacks.onFinalResult(finalText)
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
            stream?.let { runCatching { it.release() } }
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
