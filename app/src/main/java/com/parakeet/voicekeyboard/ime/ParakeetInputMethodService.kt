package com.parakeet.voicekeyboard.ime

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.parakeet.voicekeyboard.R
import com.parakeet.voicekeyboard.asr.ParakeetAsrEngine
import com.parakeet.voicekeyboard.audio.AudioRecorder
import com.parakeet.voicekeyboard.model.ModelManager
import com.parakeet.voicekeyboard.model.ParakeetModelSpec
import com.parakeet.voicekeyboard.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class ParakeetInputMethodService : InputMethodService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var modelManager: ModelManager
    private val asrEngine = ParakeetAsrEngine()
    private val audioRecorder = AudioRecorder()
    private val handler = Handler(Looper.getMainLooper())

    // Views of the voice keyboard
    private var voiceKeyboard: View? = null
    private var fallbackKeyboard: FallbackKeyboardView? = null
    private var tvStatus: TextView? = null
    private var tvMicHint: TextView? = null
    private var statusDot: View? = null
    private var progressAudioLevel: ProgressBar? = null
    private var btnMic: ImageButton? = null

    /** Colour of the status light and what the status line says. */
    private enum class Tone { READY, WAIT, LISTENING, ERROR }

    private var statusText: CharSequence? = null
    private var statusTone = Tone.WAIT

    private var micDownTimeMs = 0L
    private var tapToStopMode = false

    /** True while a recording is being closed (between stop and having the samples). */
    private var stopping = false

    /** Number of transcriptions in progress. */
    private var transcribeCount = 0

    /** Bumped every time a different text field gets focus, so late text never lands in the wrong one. */
    private var inputGeneration = 0

    private var keyboardVisible = false
    private var loadJob: Job? = null
    private var loadingSpecId: String? = null

    private val isBusy: Boolean
        get() = audioRecorder.isRecording || stopping || transcribeCount > 0

    private val repeatBackspaceRunnable = object : Runnable {
        override fun run() {
            performBackspace()
            handler.postDelayed(this, 65L)
        }
    }

    private val idleUnloadRunnable = object : Runnable {
        override fun run() {
            if (keyboardVisible) return
            if (isBusy) {
                handler.postDelayed(this, IDLE_RECHECK_MS)
                return
            }
            unloadModel()
        }
    }

    private val fallbackListener = object : FallbackKeyboardView.Listener {
        override fun onText(text: String) {
            currentInputConnection?.commitText(text, 1)
        }

        override fun onBackspace() = performBackspace()

        override fun onEnter() = performEnter()

        override fun onBackToVoice() = showVoiceKeyboard()

        override fun onOpenSettings() = openSettings()

        override fun wantsAutoCapital(): Boolean {
            val ic = currentInputConnection ?: return false
            val info = currentInputEditorInfo ?: return false
            if (info.inputType == 0) return false
            return ic.getCursorCapsMode(info.inputType) != 0
        }
    }

    override fun onCreate() {
        super.onCreate()
        modelManager = ModelManager(applicationContext)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreateInputView(): View {
        val themedContext = ContextThemeWrapper(this, R.style.Theme_ParakeetVoiceKeyboard)
        val root = LayoutInflater.from(themedContext).inflate(R.layout.keyboard_container, null)

        voiceKeyboard = root.findViewById(R.id.voiceKeyboard)
        fallbackKeyboard = root.findViewById<FallbackKeyboardView>(R.id.fallbackKeyboard).also {
            it.listener = fallbackListener
            it.hapticsEnabled = modelManager.hapticsEnabled
        }
        tvStatus = root.findViewById(R.id.tvStatus)
        tvMicHint = root.findViewById(R.id.tvMicHint)
        statusDot = root.findViewById(R.id.statusDot)
        progressAudioLevel = root.findViewById(R.id.progressAudioLevel)
        btnMic = root.findViewById(R.id.btnMic)

        root.findViewById<ImageButton>(R.id.btnSettings).setOnClickListener { v ->
            tapHaptic(v)
            openSettings()
        }

        // The keyboard icon opens the letter keyboard; "123" opens numbers and symbols.
        root.findViewById<ImageButton>(R.id.btnQwerty).setOnClickListener { v ->
            tapHaptic(v)
            showFallbackKeyboard(FallbackKeyboardView.Page.LETTERS)
        }
        root.findViewById<TextView>(R.id.btn123).setOnClickListener { v ->
            tapHaptic(v)
            showFallbackKeyboard(FallbackKeyboardView.Page.NUMBERS)
        }

        root.findViewById<Button>(R.id.btnComma).setOnClickListener { v ->
            tapHaptic(v)
            commitPunctuation(", ")
        }
        root.findViewById<Button>(R.id.btnPeriod).setOnClickListener { v ->
            tapHaptic(v)
            commitPunctuation(". ")
        }
        root.findViewById<Button>(R.id.btnExclamation).setOnClickListener { v ->
            tapHaptic(v)
            commitPunctuation("! ")
        }
        root.findViewById<Button>(R.id.btnColon).setOnClickListener { v ->
            tapHaptic(v)
            commitPunctuation(": ")
        }
        root.findViewById<Button>(R.id.btnQuestion).setOnClickListener { v ->
            tapHaptic(v)
            commitPunctuation("? ")
        }
        root.findViewById<Button>(R.id.btnDash).setOnClickListener { v ->
            tapHaptic(v)
            commitSimpleText("-")
        }
        root.findViewById<Button>(R.id.btnApostrophe).setOnClickListener { v ->
            tapHaptic(v)
            commitSimpleText("'")
        }
        root.findViewById<Button>(R.id.btnQuote).setOnClickListener { v ->
            tapHaptic(v)
            commitSimpleText("\"")
        }
        root.findViewById<Button>(R.id.btnSpace).setOnClickListener { v ->
            tapHaptic(v)
            commitSimpleText(" ")
        }

        root.findViewById<ImageButton>(R.id.btnEnter).setOnClickListener { v ->
            tapHaptic(v)
            performEnter()
        }

        root.findViewById<ImageButton>(R.id.btnBackspace).setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    tapHaptic(v)
                    performBackspace()
                    handler.postDelayed(repeatBackspaceRunnable, 350L)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    handler.removeCallbacks(repeatBackspaceRunnable)
                    true
                }
                else -> false
            }
        }

        btnMic?.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    micDownTimeMs = SystemClock.elapsedRealtime()
                    if (!audioRecorder.isRecording) {
                        if (startDictation()) startHaptic(v) else tapHaptic(v)
                    } else {
                        tapHaptic(v)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val heldMs = SystemClock.elapsedRealtime() - micDownTimeMs
                    if (audioRecorder.isRecording) {
                        if (heldMs > 350L || tapToStopMode) {
                            tapHaptic(v)
                            stopAndTranscribe()
                        } else {
                            tapToStopMode = true
                            tvMicHint?.setText(R.string.hint_tap_to_stop)
                        }
                    }
                    true
                }
                else -> false
            }
        }

        showingFallback = false
        setIdleUi()
        applyStatus()
        loadSelectedModelAsync()
        return root
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        if (!restarting) inputGeneration++
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        keyboardVisible = true
        handler.removeCallbacks(idleUnloadRunnable)
        fallbackKeyboard?.hapticsEnabled = modelManager.hapticsEnabled
        fallbackKeyboard?.refreshShift()
        loadSelectedModelAsync()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        keyboardVisible = false
        handler.removeCallbacks(repeatBackspaceRunnable)
        fallbackKeyboard?.stopRepeat()
        if (audioRecorder.isRecording) {
            audioRecorder.cancel()
            setIdleUi()
            if (!isBusy) setStatus(getString(R.string.status_ready), Tone.READY)
        }
        handler.removeCallbacks(idleUnloadRunnable)
        handler.postDelayed(idleUnloadRunnable, IDLE_UNLOAD_MS)
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Only when the keyboard is hidden: unloading while the user is looking at it would leave
        // the status line saying "Model Ready" for a model that is gone.
        val lowMemory = level == TRIM_RUNNING_CRITICAL || level >= TRIM_BACKGROUND
        if (lowMemory && !keyboardVisible && !isBusy) unloadModel()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        audioRecorder.cancel()
        serviceScope.cancel()
        // The model is released on its own scope, because serviceScope is already cancelled.
        val engine = asrEngine
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                engine.release()
            } catch (_: Throwable) {
            }
        }
        super.onDestroy()
    }

    // ---- keyboard switching -----------------------------------------------------------------------

    private var showingFallback = false

    private fun showFallbackKeyboard(page: FallbackKeyboardView.Page) {
        if (audioRecorder.isRecording) stopAndTranscribe()
        handler.removeCallbacks(repeatBackspaceRunnable)
        showingFallback = true
        // The voice keyboard stays in the layout (invisible), so the height never changes.
        voiceKeyboard?.visibility = View.INVISIBLE
        fallbackKeyboard?.let {
            it.hapticsEnabled = modelManager.hapticsEnabled
            it.visibility = View.VISIBLE
            it.showPage(page)
        }
    }

    private fun showVoiceKeyboard() {
        showingFallback = false
        fallbackKeyboard?.stopRepeat()
        fallbackKeyboard?.visibility = View.GONE
        voiceKeyboard?.visibility = View.VISIBLE
    }

    private fun openSettings() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    // ---- model loading ------------------------------------------------------------------------------

    /**
     * Brings the status line and the model in line with reality: needs setup, loading, or ready.
     * Safe to call at any time; does nothing while recording or transcribing.
     */
    private fun loadSelectedModelAsync() {
        val spec = modelManager.getSelectedModel()
        if (!modelManager.isModelInstalled(spec)) {
            if (!isBusy) setStatus(getString(R.string.status_no_model), Tone.WAIT)
            return
        }
        if (!hasMicPermission()) {
            if (!isBusy) setStatus(getString(R.string.status_no_permission), Tone.WAIT)
            return
        }
        if (asrEngine.isReadyFor(spec.id)) {
            if (!isBusy) setStatus(getString(R.string.status_ready), Tone.READY)
            return
        }
        if (loadJob?.isActive == true && loadingSpecId == spec.id) return
        if (!hasEnoughMemory(spec)) {
            setStatus(getString(R.string.status_low_memory), Tone.ERROR)
            return
        }

        setStatus(getString(R.string.status_loading), Tone.WAIT)
        loadingSpecId = spec.id
        loadJob = serviceScope.launch {
            try {
                asrEngine.ensureLoaded(spec, modelManager.getModelDir(spec))
                if (!isBusy && modelManager.getSelectedModel().id == spec.id) {
                    setStatus(getString(R.string.status_ready), Tone.READY)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                setStatus(
                    getString(R.string.status_load_error, t.message ?: t.javaClass.simpleName),
                    Tone.ERROR,
                )
            }
        }
    }

    private fun unloadModel() {
        serviceScope.launch {
            try {
                asrEngine.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun hasEnoughMemory(spec: ParakeetModelSpec): Boolean {
        return try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            info.totalMem >= spec.ramMb.toLong() * 2L * 1024L * 1024L
        } catch (_: Throwable) {
            true
        }
    }

    // ---- dictation ----------------------------------------------------------------------------------

    /** Returns true when recording really started. */
    private fun startDictation(): Boolean {
        if (!hasMicPermission()) {
            setStatus(getString(R.string.status_no_permission), Tone.WAIT)
            return false
        }
        val spec = modelManager.getSelectedModel()
        if (!modelManager.isModelInstalled(spec)) {
            setStatus(getString(R.string.status_no_model), Tone.WAIT)
            return false
        }
        if (!asrEngine.isReadyFor(spec.id)) {
            loadSelectedModelAsync()
            return false
        }
        if (stopping) return false

        val started = try {
            audioRecorder.start(
                scope = serviceScope,
                onAmplitude = { rms ->
                    val scaled = (rms * 400f).toInt().coerceIn(4, 100)
                    handler.post { progressAudioLevel?.progress = scaled }
                },
                onAutoStopped = { reason ->
                    handler.post { stopAndTranscribe(reason) }
                },
            )
        } catch (_: Throwable) {
            false
        }
        if (!started) {
            setStatus(getString(R.string.status_mic_unavailable), Tone.ERROR)
            return false
        }

        tapToStopMode = false
        setStatus(getString(R.string.status_listening), Tone.LISTENING)
        tvMicHint?.setText(R.string.hint_release_or_tap)
        btnMic?.setBackgroundResource(R.drawable.bg_mic_recording)
        btnMic?.imageTintList = ColorStateList.valueOf(color(R.color.kb_text_primary))
        progressAudioLevel?.visibility = View.VISIBLE
        progressAudioLevel?.progress = 10
        return true
    }

    private fun stopAndTranscribe(reason: AudioRecorder.StopReason? = null) {
        if (stopping) return
        stopping = true
        setIdleUi()
        val generation = inputGeneration
        serviceScope.launch {
            val samples = try {
                audioRecorder.stopAndCollect()
            } finally {
                stopping = false
            }
            if (samples.size < AudioRecorder.SAMPLE_RATE / 4) {
                if (reason == AudioRecorder.StopReason.MIC_ERROR) {
                    setStatus(getString(R.string.status_mic_stopped), Tone.ERROR)
                } else if (!isBusy) {
                    setStatus(getString(R.string.status_ready), Tone.READY)
                }
                return@launch
            }

            transcribeCount++
            setStatus(getString(R.string.status_transcribing), Tone.WAIT)
            var failure: String? = null
            try {
                val text = asrEngine.transcribe(samples, AudioRecorder.SAMPLE_RATE)
                if (text.isNotBlank() && generation == inputGeneration) {
                    if (!commitDictatedText(text)) failure = getString(R.string.status_no_field)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                failure = getString(R.string.status_error, t.message ?: t.javaClass.simpleName)
            } finally {
                transcribeCount--
            }
            if (failure != null) {
                setStatus(failure, Tone.ERROR)
            } else if (!isBusy) {
                setStatus(getString(R.string.status_ready), Tone.READY)
            }
        }
    }

    private fun setIdleUi() {
        tapToStopMode = false
        tvMicHint?.setText(R.string.hint_tap_or_hold)
        btnMic?.setBackgroundResource(R.drawable.bg_mic_idle)
        btnMic?.imageTintList = ColorStateList.valueOf(color(R.color.kb_on_accent))
        progressAudioLevel?.visibility = View.GONE
        progressAudioLevel?.progress = 0
    }

    // ---- status line --------------------------------------------------------------------------------

    private fun setStatus(text: CharSequence, tone: Tone) {
        statusText = text
        statusTone = tone
        applyStatus()
    }

    private fun applyStatus() {
        val text = statusText ?: return
        val dot = when (statusTone) {
            Tone.READY -> R.drawable.bg_dot_ready
            Tone.WAIT -> R.drawable.bg_dot_busy
            Tone.LISTENING, Tone.ERROR -> R.drawable.bg_dot_recording
        }
        tvStatus?.text = text
        statusDot?.setBackgroundResource(dot)
        fallbackKeyboard?.setStatus(text, dot)
    }

    // ---- text editing -------------------------------------------------------------------------------

    private fun commitDictatedText(rawText: String): Boolean {
        val ic = currentInputConnection ?: return false
        val before = ic.getTextBeforeCursor(3, 0)?.toString().orEmpty()
        ic.commitText(DictationText.prepare(before, rawText), 1)
        return true
    }

    private fun commitPunctuation(punctWithSpace: String) {
        val ic = currentInputConnection ?: return
        val before = ic.getTextBeforeCursor(1, 0)?.toString().orEmpty()
        if (before == " ") {
            ic.deleteSurroundingText(1, 0)
        }
        ic.commitText(punctWithSpace, 1)
    }

    private fun commitSimpleText(text: String) {
        currentInputConnection?.commitText(text, 1)
    }

    private fun performBackspace() {
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else if (!ic.deleteSurroundingTextInCodePoints(1, 0)) {
            // One whole character (an emoji is two chars); fall back for editors without support.
            ic.deleteSurroundingText(1, 0)
        }
    }

    /** Enter does what the app asked for (Send, Search, Go, Next...) and a new line otherwise. */
    private fun performEnter() {
        val ic = currentInputConnection ?: return
        val info = currentInputEditorInfo
        if (info != null) {
            if (info.actionLabel != null && info.actionId != 0) {
                ic.performEditorAction(info.actionId)
                return
            }
            val options = info.imeOptions
            val action = options and EditorInfo.IME_MASK_ACTION
            val noEnterAction = (options and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
            if (!noEnterAction &&
                action != EditorInfo.IME_ACTION_NONE &&
                action != EditorInfo.IME_ACTION_UNSPECIFIED
            ) {
                ic.performEditorAction(action)
                return
            }
        }
        sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
    }

    // ---- haptics ------------------------------------------------------------------------------------

    private fun tapHaptic(view: View) {
        if (!modelManager.hapticsEnabled) return
        @Suppress("DEPRECATION")
        view.performHapticFeedback(
            HapticFeedbackConstants.KEYBOARD_TAP,
            HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING,
        )
    }

    /** A firmer buzz when recording starts. */
    private fun startHaptic(view: View) {
        if (!modelManager.hapticsEnabled) return
        val kind = if (Build.VERSION.SDK_INT >= 30) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        @Suppress("DEPRECATION")
        view.performHapticFeedback(kind, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING)
    }

    // ---- helpers ------------------------------------------------------------------------------------

    private fun color(res: Int): Int = ContextCompat.getColor(this, res)

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val IDLE_UNLOAD_MS = 3 * 60 * 1000L
        const val IDLE_RECHECK_MS = 30 * 1000L

        // ComponentCallbacks2 levels (the named constants are deprecated on newer Android).
        const val TRIM_RUNNING_CRITICAL = 15
        const val TRIM_BACKGROUND = 40
    }
}
