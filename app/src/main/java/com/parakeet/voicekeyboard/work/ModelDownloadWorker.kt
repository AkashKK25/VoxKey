package com.parakeet.voicekeyboard.work

import android.content.Context
import android.os.SystemClock
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.parakeet.voicekeyboard.model.CancelToken
import com.parakeet.voicekeyboard.model.HttpStatusException
import com.parakeet.voicekeyboard.model.InstallCancelledException
import com.parakeet.voicekeyboard.model.InsufficientSpaceException
import com.parakeet.voicekeyboard.model.InvalidDownloadException
import com.parakeet.voicekeyboard.model.ModelInstaller
import com.parakeet.voicekeyboard.model.ModelManager
import com.parakeet.voicekeyboard.model.ParakeetModelSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Downloads and installs one speech model in the background. Survives the app being closed,
 * resumes a partial download, and shows a notification with a Cancel button.
 */
class ModelDownloadWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = sessionLock.withLock { runInstall() }

    private suspend fun runInstall(): Result {
        val spec = ParakeetModelSpec.entries.firstOrNull { it.id == inputData.getString(KEY_MODEL_ID) }
            ?: return Result.failure()
        val manager = ModelManager(applicationContext)
        if (manager.isModelInstalled(spec)) return Result.success()
        manager.setLastError(spec, null)

        val notifier = DownloadNotifications(applicationContext)
        // Not allowed to show the foreground notification (for example when the app was in the
        // background when the work started)? The download still runs, just without it.
        try {
            setForeground(notifier.foregroundInfo(id, spec, ModelInstaller.Phase.PREPARING, 0, -1))
        } catch (_: Throwable) {
        }

        val installer = ModelInstaller(manager.store)
        val token = CancelToken()
        var lastProgressAt = 0L
        var lastNotifyAt = 0L
        var lastPhase: ModelInstaller.Phase? = null
        val listener = ModelInstaller.Listener { phase, done, total ->
            val now = SystemClock.elapsedRealtime()
            val phaseChanged = phase != lastPhase
            if (phaseChanged || now - lastProgressAt >= PROGRESS_INTERVAL_MS) {
                lastProgressAt = now
                setProgressAsync(
                    workDataOf(KEY_PHASE to phase.ordinal, KEY_DONE to done, KEY_TOTAL to total),
                )
            }
            if (phaseChanged || now - lastNotifyAt >= NOTIFY_INTERVAL_MS) {
                lastNotifyAt = now
                try {
                    setForegroundAsync(notifier.foregroundInfo(id, spec, phase, done, total))
                } catch (_: Throwable) {
                }
            }
            lastPhase = phase
        }

        return try {
            coroutineScope {
                // Cancelling the work must close the socket right away, not after a network timeout.
                val watcher = launch {
                    try {
                        awaitCancellation()
                    } finally {
                        token.cancel()
                    }
                }
                try {
                    withContext(Dispatchers.IO) { installer.install(spec, token, listener) }
                } finally {
                    watcher.cancel()
                }
            }
            manager.setLastError(spec, null)
            // First model on the phone: use it, otherwise the keyboard would still say "not installed".
            if (!manager.isModelInstalled(manager.getSelectedModel())) manager.setSelectedModel(spec)
            notifier.showDone(spec)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: InstallCancelledException) {
            Result.failure()
        } catch (t: Throwable) {
            if (t is IOException && runAttemptCount < MAX_ATTEMPTS - 1) {
                Result.retry()
            } else {
                val message = describe(t)
                manager.setLastError(spec, message)
                notifier.showFailed(spec, message)
                Result.failure(workDataOf(KEY_ERROR to message))
            }
        }
    }

    private fun describe(t: Throwable): String = when (t) {
        is InsufficientSpaceException -> t.message ?: "Not enough free storage."
        is InvalidDownloadException -> t.message ?: "The downloaded file is not valid."
        is HttpStatusException ->
            if (t.code == 404) "The model file was not found on the server (HTTP 404)." else t.message ?: "Server error."
        is IOException -> "Connection problem: ${t.message ?: t.javaClass.simpleName}"
        else -> t.message ?: t.javaClass.simpleName
    }

    companion object {
        const val UNIQUE_NAME = "model-install"
        const val TAG_PREFIX = "model:"

        const val KEY_MODEL_ID = "model_id"
        const val KEY_PHASE = "phase"
        const val KEY_DONE = "done"
        const val KEY_TOTAL = "total"
        const val KEY_ERROR = "error"

        private const val PROGRESS_INTERVAL_MS = 500L
        private const val NOTIFY_INTERVAL_MS = 1000L
        private const val MAX_ATTEMPTS = 3

        // One install at a time in this process, so a cancelled worker that is still unwinding
        // can never overlap with the next one that uses the same partial file.
        private val sessionLock = Mutex()

        fun enqueue(context: Context, spec: ParakeetModelSpec, wifiOnly: Boolean) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
                .setInputData(Data.Builder().putString(KEY_MODEL_ID, spec.id).build())
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 20, TimeUnit.SECONDS)
                .addTag(TAG_PREFIX + spec.id)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.KEEP, request)
        }

        /** Stops the running download. The partial file is kept, so it can be resumed. */
        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_NAME)
        }
    }
}
