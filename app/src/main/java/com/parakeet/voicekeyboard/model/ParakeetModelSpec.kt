package com.parakeet.voicekeyboard.model

/** Which Sherpa-ONNX config branch a model uses. */
enum class ModelKind { NEMO_CTC, NEMO_TRANSDUCER, WHISPER, MOONSHINE_V2 }

/** One file that must exist (and be plausibly complete) for a model to count as installed. */
data class ModelFile(val name: String, val approxBytes: Long) {
    /** Lower bound used only for models installed by older versions (no completion marker). */
    val minBytes: Long get() = approxBytes / 2
}

/**
 * Catalog of local speech models. Every model is downloaded as a single .tar.bz2 from the
 * Sherpa-ONNX "asr-models" release and runs fully on-device.
 *
 * The [id] and [folderName] of the first three entries are unchanged from earlier versions, so
 * existing installs and the saved model choice keep working.
 */
enum class ParakeetModelSpec(
    val id: String,
    val displayName: String,
    val tagline: String,
    val languages: String,
    val folderName: String,
    val kind: ModelKind,
    val files: List<ModelFile>,
    /** Approximate .tar.bz2 size; the real size comes from the server while downloading. */
    val downloadBytes: Long,
    val ramMb: Int,
    /**
     * Longest piece of audio the model can decode reliably, in seconds. Recordings longer than
     * this are split at the quietest moment near the limit. null = decode the whole recording.
     */
    val maxSegmentSeconds: Int?,
) {
    PARAKEET_CTC_110M(
        id = "parakeet-tdt-ctc-110m-int8",
        displayName = "Parakeet 110M",
        tagline = "Fast and light. Punctuation and capitals.",
        languages = "English",
        folderName = "sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8",
        kind = ModelKind.NEMO_CTC,
        files = listOf(
            ModelFile("model.int8.onnx", 131_652_171L),
            ModelFile("tokens.txt", 9_953L),
        ),
        downloadBytes = 99_500_000L,
        ramMb = 300,
        maxSegmentSeconds = null,
    ),
    PARAKEET_TDT_V2(
        id = "parakeet-tdt-0.6b-v2-int8",
        displayName = "Parakeet 0.6B v2",
        tagline = "Most accurate English. Punctuation and capitals.",
        languages = "English",
        folderName = "sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8",
        kind = ModelKind.NEMO_TRANSDUCER,
        files = listOf(
            ModelFile("encoder.int8.onnx", 652_282_309L),
            ModelFile("decoder.int8.onnx", 7_257_753L),
            ModelFile("joiner.int8.onnx", 1_739_080L),
            ModelFile("tokens.txt", 9_384L),
        ),
        downloadBytes = 460_100_000L,
        ramMb = 1000,
        maxSegmentSeconds = null,
    ),
    PARAKEET_TDT_V3(
        id = "parakeet-tdt-0.6b-v3-int8",
        displayName = "Parakeet 0.6B v3",
        tagline = "25 European languages. Punctuation and capitals.",
        languages = "25 languages",
        folderName = "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8",
        kind = ModelKind.NEMO_TRANSDUCER,
        files = listOf(
            ModelFile("encoder.int8.onnx", 653_000_000L),
            ModelFile("decoder.int8.onnx", 11_800_000L),
            ModelFile("joiner.int8.onnx", 6_400_000L),
            ModelFile("tokens.txt", 90_000L),
        ),
        downloadBytes = 465_600_000L,
        ramMb = 1000,
        maxSegmentSeconds = null,
    ),
    PARAKEET_UNIFIED_EN(
        id = "parakeet-unified-en-0.6b-int8",
        displayName = "Parakeet Unified 0.6B",
        tagline = "Newer Parakeet. Often leaves off the final period; v2 punctuates more reliably.",
        languages = "English",
        folderName = "sherpa-onnx-nemo-parakeet-unified-en-0.6b-int8-non-streaming",
        kind = ModelKind.NEMO_TRANSDUCER,
        files = listOf(
            ModelFile("encoder.int8.onnx", 654_040_552L),
            ModelFile("decoder.int8.onnx", 7_257_753L),
            ModelFile("joiner.int8.onnx", 1_735_860L),
            ModelFile("tokens.txt", 8_952L),
        ),
        downloadBytes = 478_100_000L,
        ramMb = 1000,
        maxSegmentSeconds = null,
    ),
    MOONSHINE_TINY_EN(
        id = "moonshine-v2-tiny-en",
        displayName = "Moonshine Tiny",
        tagline = "Tiny and very fast. Punctuation and capitals.",
        languages = "English",
        folderName = "sherpa-onnx-moonshine-tiny-en-quantized-2026-02-27",
        kind = ModelKind.MOONSHINE_V2,
        files = listOf(
            ModelFile("encoder_model.ort", 13_281_600L),
            ModelFile("decoder_model_merged.ort", 30_412_256L),
            ModelFile("tokens.txt", 549_350L),
        ),
        downloadBytes = 28_500_000L,
        ramMb = 200,
        maxSegmentSeconds = 30,
    ),
    MOONSHINE_BASE_EN(
        id = "moonshine-v2-base-en",
        displayName = "Moonshine Base",
        tagline = "Small and fast, a step up in accuracy. Punctuation and capitals.",
        languages = "English",
        folderName = "sherpa-onnx-moonshine-base-en-quantized-2026-02-27",
        kind = ModelKind.MOONSHINE_V2,
        files = listOf(
            ModelFile("encoder_model.ort", 31_326_816L),
            ModelFile("decoder_model_merged.ort", 109_424_400L),
            ModelFile("tokens.txt", 549_350L),
        ),
        downloadBytes = 106_100_000L,
        ramMb = 400,
        maxSegmentSeconds = 30,
    ),
    WHISPER_TINY_EN(
        id = "whisper-tiny-en",
        displayName = "Whisper Tiny",
        tagline = "Light OpenAI Whisper. Punctuation and capitals.",
        languages = "English",
        folderName = "sherpa-onnx-whisper-tiny.en",
        kind = ModelKind.WHISPER,
        files = listOf(
            ModelFile("tiny.en-encoder.int8.onnx", 12_937_772L),
            ModelFile("tiny.en-decoder.int8.onnx", 89_853_865L),
            ModelFile("tiny.en-tokens.txt", 835_554L),
        ),
        downloadBytes = 112_600_000L,
        ramMb = 350,
        maxSegmentSeconds = 28,
    ),
    WHISPER_BASE_EN(
        id = "whisper-base-en",
        displayName = "Whisper Base",
        tagline = "OpenAI Whisper, balanced. Punctuation and capitals.",
        languages = "English",
        folderName = "sherpa-onnx-whisper-base.en",
        kind = ModelKind.WHISPER,
        files = listOf(
            ModelFile("base.en-encoder.int8.onnx", 29_120_534L),
            ModelFile("base.en-decoder.int8.onnx", 130_669_978L),
            ModelFile("base.en-tokens.txt", 835_554L),
        ),
        downloadBytes = 198_900_000L,
        ramMb = 530,
        maxSegmentSeconds = 28,
    ),
    WHISPER_SMALL_EN(
        id = "whisper-small-en",
        displayName = "Whisper Small",
        tagline = "Best Whisper accuracy here, but slow on most phones. Punctuation and capitals.",
        languages = "English",
        folderName = "sherpa-onnx-whisper-small.en",
        kind = ModelKind.WHISPER,
        files = listOf(
            ModelFile("small.en-encoder.int8.onnx", 112_442_483L),
            ModelFile("small.en-decoder.int8.onnx", 262_223_042L),
            ModelFile("small.en-tokens.txt", 835_554L),
        ),
        downloadBytes = 606_200_000L,
        ramMb = 1100,
        maxSegmentSeconds = 28,
    );

    val archiveUrl: String get() = "$ARCHIVE_BASE_URL$folderName.tar.bz2"

    val requiredFiles: List<String> get() = files.map { it.name }

    /** Approximate size on disk once unpacked (only the files above are kept). */
    val installedBytes: Long get() = files.sumOf { it.approxBytes }

    /** For the Whisper prefix files, e.g. "tiny.en". */
    val whisperPrefix: String?
        get() = if (kind == ModelKind.WHISPER) files.first().name.substringBefore("-encoder") else null

    companion object {
        const val ARCHIVE_BASE_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"

        fun fromId(id: String?): ParakeetModelSpec =
            entries.firstOrNull { it.id == id } ?: PARAKEET_CTC_110M

        fun fromFolderName(name: String): ParakeetModelSpec? =
            entries.firstOrNull { it.folderName == name }
    }
}
