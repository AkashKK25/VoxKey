package com.parakeet.voicekeyboard.ime

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PorterDuff
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.parakeet.voicekeyboard.R

/**
 * Letters / numbers / symbols keyboard shown instead of the voice keyboard when the user taps the
 * keyboard icon or "123". It lives in the same container as the voice keyboard and is stretched to
 * the same height, so switching never makes the keyboard jump.
 */
class FallbackKeyboardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    interface Listener {
        fun onText(text: String)
        fun onBackspace()
        fun onEnter()
        fun onBackToVoice()
        fun onOpenSettings()

        /** True when the next letter should be a capital (start of sentence, etc.). */
        fun wantsAutoCapital(): Boolean
    }

    enum class Page { LETTERS, NUMBERS, SYMBOLS }

    private enum class Shift { OFF, ONCE, LOCK }

    private enum class Kind { CHAR, SHIFT, BACKSPACE, PAGE, SPACE, ENTER, PAD }

    private class Key(
        val kind: Kind,
        val label: String = "",
        val weight: Float = 1f,
        val target: Page? = null,
    )

    var listener: Listener? = null
    var hapticsEnabled: Boolean = true

    private val handler = Handler(Looper.getMainLooper())
    private val statusDot: View
    private val statusText: TextView
    private val keyArea: LinearLayout

    private var page = Page.LETTERS
    private var shift = Shift.OFF
    private var lastShiftTapMs = 0L
    private val letterButtons = ArrayList<Pair<Button, String>>()
    private var shiftButton: ImageButton? = null

    private val repeatBackspace = object : Runnable {
        override fun run() {
            listener?.onBackspace()
            handler.postDelayed(this, REPEAT_INTERVAL_MS)
        }
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(color(R.color.kb_background))
        setPadding(dp(10), dp(8), dp(10), dp(10))

        // Top bar: same position and size as the voice keyboard's, so nothing moves.
        val topBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusDot = View(context).apply {
            setBackgroundResource(R.drawable.bg_dot_busy)
        }
        topBar.addView(statusDot, LayoutParams(dp(8), dp(8)).apply {
            marginStart = dp(4)
            marginEnd = dp(8)
        })
        statusText = TextView(context).apply {
            setTextColor(color(R.color.kb_text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            text = context.getString(R.string.status_loading)
        }
        topBar.addView(statusText, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val micPill = ImageButton(context).apply {
            setBackgroundResource(R.drawable.bg_mic_pill)
            setImageResource(R.drawable.ic_mic)
            setColorFilter(color(R.color.kb_on_accent), PorterDuff.Mode.SRC_IN)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setPadding(dp(7), dp(7), dp(7), dp(7))
            contentDescription = context.getString(R.string.cd_voice)
            setOnClickListener { haptic(it); listener?.onBackToVoice() }
        }
        topBar.addView(micPill, LayoutParams(dp(56), dp(36)).apply { marginEnd = dp(4) })

        val settings = ImageButton(context).apply {
            setBackgroundResource(R.drawable.bg_key)
            setImageResource(R.drawable.ic_settings)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setPadding(dp(7), dp(7), dp(7), dp(7))
            contentDescription = context.getString(R.string.cd_settings)
            setOnClickListener { haptic(it); listener?.onOpenSettings() }
        }
        topBar.addView(settings, LayoutParams(dp(36), dp(36)))
        addView(topBar, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)))

        val divider = View(context).apply { setBackgroundColor(color(R.color.kb_divider)) }
        addView(divider, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(4)
            bottomMargin = dp(10)
        })

        keyArea = LinearLayout(context).apply { orientation = VERTICAL }
        addView(keyArea, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        buildPage()
    }

    // ---- public API -----------------------------------------------------------------------------

    fun showPage(target: Page) {
        page = target
        buildPage()
        refreshShift()
    }

    fun setStatus(text: CharSequence, dotRes: Int) {
        statusText.text = text
        statusDot.setBackgroundResource(dotRes)
    }

    /** Applies "shift for the start of a sentence" when the field wants it. */
    fun refreshShift() {
        if (page != Page.LETTERS) return
        if (shift == Shift.LOCK) return
        val wanted = listener?.wantsAutoCapital() == true
        val next = if (wanted) Shift.ONCE else Shift.OFF
        if (next != shift) {
            shift = next
            updateLetterCase()
        }
    }

    fun stopRepeat() {
        handler.removeCallbacks(repeatBackspace)
    }

    override fun onDetachedFromWindow() {
        stopRepeat()
        super.onDetachedFromWindow()
    }

    // ---- building keys --------------------------------------------------------------------------

    private fun rowsFor(p: Page): List<List<Key>> {
        fun chars(s: String) = s.split(" ").map { Key(Kind.CHAR, it) }
        val bottom = { pageKey: Key ->
            listOf(
                pageKey,
                Key(Kind.CHAR, ","),
                Key(Kind.SPACE, weight = 5f),
                Key(Kind.CHAR, "."),
                Key(Kind.ENTER, weight = 1.5f),
            )
        }
        return when (p) {
            Page.LETTERS -> listOf(
                chars("q w e r t y u i o p"),
                listOf(Key(Kind.PAD, weight = 0.5f)) + chars("a s d f g h j k l") + Key(Kind.PAD, weight = 0.5f),
                listOf(Key(Kind.SHIFT, weight = 1.5f)) + chars("z x c v b n m") + Key(Kind.BACKSPACE, weight = 1.5f),
                bottom(Key(Kind.PAGE, "?123", 1.5f, Page.NUMBERS)),
            )
            Page.NUMBERS -> listOf(
                chars("1 2 3 4 5 6 7 8 9 0"),
                chars("@ # $ % & - + ( ) /"),
                listOf(Key(Kind.PAGE, "=\\<", 1.5f, Page.SYMBOLS)) + chars("* \" ' : ; ! ?") + Key(Kind.BACKSPACE, weight = 1.5f),
                bottom(Key(Kind.PAGE, "ABC", 1.5f, Page.LETTERS)),
            )
            Page.SYMBOLS -> listOf(
                chars("~ ` | • ° ^ { } [ ]"),
                chars("< > \\ € £ ¥ © ® ™ …"),
                listOf(Key(Kind.PAGE, "123", 1.5f, Page.NUMBERS)) + chars("× ÷ _ = ¿ ¡ §") + Key(Kind.BACKSPACE, weight = 1.5f),
                bottom(Key(Kind.PAGE, "ABC", 1.5f, Page.LETTERS)),
            )
        }
    }

    private fun buildPage() {
        stopRepeat()
        keyArea.removeAllViews()
        letterButtons.clear()
        shiftButton = null
        val rows = rowsFor(page)
        rows.forEachIndexed { index, keys ->
            val row = LinearLayout(context).apply { orientation = HORIZONTAL }
            keys.forEachIndexed { i, key ->
                val v = createKey(key)
                val lp = LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, key.weight)
                if (i > 0) lp.marginStart = dp(4)
                row.addView(v, lp)
            }
            val rowLp = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            if (index > 0) rowLp.topMargin = dp(5)
            keyArea.addView(row, rowLp)
        }
        updateLetterCase()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createKey(key: Key): View = when (key.kind) {
        Kind.PAD -> View(context)
        Kind.CHAR -> textKey(key.label, function = false, sizeSp = 18f).also { b ->
            val isLetter = page == Page.LETTERS && key.label.length == 1 && key.label[0].isLetter()
            if (isLetter) letterButtons.add(b to key.label)
            b.setOnClickListener {
                val text = if (isLetter) displayLetter(key.label) else key.label
                listener?.onText(text)
                afterKey()
            }
        }
        Kind.SPACE -> textKey(context.getString(R.string.key_space), function = false, sizeSp = 13f).also { b ->
            b.setTextColor(color(R.color.kb_text_secondary))
            b.setOnClickListener {
                listener?.onText(" ")
                afterKey()
            }
        }
        Kind.PAGE -> textKey(key.label, function = true, sizeSp = 13f).also { b ->
            b.setOnClickListener {
                showPage(key.target ?: Page.LETTERS)
            }
        }
        Kind.ENTER -> iconKey(R.drawable.ic_enter, R.string.cd_enter).also { b ->
            b.setOnClickListener {
                listener?.onEnter()
                afterKey()
            }
        }
        Kind.SHIFT -> iconKey(R.drawable.ic_shift, R.string.cd_shift).also { b ->
            shiftButton = b
            b.setOnClickListener { onShiftTapped() }
            updateShiftLook()
        }
        Kind.BACKSPACE -> iconKey(R.drawable.ic_backspace, R.string.cd_backspace).also { b ->
            b.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        v.isPressed = true
                        haptic(v)
                        listener?.onBackspace()
                        handler.postDelayed(repeatBackspace, REPEAT_DELAY_MS)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        stopRepeat()
                        afterKey()
                        true
                    }
                    else -> false
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun textKey(label: String, function: Boolean, sizeSp: Float): Button =
        Button(context).apply {
            text = label
            setAllCaps(false)
            minWidth = 0
            minHeight = 0
            minimumWidth = 0
            minimumHeight = 0
            setPadding(0, 0, 0, 0)
            includeFontPadding = false
            setTextColor(color(if (function) R.color.kb_text_secondary else R.color.kb_text_primary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setBackgroundResource(if (function) R.drawable.bg_key_function else R.drawable.bg_key)
            // Vibrate the moment the finger lands, like a normal keyboard. Returning false keeps
            // the normal press/click handling.
            setOnTouchListener { v, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) haptic(v)
                false
            }
        }

    @SuppressLint("ClickableViewAccessibility")
    private fun iconKey(iconRes: Int, descRes: Int): ImageButton =
        ImageButton(context).apply {
            setImageResource(iconRes)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setPadding(dp(9), dp(9), dp(9), dp(9))
            contentDescription = context.getString(descRes)
            setBackgroundResource(R.drawable.bg_key_function)
            setOnTouchListener { v, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) haptic(v)
                false
            }
        }

    // ---- shift ----------------------------------------------------------------------------------

    private fun onShiftTapped() {
        val now = System.currentTimeMillis()
        shift = when {
            shift == Shift.LOCK -> Shift.OFF
            shift == Shift.ONCE && now - lastShiftTapMs < DOUBLE_TAP_MS -> Shift.LOCK
            shift == Shift.ONCE -> Shift.OFF
            else -> Shift.ONCE
        }
        lastShiftTapMs = now
        updateLetterCase()
    }

    private fun afterKey() {
        if (page == Page.LETTERS && shift == Shift.ONCE) shift = Shift.OFF
        if (page == Page.LETTERS && shift == Shift.OFF && listener?.wantsAutoCapital() == true) {
            shift = Shift.ONCE
        }
        updateLetterCase()
    }

    private fun displayLetter(label: String): String =
        if (shift == Shift.OFF) label else label.uppercase()

    private fun updateLetterCase() {
        for ((button, label) in letterButtons) button.text = displayLetter(label)
        updateShiftLook()
    }

    private fun updateShiftLook() {
        val b = shiftButton ?: return
        when (shift) {
            Shift.OFF -> {
                b.setBackgroundResource(R.drawable.bg_key_function)
                b.setColorFilter(color(R.color.kb_text_primary), PorterDuff.Mode.SRC_IN)
            }
            Shift.ONCE -> {
                b.setBackgroundResource(R.drawable.bg_key_function)
                b.setColorFilter(color(R.color.kb_accent_hi), PorterDuff.Mode.SRC_IN)
            }
            Shift.LOCK -> {
                b.setBackgroundResource(R.drawable.bg_key_active)
                b.setColorFilter(color(R.color.kb_on_accent), PorterDuff.Mode.SRC_IN)
            }
        }
    }

    // ---- helpers --------------------------------------------------------------------------------

    private fun haptic(view: View) {
        if (!hapticsEnabled) return
        @Suppress("DEPRECATION")
        view.performHapticFeedback(
            HapticFeedbackConstants.KEYBOARD_TAP,
            HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING,
        )
    }

    private fun color(res: Int): Int = ContextCompat.getColor(context, res)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val REPEAT_DELAY_MS = 350L
        const val REPEAT_INTERVAL_MS = 65L
        const val DOUBLE_TAP_MS = 400L
    }
}
