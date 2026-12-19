package com.parakeet.voicekeyboard.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.format.Formatter
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Observer
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.parakeet.voicekeyboard.ParakeetApplication
import com.parakeet.voicekeyboard.R
import com.parakeet.voicekeyboard.model.CancelToken
import com.parakeet.voicekeyboard.model.InsufficientSpaceException
import com.parakeet.voicekeyboard.model.ModelInstaller
import com.parakeet.voicekeyboard.model.ModelManager
import com.parakeet.voicekeyboard.model.ParakeetModelSpec
import com.parakeet.voicekeyboard.work.ModelDownloadWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

class MainActivity : AppCompatActivity() {

    private lateinit var manager: ModelManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private enum class Action { DOWNLOAD, RESUME, RETRY, USE, CANCEL, REMOVE }

    private class Card(
        val spec: ParakeetModelSpec,
        val root: MaterialCardView,
        val chip: TextView,
        val state: TextView,
        val progress: ProgressBar,
        val primary: MaterialButton,
        val secondary: MaterialButton,
    )

    private class Active(val spec: ParakeetModelSpec, val info: WorkInfo)

    private class SpeedTracker {
        private var lastDone = -1L
        private var lastTime = 0L
        private var ema = 0.0

        fun reset() {
            lastDone = -1L
            lastTime = 0L
            ema = 0.0
        }

        /** Bytes per second, smoothed. */
        fun update(done: Long, now: Long): Double {
            if (lastDone >= 0 && done >= lastDone && now > lastTime) {
                val instant = (done - lastDone) * 1000.0 / (now - lastTime)
                ema = if (ema == 0.0) instant else ema * 0.7 + instant * 0.3
            } else if (done < lastDone) {
                ema = 0.0
            }
            lastDone = done
            lastTime = now
            return ema
        }
    }

    private val cards = ArrayList<Card>()
    private var workInfos: List<WorkInfo> = emptyList()
    private var lastSignature = ""
    private var lastWorkId: String? = null
    private val speed = SpeedTracker()

    private var importJob: Job? = null
    private var importing = false
    private var pendingDownload: ParakeetModelSpec? = null

    private lateinit var cardCrashLog: MaterialCardView
    private lateinit var tvCrashLog: TextView
    private lateinit var tvPermissionStatus: TextView
    private lateinit var btnGrantPermission: MaterialButton
    private lateinit var tvStorage: TextView
    private lateinit var btnImportModel: MaterialButton
    private lateinit var progressImport: ProgressBar
    private lateinit var tvImportStatus: TextView
    private lateinit var tvImeStatus: TextView
    private lateinit var btnEnableIme: MaterialButton
    private lateinit var btnSelectIme: MaterialButton

    private val requestMicPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ASKED_MIC, true).apply()
        refreshPermissionUi()
    }

    private val requestNotifications = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        // Granted or not, the download goes ahead; the notification is only a convenience.
        pendingDownload?.let { startDownload(it) }
        pendingDownload = null
    }

    private val pickArchiveLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) importArchive(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        manager = ModelManager(applicationContext)

        val scroll = findViewById<View>(R.id.scrollRoot)
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime(),
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        cardCrashLog = findViewById(R.id.cardCrashLog)
        tvCrashLog = findViewById(R.id.tvCrashLog)
        tvPermissionStatus = findViewById(R.id.tvPermissionStatus)
        btnGrantPermission = findViewById(R.id.btnGrantPermission)
        tvStorage = findViewById(R.id.tvStorage)
        btnImportModel = findViewById(R.id.btnImportModel)
        progressImport = findViewById(R.id.progressImport)
        tvImportStatus = findViewById(R.id.tvImportStatus)
        tvImeStatus = findViewById(R.id.tvImeStatus)
        btnEnableIme = findViewById(R.id.btnEnableIme)
        btnSelectIme = findViewById(R.id.btnSelectIme)

        findViewById<MaterialButton>(R.id.btnClearCrashLog).setOnClickListener {
            File(filesDir, ParakeetApplication.CRASH_LOG_FILE).delete()
            File(filesDir, ParakeetApplication.EXIT_LOG_FILE).delete()
            cardCrashLog.visibility = View.GONE
        }

        btnGrantPermission.setOnClickListener {
            if (isMicPermanentlyDenied()) {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", packageName, null)
                    },
                )
            } else {
                requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        val wifi = findViewById<MaterialSwitch>(R.id.switchWifiOnly)
        wifi.isChecked = manager.wifiOnly
        wifi.setOnCheckedChangeListener { _, checked -> manager.wifiOnly = checked }

        val haptics = findViewById<MaterialSwitch>(R.id.switchHaptics)
        haptics.isChecked = manager.hapticsEnabled
        haptics.setOnCheckedChangeListener { view, checked ->
            manager.hapticsEnabled = checked
            if (checked) {
                @Suppress("DEPRECATION")
                view.performHapticFeedback(
                    HapticFeedbackConstants.KEYBOARD_TAP,
                    HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING,
                )
            }
        }

        btnImportModel.setOnClickListener { pickArchiveLauncher.launch(arrayOf("*/*")) }

        btnEnableIme.setOnClickListener {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }
        btnSelectIme.setOnClickListener {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showInputMethodPicker()
        }

        buildModelCards()

        WorkManager.getInstance(applicationContext)
            .getWorkInfosForUniqueWorkLiveData(ModelDownloadWorker.UNIQUE_NAME)
            .observe(this, Observer<List<WorkInfo>> { list -> onWorkChanged(list ?: emptyList()) })

        refreshAll()
    }

    override fun onResume() {
        super.onResume()
        refreshAll()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun refreshAll() {
        refreshCrashLogUi()
        refreshPermissionUi()
        refreshImeUi()
        renderAll()
    }

    // ---- model cards ------------------------------------------------------------------------------

    private fun buildModelCards() {
        val container = findViewById<LinearLayout>(R.id.llModels)
        val inflater = LayoutInflater.from(this)
        for (spec in ParakeetModelSpec.entries) {
            val root = inflater.inflate(R.layout.item_model, container, false) as MaterialCardView
            root.findViewById<TextView>(R.id.tvModelName).text = spec.displayName
            root.findViewById<TextView>(R.id.tvModelTagline).text = spec.tagline
            root.findViewById<TextView>(R.id.tvModelMeta).text = getString(
                R.string.model_meta,
                spec.languages,
                Formatter.formatShortFileSize(this, spec.ramMb * 1_000_000L),
            )
            val card = Card(
                spec = spec,
                root = root,
                chip = root.findViewById(R.id.tvActiveChip),
                state = root.findViewById(R.id.tvModelState),
                progress = root.findViewById(R.id.progressModel),
                primary = root.findViewById(R.id.btnModelPrimary),
                secondary = root.findViewById(R.id.btnModelSecondary),
            )
            card.primary.setOnClickListener { (card.primary.tag as? Action)?.let { onAction(spec, it) } }
            card.secondary.setOnClickListener { (card.secondary.tag as? Action)?.let { onAction(spec, it) } }
            container.addView(root)
            cards.add(card)
        }
    }

    private fun onAction(spec: ParakeetModelSpec, action: Action) {
        when (action) {
            Action.DOWNLOAD, Action.RESUME, Action.RETRY -> onDownloadClicked(spec)
            Action.USE -> {
                manager.setSelectedModel(spec)
                renderAll()
            }
            Action.CANCEL -> ModelDownloadWorker.cancel(applicationContext)
            Action.REMOVE -> confirmRemove(spec)
        }
    }

    private fun onDownloadClicked(spec: ParakeetModelSpec) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownload = spec
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startDownload(spec)
        }
    }

    private fun startDownload(spec: ParakeetModelSpec) {
        if (activeWork() != null || importing) return
        manager.setLastError(spec, null)
        // Tell the user right away if there is clearly not enough room.
        val store = manager.store
        val remaining = maxOf(spec.downloadBytes - store.partialBytes(spec), 0L) + spec.installedBytes
        try {
            store.requireSpace(remaining)
        } catch (e: InsufficientSpaceException) {
            manager.setLastError(spec, e.message)
            renderAll()
            return
        }
        ModelDownloadWorker.enqueue(applicationContext, spec, manager.wifiOnly)
        renderAll()
    }

    private fun confirmRemove(spec: ParakeetModelSpec) {
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.model_confirm_remove_title, spec.displayName))
            .setMessage(R.string.model_confirm_remove_message)
            .setPositiveButton(R.string.model_action_remove) { _, _ ->
                scope.launch {
                    withContext(Dispatchers.IO) { manager.deleteModel(spec) }
                    renderAll()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---- work state -------------------------------------------------------------------------------

    private fun activeWork(): Active? {
        for (info in workInfos) {
            if (info.state.isFinished) continue
            val id = info.tags.firstOrNull { it.startsWith(ModelDownloadWorker.TAG_PREFIX) }
                ?.removePrefix(ModelDownloadWorker.TAG_PREFIX)
            val spec = ParakeetModelSpec.entries.firstOrNull { it.id == id } ?: continue
            return Active(spec, info)
        }
        return null
    }

    private fun onWorkChanged(list: List<WorkInfo>) {
        workInfos = list
        val active = activeWork()
        val signature = if (active == null) {
            "none"
        } else {
            "${active.info.id}|${active.info.state}|${active.info.runAttemptCount}"
        }
        val workId = active?.info?.id?.toString()
        if (workId != lastWorkId) {
            lastWorkId = workId
            speed.reset()
        }
        if (signature != lastSignature) {
            lastSignature = signature
            renderAll()
        } else if (active != null) {
            // Only the progress numbers changed.
            cards.firstOrNull { it.spec == active.spec }?.let { renderCard(it, active, false) }
        }
    }

    // ---- rendering ----------------------------------------------------------------------------------

    private fun renderAll() {
        val active = activeWork()
        for (card in cards) renderCard(card, active, importing)
        renderStorage()
        btnImportModel.isEnabled = active == null && !importing
    }

    private fun renderCard(card: Card, active: Active?, importing: Boolean) {
        val spec = card.spec
        val store = manager.store
        val installed = store.isInstalled(spec)
        val selected = installed && manager.getSelectedModel() == spec
        val otherBusy = importing || (active != null && active.spec != spec)

        card.chip.visibility = if (selected) View.VISIBLE else View.GONE
        card.root.strokeColor = ContextCompat.getColor(
            this,
            if (selected) R.color.kb_accent else R.color.kb_divider,
        )
        card.state.setTextColor(ContextCompat.getColor(this, R.color.kb_text_primary))
        card.progress.visibility = View.GONE

        fun setButtons(primary: Action?, secondary: Action?, primaryEnabled: Boolean = true) {
            bindButton(card.primary, primary, primaryEnabled)
            bindButton(card.secondary, secondary, true)
        }

        val partial = store.partialBytes(spec)
        val error = manager.getLastError(spec)
        when {
            installed -> {
                card.state.text = getString(
                    R.string.model_state_installed,
                    Formatter.formatShortFileSize(this, store.installedBytes(spec)),
                )
                setButtons(if (selected) null else Action.USE, Action.REMOVE)
            }
            active != null && active.spec == spec -> {
                renderActive(card, active)
                setButtons(null, Action.CANCEL)
            }
            error != null -> {
                card.state.text = error
                card.state.setTextColor(ContextCompat.getColor(this, R.color.kb_error))
                setButtons(Action.RETRY, if (partial > 0) Action.REMOVE else null, !otherBusy)
            }
            partial > 0 -> {
                card.state.text = getString(
                    R.string.model_state_paused,
                    Formatter.formatShortFileSize(this, partial),
                    Formatter.formatShortFileSize(this, spec.downloadBytes),
                )
                setButtons(Action.RESUME, Action.REMOVE, !otherBusy)
            }
            else -> {
                card.state.text = getString(
                    R.string.model_state_not_installed,
                    Formatter.formatShortFileSize(this, spec.downloadBytes),
                )
                setButtons(Action.DOWNLOAD, null, !otherBusy)
            }
        }
        if (!installed && otherBusy && active != null && active.spec != spec) {
            card.state.text = getString(R.string.model_state_other_active) + " · " + card.state.text
        }
    }

    private fun bindButton(button: MaterialButton, action: Action?, enabled: Boolean) {
        button.tag = action
        if (action == null) {
            button.visibility = View.GONE
            return
        }
        button.visibility = View.VISIBLE
        button.isEnabled = enabled
        button.setText(
            when (action) {
                Action.DOWNLOAD -> R.string.model_action_download
                Action.RESUME -> R.string.model_action_resume
                Action.RETRY -> R.string.model_action_retry
                Action.USE -> R.string.model_action_use
                Action.CANCEL -> R.string.model_action_cancel
                Action.REMOVE -> R.string.model_action_remove
            },
        )
    }

    private fun renderActive(card: Card, active: Active) {
        val info = active.info
        card.progress.visibility = View.VISIBLE
        if (info.state != WorkInfo.State.RUNNING) {
            card.progress.isIndeterminate = true
            card.state.text = getString(
                when {
                    info.runAttemptCount > 0 -> R.string.model_state_retrying
                    manager.wifiOnly -> R.string.model_state_waiting_wifi
                    else -> R.string.model_state_waiting_network
                },
            )
            return
        }
        val phaseIndex = info.progress.getInt(ModelDownloadWorker.KEY_PHASE, -1)
        if (phaseIndex < 0) {
            card.progress.isIndeterminate = true
            card.state.setText(R.string.model_state_starting)
            return
        }
        val phase = ModelInstaller.Phase.entries.getOrElse(phaseIndex) { ModelInstaller.Phase.PREPARING }
        val done = info.progress.getLong(ModelDownloadWorker.KEY_DONE, 0L)
        val total = info.progress.getLong(ModelDownloadWorker.KEY_TOTAL, -1L)
        when (phase) {
            ModelInstaller.Phase.PREPARING -> {
                card.progress.isIndeterminate = true
                card.state.setText(R.string.model_state_starting)
            }
            ModelInstaller.Phase.DOWNLOADING -> {
                val perSecond = speed.update(done, SystemClock.elapsedRealtime())
                if (total > 0) {
                    card.progress.isIndeterminate = false
                    card.progress.progress = ((done * 1000L) / total).toInt().coerceIn(0, 1000)
                    card.state.text = if (perSecond > 1024) {
                        val left = ((total - done) / perSecond).toLong()
                        getString(
                            R.string.model_progress_speed,
                            Formatter.formatShortFileSize(this, done),
                            Formatter.formatShortFileSize(this, total),
                            Formatter.formatShortFileSize(this, perSecond.toLong()),
                            formatEta(left),
                        )
                    } else {
                        getString(
                            R.string.model_progress,
                            Formatter.formatShortFileSize(this, done),
                            Formatter.formatShortFileSize(this, total),
                        )
                    }
                } else {
                    card.progress.isIndeterminate = true
                    card.state.text = Formatter.formatShortFileSize(this, done)
                }
            }
            ModelInstaller.Phase.UNPACKING -> {
                if (total > 0) {
                    card.progress.isIndeterminate = false
                    card.progress.progress = ((done * 1000L) / total).toInt().coerceIn(0, 1000)
                } else {
                    card.progress.isIndeterminate = true
                }
                card.state.setText(R.string.model_state_unpacking)
            }
            ModelInstaller.Phase.FINISHING -> {
                card.progress.isIndeterminate = true
                card.state.setText(R.string.model_state_finishing)
            }
        }
    }

    private fun formatEta(seconds: Long): String =
        if (seconds >= 90) {
            getString(R.string.model_eta_minutes, ((seconds + 30) / 60).toInt())
        } else {
            getString(R.string.model_eta_seconds, seconds.coerceAtLeast(1).toInt())
        }

    private fun renderStorage() {
        val store = manager.store
        val used = ParakeetModelSpec.entries.sumOf { store.installedBytes(it) + store.partialBytes(it) }
        tvStorage.text = getString(
            R.string.storage_line,
            Formatter.formatShortFileSize(this, used),
            Formatter.formatShortFileSize(this, store.freeBytes()),
        )
    }

    // ---- import -----------------------------------------------------------------------------------

    private fun importArchive(uri: Uri) {
        if (importing || activeWork() != null) return
        importing = true
        setImportUi(working = true, message = getString(R.string.import_working), error = false)
        renderAll()
        importJob = scope.launch {
            val token = CancelToken()
            try {
                var lastUi = 0L
                val spec = coroutineScope {
                    val watcher = launch {
                        try {
                            awaitCancellation()
                        } finally {
                            token.cancel()
                        }
                    }
                    try {
                        withContext(Dispatchers.IO) {
                            val stream = contentResolver.openInputStream(uri)
                                ?: throw IOException("Could not open the selected file")
                            stream.use {
                                ModelInstaller(manager.store).importArchive(it, token) { phase, done, _ ->
                                    val now = SystemClock.elapsedRealtime()
                                    if (phase == ModelInstaller.Phase.UNPACKING && now - lastUi > 300) {
                                        lastUi = now
                                        val text = getString(
                                            R.string.import_unpacking,
                                            Formatter.formatShortFileSize(this@MainActivity, done),
                                        )
                                        runOnUiThread { tvImportStatus.text = text }
                                    }
                                }
                            }
                        }
                    } finally {
                        watcher.cancel()
                    }
                }
                manager.setLastError(spec, null)
                if (!manager.isModelInstalled(manager.getSelectedModel())) manager.setSelectedModel(spec)
                setImportUi(false, getString(R.string.import_done, spec.displayName), error = false)
            } catch (e: CancellationException) {
                token.cancel()
                throw e
            } catch (t: Throwable) {
                setImportUi(
                    false,
                    getString(R.string.import_failed, t.message ?: t.javaClass.simpleName),
                    error = true,
                )
            } finally {
                importing = false
                if (!isDestroyed) renderAll()
            }
        }
    }

    private fun setImportUi(working: Boolean, message: String?, error: Boolean) {
        progressImport.visibility = if (working) View.VISIBLE else View.GONE
        tvImportStatus.visibility = if (message == null) View.GONE else View.VISIBLE
        tvImportStatus.text = message
        tvImportStatus.setTextColor(
            ContextCompat.getColor(this, if (error) R.color.kb_error else R.color.kb_text_secondary),
        )
        if (working) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // ---- permission, keyboard and crash report -------------------------------------------------

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun isMicPermanentlyDenied(): Boolean {
        if (hasMicPermission()) return false
        val asked = getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ASKED_MIC, false)
        return asked && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
    }

    private fun refreshPermissionUi() {
        if (hasMicPermission()) {
            tvPermissionStatus.setText(R.string.step_permission_granted)
            tvPermissionStatus.setTextColor(ContextCompat.getColor(this, R.color.kb_ready))
            btnGrantPermission.visibility = View.GONE
        } else {
            val denied = isMicPermanentlyDenied()
            tvPermissionStatus.setText(if (denied) R.string.perm_denied_forever else R.string.step_permission_missing)
            tvPermissionStatus.setTextColor(ContextCompat.getColor(this, R.color.kb_text_secondary))
            btnGrantPermission.setText(if (denied) R.string.perm_open_settings else R.string.btn_grant_permission)
            btnGrantPermission.visibility = View.VISIBLE
        }
    }

    private fun refreshImeUi() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        val enabled = try {
            imm.enabledInputMethodList.any { it.packageName == packageName }
        } catch (_: Throwable) {
            false
        }
        val current = try {
            Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
        } catch (_: Throwable) {
            null
        }
        val selected = current?.startsWith("$packageName/") == true
        tvImeStatus.setText(
            when {
                selected -> R.string.ime_status_active
                enabled -> R.string.ime_status_enabled
                else -> R.string.ime_status_off
            },
        )
        tvImeStatus.setTextColor(
            ContextCompat.getColor(this, if (selected) R.color.kb_ready else R.color.kb_text_secondary),
        )
        btnEnableIme.visibility = if (enabled) View.GONE else View.VISIBLE
        btnSelectIme.visibility = if (enabled && !selected) View.VISIBLE else View.GONE
    }

    private fun refreshCrashLogUi() {
        val parts = ArrayList<String>()
        try {
            val crash = File(filesDir, ParakeetApplication.CRASH_LOG_FILE)
            if (crash.isFile && crash.length() > 0) parts.add(crash.readText().take(2000))
            val exit = File(filesDir, ParakeetApplication.EXIT_LOG_FILE)
            if (exit.isFile && exit.length() > 0) parts.add(exit.readText().take(1000))
        } catch (_: Throwable) {
        }
        if (parts.isEmpty()) {
            cardCrashLog.visibility = View.GONE
        } else {
            tvCrashLog.text = parts.joinToString("\n\n")
            cardCrashLog.visibility = View.VISIBLE
        }
    }

    private companion object {
        const val PREFS = "parakeet_prefs"
        const val KEY_ASKED_MIC = "asked_mic"
    }
}
