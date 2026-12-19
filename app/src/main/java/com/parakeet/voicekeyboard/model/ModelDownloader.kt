package com.parakeet.voicekeyboard.model

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Properties

/**
 * Resumable HTTP(S) file download using plain HttpURLConnection.
 *
 * - Resumes from the size of the existing .part file with a Range request (validated with
 *   If-Range when the server gave an ETag / Last-Modified earlier).
 * - If the server ignores Range or the file changed, it restarts from zero instead of
 *   appending to stale data.
 * - Retries connection problems, timeouts, 408/429 and 5xx with exponential backoff. Attempts
 *   that made progress do not count against the retry budget.
 * - Cancelling closes the socket right away.
 * - Never trusts the result: the final size must equal the announced size.
 */
class ModelDownloader(
    private val connectTimeoutMs: Int = 20_000,
    private val readTimeoutMs: Int = 30_000,
    private val maxFailuresInARow: Int = 6,
    private val backoffBaseMs: Long = 1_500L,
    private val backoffMaxMs: Long = 30_000L,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
) {

    /**
     * Downloads [url] into [partFile]. Returns the total size in bytes.
     *
     * @param onTotalKnown called once per connection when the total size is known, before any
     *   body bytes are read; may throw to abort (used for sanity and free-space checks).
     * @param onProgress called often with (bytes on disk, total or -1); the caller throttles.
     */
    fun download(
        url: String,
        partFile: File,
        cancel: CancelToken,
        onTotalKnown: (total: Long) -> Unit = {},
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): Long {
        partFile.parentFile?.mkdirs()
        val metaFile = File(partFile.path + ".meta")
        var failuresInARow = 0
        var reconnects = 0

        while (true) {
            cancel.throwIfCancelled()
            val offsetBefore = if (partFile.isFile) partFile.length() else 0L
            try {
                val total = attempt(url, partFile, metaFile, cancel, onTotalKnown, onProgress)
                metaFile.delete()
                return total
            } catch (e: InstallCancelledException) {
                throw e
            } catch (e: InvalidDownloadException) {
                throw e
            } catch (e: HttpStatusException) {
                throw e
            } catch (e: InsufficientSpaceException) {
                throw e
            } catch (e: RetryableHttpException) {
                if (cancel.isCancelled) throw InstallCancelledException()
                val progressed = partFile.length() > offsetBefore
                failuresInARow = if (progressed) 1 else failuresInARow + 1
                reconnects++
                if (failuresInARow > maxFailuresInARow || reconnects > MAX_RECONNECTS) {
                    throw IOException(e.message ?: "Download failed", e)
                }
                backoff(failuresInARow, cancel)
            } catch (e: IOException) {
                if (cancel.isCancelled) throw InstallCancelledException()
                val progressed = partFile.length() > offsetBefore
                failuresInARow = if (progressed) 1 else failuresInARow + 1
                reconnects++
                if (failuresInARow > maxFailuresInARow || reconnects > MAX_RECONNECTS) throw e
                backoff(failuresInARow, cancel)
            }
        }
    }

    private class RetryableHttpException(message: String) : IOException(message)

    private fun backoff(failures: Int, cancel: CancelToken) {
        val shift = (failures - 1).coerceIn(0, 10)
        val wait = (backoffBaseMs shl shift).coerceAtMost(backoffMaxMs)
        // Sleep in small slices so a cancel is noticed quickly.
        var left = wait
        while (left > 0) {
            cancel.throwIfCancelled()
            val slice = minOf(left, 200L)
            sleeper(slice)
            left -= slice
        }
    }

    private fun attempt(
        url: String,
        partFile: File,
        metaFile: File,
        cancel: CancelToken,
        onTotalKnown: (Long) -> Unit,
        onProgress: (Long, Long) -> Unit,
    ): Long {
        var offset = if (partFile.isFile) partFile.length() else 0L
        val saved = readMeta(metaFile)
        // Without a saved validator the existing bytes are still resumed (size-checked); a file
        // that changed meanwhile fails the bzip2 CRC check when unpacking.
        val validator = saved?.validator

        val conn = openFollowingRedirects(url, offset, if (offset > 0) validator else null, cancel)
        val closeListener = cancel.addListener { conn.disconnect() }
        try {
            val code = conn.responseCode
            when {
                code == 416 -> {
                    // Range not satisfiable: either the file is already complete or stale.
                    val total = parseContentRangeTotal(conn.getHeaderField("Content-Range"))
                    if (total != null && total == offset && offset > 0) {
                        onTotalKnown(total)
                        onProgress(offset, total)
                        return total
                    }
                    partFile.delete()
                    metaFile.delete()
                    throw RetryableHttpException("Stale partial download, restarting")
                }
                code == 408 || code == 429 || code in 500..599 ->
                    throw RetryableHttpException("The server answered HTTP $code")
                code !in 200..299 -> throw HttpStatusException(code, url)
            }

            val total: Long
            if (code == 206) {
                val range = parseContentRange(conn.getHeaderField("Content-Range"))
                    ?: throw IOException("Bad Content-Range from server")
                if (range.start != offset) throw IOException("Server resumed at the wrong position")
                total = range.total ?: -1L
            } else {
                // 200: full body. Start over, even if we had a partial file.
                if (offset > 0) {
                    partFile.delete()
                    offset = 0L
                }
                total = conn.contentLengthLong
            }

            if (total >= 0) {
                // Total size of the whole file (also when resuming).
                onTotalKnown(total)
            }
            writeMeta(metaFile, Meta(conn.getHeaderField("ETag") ?: conn.getHeaderField("Last-Modified"), total))

            val input: InputStream = conn.inputStream
            input.use { stream ->
                FileOutputStream(partFile, offset > 0).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var downloaded = offset
                    onProgress(downloaded, total)
                    while (true) {
                        if (cancel.isCancelled) throw InstallCancelledException()
                        val read = try {
                            stream.read(buffer)
                        } catch (e: IOException) {
                            if (cancel.isCancelled) throw InstallCancelledException()
                            throw e
                        }
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        downloaded += read
                        onProgress(downloaded, total)
                    }
                    out.fd.sync()
                }
            }

            val finalSize = partFile.length()
            if (total >= 0 && finalSize != total) {
                throw IOException("Connection closed early ($finalSize of $total bytes)")
            }
            if (total < 0 && finalSize == 0L) throw IOException("Empty response")
            return if (total >= 0) total else finalSize
        } finally {
            try {
                closeListener.close()
            } catch (_: Throwable) {
            }
            conn.disconnect()
        }
    }

    private fun openFollowingRedirects(
        startUrl: String,
        offset: Long,
        validator: String?,
        cancel: CancelToken,
    ): HttpURLConnection {
        var current = startUrl
        var redirects = 0
        while (true) {
            cancel.throwIfCancelled()
            val conn = URL(current).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.requestMethod = "GET"
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.setRequestProperty("User-Agent", "VoxKey")
            if (offset > 0) {
                conn.setRequestProperty("Range", "bytes=$offset-")
                if (validator != null) conn.setRequestProperty("If-Range", validator)
            }
            val registration = cancel.addListener { conn.disconnect() }
            val code = try {
                conn.responseCode
            } catch (e: IOException) {
                registration.close()
                conn.disconnect()
                throw e
            }
            registration.close()
            if (code in 300..399 && code != 304) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) throw IOException("Redirect $code without a Location")
                if (redirects >= MAX_REDIRECTS) throw IOException("Too many redirects")
                val next = URL(URL(current), location)
                if (!next.protocol.equals("https", ignoreCase = true) &&
                    !(next.protocol.equals("http", ignoreCase = true) && allowCleartext)
                ) {
                    throw InvalidDownloadException("Refusing a non-HTTPS redirect")
                }
                current = next.toString()
                redirects++
                continue
            }
            return conn
        }
    }

    /** Only the unit tests talk to a local http:// server. */
    internal var allowCleartext: Boolean = false

    private data class Meta(val validator: String?, val total: Long)

    private fun readMeta(file: File): Meta? {
        if (!file.isFile) return null
        return try {
            val p = Properties()
            file.inputStream().use { p.load(it) }
            Meta(p.getProperty("validator")?.takeIf { it.isNotEmpty() }, p.getProperty("total")?.toLongOrNull() ?: -1L)
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeMeta(file: File, meta: Meta) {
        try {
            val p = Properties()
            p.setProperty("validator", meta.validator ?: "")
            p.setProperty("total", meta.total.toString())
            file.outputStream().use { p.store(it, null) }
        } catch (_: Throwable) {
        }
    }

    private data class ContentRange(val start: Long, val end: Long, val total: Long?)

    private fun parseContentRange(header: String?): ContentRange? {
        if (header == null) return null
        // "bytes 100-999/1000" or "bytes 100-999/*"
        val m = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""").matchEntire(header.trim()) ?: return null
        return ContentRange(
            m.groupValues[1].toLong(),
            m.groupValues[2].toLong(),
            m.groupValues[3].toLongOrNull(),
        )
    }

    private fun parseContentRangeTotal(header: String?): Long? {
        if (header == null) return null
        // "bytes */1000"
        val m = Regex("""bytes\s+\*/(\d+)""").matchEntire(header.trim()) ?: return null
        return m.groupValues[1].toLongOrNull()
    }

    private companion object {
        const val MAX_REDIRECTS = 8
        const val MAX_RECONNECTS = 400
    }
}
