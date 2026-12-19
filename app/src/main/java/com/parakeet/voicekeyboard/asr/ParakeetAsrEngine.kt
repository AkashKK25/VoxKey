package com.parakeet.voicekeyboard.asr

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.parakeet.voicekeyboard.audio.AudioSegmenter
import com.parakeet.voicekeyboard.model.ModelKind
import com.parakeet.voicekeyboard.model.ParakeetModelSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

class ParakeetAsrEngine {

    private val mutex = Mutex()

    @Volatile
    private var recognizer: OfflineRecognizer? = null

    @Volatile
    private var loadedModelId: String? = null

    @Volatile
    private var loadedSpec: ParakeetModelSpec? = null

    val isReady: Boolean
        get() = recognizer != null

    fun isReadyFor(modelId: String): Boolean =
        recognizer != null && loadedModelId == modelId

    suspend fun ensureLoaded(
        spec: ParakeetModelSpec,
        modelDir: File,
        numThreads: Int = 2,
    ) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (recognizer != null && loadedModelId == spec.id) {
                return@withLock
            }
            recognizer?.release()
            recognizer = null
            loadedModelId = null
            loadedSpec = null

            val modelConfig = buildModelConfig(spec, modelDir, numThreads)

            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(
                    sampleRate = 16000,
                    featureDim = 80,
                ),
                modelConfig = modelConfig,
                decodingMethod = "greedy_search",
            )

            recognizer = OfflineRecognizer(
                assetManager = null,
                config = config,
            )
            loadedModelId = spec.id
            loadedSpec = spec
        }
    }

    /**
     * The first two branches are unchanged from earlier versions (Parakeet CTC and transducer);
     * Whisper and Moonshine are new and mirror the settings used when each model was tested.
     */
    private fun buildModelConfig(spec: ParakeetModelSpec, modelDir: File, numThreads: Int): OfflineModelConfig {
        fun path(name: String) = File(modelDir, name).absolutePath
        return when (spec.kind) {
            ModelKind.NEMO_TRANSDUCER -> OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = path("encoder.int8.onnx"),
                    decoder = path("decoder.int8.onnx"),
                    joiner = path("joiner.int8.onnx"),
                ),
                tokens = path("tokens.txt"),
                modelType = "nemo_transducer",
                numThreads = numThreads,
                provider = "cpu",
            )
            ModelKind.NEMO_CTC -> OfflineModelConfig(
                nemo = OfflineNemoEncDecCtcModelConfig(
                    model = path("model.int8.onnx"),
                ),
                tokens = path("tokens.txt"),
                numThreads = numThreads,
                provider = "cpu",
            )
            ModelKind.WHISPER -> {
                val prefix = requireNotNull(spec.whisperPrefix)
                OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(
                        encoder = path("$prefix-encoder.int8.onnx"),
                        decoder = path("$prefix-decoder.int8.onnx"),
                        language = "en",
                        task = "transcribe",
                        tailPaddings = -1,
                    ),
                    tokens = path("$prefix-tokens.txt"),
                    modelType = "whisper",
                    numThreads = numThreads,
                    provider = "cpu",
                )
            }
            ModelKind.MOONSHINE_V2 -> OfflineModelConfig(
                moonshine = OfflineMoonshineModelConfig(
                    encoder = path("encoder_model.ort"),
                    mergedDecoder = path("decoder_model_merged.ort"),
                ),
                tokens = path("tokens.txt"),
                numThreads = numThreads,
                provider = "cpu",
            )
        }
    }

    suspend fun transcribe(
        samples: FloatArray,
        sampleRate: Int = 16000,
    ): String = withContext(Dispatchers.Default) {
        mutex.withLock {
            val rec = recognizer ?: return@withLock ""
            if (samples.isEmpty()) return@withLock ""

            val maxSeconds = loadedSpec?.maxSegmentSeconds
            if (maxSeconds == null) {
                // Parakeet models: the whole recording in one go, exactly as before.
                return@withLock decode(rec, samples, sampleRate)
            }

            // Whisper and Moonshine only handle short audio well: split long recordings at pauses.
            val parts = AudioSegmenter.split(samples, sampleRate, maxSeconds)
            val texts = ArrayList<String>(parts.size)
            for (part in parts) {
                if (part.length < sampleRate / 4) continue
                val piece = if (part.start == 0 && part.end == samples.size) {
                    samples
                } else {
                    samples.copyOfRange(part.start, part.end)
                }
                val t = decode(rec, piece, sampleRate)
                if (t.isNotBlank()) texts.add(t)
            }
            return@withLock texts.joinToString(" ")
        }
    }

    private fun decode(rec: OfflineRecognizer, samples: FloatArray, sampleRate: Int): String {
        val stream = rec.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate)
            rec.decode(stream)
            return rec.getResult(stream).text.trim()
        } finally {
            stream.release()
        }
    }

    suspend fun release() = withContext(Dispatchers.IO) {
        mutex.withLock {
            recognizer?.release()
            recognizer = null
            loadedModelId = null
            loadedSpec = null
        }
    }
}
