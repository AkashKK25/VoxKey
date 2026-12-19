package com.parakeet.voicekeyboard.model

import java.util.concurrent.CopyOnWriteArrayList

/** Thrown when an install is cancelled. Deliberately NOT an IOException so it is never retried. */
class InstallCancelledException : RuntimeException("Cancelled")

/** The server (or the downloaded data) is not what we expected. Retrying will not help. */
class InvalidDownloadException(message: String) : RuntimeException(message)

/** A non-retryable HTTP answer such as 404 or 403. */
class HttpStatusException(val code: Int, url: String) :
    RuntimeException("The server answered HTTP $code for $url")

/** Not enough free storage. Sizes are in bytes. */
class InsufficientSpaceException(val neededBytes: Long, val availableBytes: Long) :
    RuntimeException("Not enough free storage: need ${neededBytes / MB} MB, have ${availableBytes / MB} MB") {
    private companion object {
        const val MB = 1024L * 1024L
    }
}

/**
 * Thread-safe cancellation flag with listeners. A listener is used to close a blocked socket
 * so that cancelling takes effect immediately instead of after the next network timeout.
 */
class CancelToken {
    @Volatile
    var isCancelled: Boolean = false
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun cancel() {
        if (isCancelled) return
        isCancelled = true
        for (l in listeners) {
            try {
                l()
            } catch (_: Throwable) {
            }
        }
    }

    /** Runs [listener] on cancel (immediately if already cancelled). Close the result to unregister. */
    fun addListener(listener: () -> Unit): AutoCloseable {
        listeners.add(listener)
        if (isCancelled) {
            try {
                listener()
            } catch (_: Throwable) {
            }
        }
        return AutoCloseable { listeners.remove(listener) }
    }

    fun throwIfCancelled() {
        if (isCancelled) throw InstallCancelledException()
    }
}
