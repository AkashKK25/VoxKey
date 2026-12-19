package com.parakeet.voicekeyboard.model

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Safe, selective .tar.bz2 extraction.
 *
 * Archives from the Sherpa-ONNX release contain one top-level folder. Only the files accepted by
 * the caller are written, flat, into the destination folder (so fp32 duplicates, test wavs and
 * docs never touch the disk). Paths are normalised ("./x" -> "x") and anything that tries to
 * escape the destination is rejected.
 */
object TarBz2Extractor {

    class Result(
        /** Name of the archive's top-level folder. */
        val topDir: String,
        /** Extracted file name -> size in bytes. */
        val files: Map<String, Long>,
    )

    /**
     * @param accept decides, from the top-level folder and the file name, whether to extract it.
     *   Called before any bytes of that file are read, so it may throw to reject the archive.
     * @param onProgress total bytes written so far and the current file name.
     */
    fun extract(
        rawInput: InputStream,
        destDir: File,
        cancel: CancelToken,
        accept: (topDir: String, fileName: String) -> Boolean,
        onProgress: (bytesWritten: Long, fileName: String) -> Unit = { _, _ -> },
    ): Result {
        destDir.mkdirs()
        val destCanonical = destDir.canonicalFile
        val extracted = LinkedHashMap<String, Long>()
        var topDir: String? = null

        BufferedInputStream(rawInput, 64 * 1024).use { buffered ->
            BZip2CompressorInputStream(buffered, true).use { bz2 ->
                TarArchiveInputStream(bz2).use { tar ->
                    val buffer = ByteArray(64 * 1024)
                    var totalWritten = 0L
                    while (true) {
                        cancel.throwIfCancelled()
                        val entry = tar.nextEntry ?: break

                        val parts = normalise(entry.name)
                        if (parts.isEmpty()) continue // "./" root entry
                        val top = parts[0]
                        if (topDir == null) topDir = top
                        else if (topDir != top) {
                            throw InvalidDownloadException("Unexpected archive layout (more than one top-level folder)")
                        }
                        if (!entry.isFile) continue // directories, links: not needed
                        if (parts.size != 2) continue // we only keep files directly inside the folder
                        val fileName = parts[1]
                        if (!accept(top, fileName)) continue

                        val outFile = File(destCanonical, fileName)
                        if (outFile.canonicalFile.parentFile != destCanonical) {
                            throw SecurityException("Invalid archive entry: ${entry.name}")
                        }

                        var written = 0L
                        FileOutputStream(outFile).use { out ->
                            while (true) {
                                cancel.throwIfCancelled()
                                val read = tar.read(buffer)
                                if (read < 0) break
                                out.write(buffer, 0, read)
                                written += read
                                totalWritten += read
                                onProgress(totalWritten, fileName)
                            }
                            out.fd.sync()
                        }
                        if (written != entry.size) {
                            throw IOException("Archive is truncated ($fileName: $written of ${entry.size} bytes)")
                        }
                        extracted[fileName] = written
                    }
                }
            }
        }

        val top = topDir ?: throw InvalidDownloadException("The archive is empty")
        return Result(top, extracted)
    }

    /** "./a/b" -> ["a","b"]. Rejects absolute paths and "..". */
    internal fun normalise(name: String): List<String> {
        val unified = name.replace('\\', '/')
        if (unified.startsWith("/")) throw SecurityException("Absolute path in archive: $name")
        val parts = ArrayList<String>()
        for (p in unified.split('/')) {
            when (p) {
                "", "." -> Unit
                ".." -> throw SecurityException("Invalid archive entry: $name")
                else -> parts.add(p)
            }
        }
        return parts
    }
}
