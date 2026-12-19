package com.parakeet.voicekeyboard.model

import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Download + unpack + verify + atomically install a model. No Android dependencies, so it is
 * unit-testable on a plain JVM. Safe to call again after any failure: it resumes the download and
 * always rebuilds the unpacked copy from scratch.
 */
class ModelInstaller(
    private val store: ModelStore,
    private val downloader: ModelDownloader = ModelDownloader(),
    /** Where to fetch a model from; only tests change this. */
    private val urlFor: (ParakeetModelSpec) -> String = { it.archiveUrl },
) {

    enum class Phase { PREPARING, DOWNLOADING, UNPACKING, FINISHING }

    fun interface Listener {
        /** [total] is -1 when unknown. For UNPACKING the total is an estimate. */
        fun onProgress(phase: Phase, done: Long, total: Long)
    }

    fun install(spec: ParakeetModelSpec, cancel: CancelToken, listener: Listener) {
        cancel.throwIfCancelled()
        listener.onProgress(Phase.PREPARING, 0, 0)

        val staging = store.stagingDir(spec)
        val part = store.partFile(spec)
        staging.deleteRecursively()

        try {
            // 1. Do we have room for download + unpacked copy at the same time?
            val partial = store.partialBytes(spec)
            store.requireSpace(maxOf(spec.downloadBytes - partial, 0L) + spec.installedBytes)

            // 2. Download (resumes from the .part file).
            try {
                downloader.download(
                    url = urlFor(spec),
                    partFile = part,
                    cancel = cancel,
                    onTotalKnown = { total ->
                        if (total < spec.downloadBytes / 2 || total > spec.downloadBytes * 3) {
                            throw InvalidDownloadException(
                                "The server sent an unexpected file (${total / 1024} KB). " +
                                    "Check your connection or try again later.",
                            )
                        }
                        val have = store.partialBytes(spec)
                        store.requireSpace(maxOf(total - have, 0L) + spec.installedBytes)
                    },
                    onProgress = { done, total -> listener.onProgress(Phase.DOWNLOADING, done, total) },
                )
            } catch (e: InvalidDownloadException) {
                store.clearTemporary(spec)
                throw e
            }
            cancel.throwIfCancelled()

            // 3. Unpack only the files the engine needs into a private staging folder.
            store.requireSpace(spec.installedBytes)
            listener.onProgress(Phase.UNPACKING, 0, spec.installedBytes)
            val names = spec.requiredFiles.toSet()
            val result = try {
                part.inputStream().use { input ->
                    TarBz2Extractor.extract(
                        rawInput = input,
                        destDir = staging,
                        cancel = cancel,
                        accept = { top, name ->
                            if (top != spec.folderName) {
                                throw InvalidDownloadException("Unexpected archive folder \"$top\"")
                            }
                            name in names
                        },
                        onProgress = { written, _ ->
                            listener.onProgress(Phase.UNPACKING, written, spec.installedBytes)
                        },
                    )
                }
            } catch (e: InvalidDownloadException) {
                store.clearTemporary(spec)
                throw e
            } catch (e: SecurityException) {
                store.clearTemporary(spec)
                throw InvalidDownloadException("The archive contains invalid file paths.")
            } catch (e: IOException) {
                if (isOutOfSpace(e)) throw InsufficientSpaceException(spec.installedBytes, store.freeBytes())
                // A damaged or truncated archive: throw it away so the next try starts clean.
                store.clearTemporary(spec)
                throw InvalidDownloadException("The downloaded file was damaged. Please try again.")
            }

            // 4. Verify and install.
            verify(spec, result, onBad = { store.clearTemporary(spec) })
            listener.onProgress(Phase.FINISHING, 0, 0)
            store.writeMarker(staging, spec, result.files)
            store.commitStaging(staging, spec)
            part.delete()
            File(part.path + ".meta").delete()
        } finally {
            staging.deleteRecursively()
        }
    }

    /**
     * Unpacks a model archive the user picked from storage. The archive must contain one of the
     * catalog models (recognised by its folder name). Returns the model that was installed.
     */
    fun importArchive(input: InputStream, cancel: CancelToken, listener: Listener): ParakeetModelSpec {
        cancel.throwIfCancelled()
        listener.onProgress(Phase.PREPARING, 0, 0)
        val staging = store.importStagingDir()
        staging.deleteRecursively()
        var matched: ParakeetModelSpec? = null
        try {
            val result = try {
                TarBz2Extractor.extract(
                    rawInput = input,
                    destDir = staging,
                    cancel = cancel,
                    accept = { top, name ->
                        val spec = matched ?: (
                            ParakeetModelSpec.fromFolderName(top)
                                ?: throw InvalidDownloadException(
                                    "This archive is not one of the supported models (folder \"$top\").",
                                )
                            ).also { matched = it }
                        name in spec.requiredFiles
                    },
                    onProgress = { written, _ -> listener.onProgress(Phase.UNPACKING, written, -1) },
                )
            } catch (e: SecurityException) {
                throw InvalidDownloadException("The archive contains invalid file paths.")
            } catch (e: IOException) {
                if (isOutOfSpace(e)) throw InsufficientSpaceException(0, store.freeBytes())
                throw InvalidDownloadException("This file is not a complete .tar.bz2 archive.")
            }
            val spec = matched ?: throw InvalidDownloadException(
                "This archive is not one of the supported models.",
            )
            verify(spec, result, onBad = {})
            listener.onProgress(Phase.FINISHING, 0, 0)
            store.writeMarker(staging, spec, result.files)
            store.commitStaging(staging, spec)
            return spec
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun verify(spec: ParakeetModelSpec, result: TarBz2Extractor.Result, onBad: () -> Unit) {
        for (f in spec.files) {
            val got = result.files[f.name]
            if (got == null || got < f.minBytes) {
                onBad()
                throw InvalidDownloadException("The archive is missing ${f.name} or it is incomplete.")
            }
        }
    }

    private fun isOutOfSpace(e: IOException): Boolean {
        val msg = (e.message ?: "") + " " + (e.cause?.message ?: "")
        return msg.contains("ENOSPC", ignoreCase = true) || msg.contains("No space left", ignoreCase = true)
    }
}
