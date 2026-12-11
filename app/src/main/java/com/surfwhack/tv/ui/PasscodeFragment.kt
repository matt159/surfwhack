package com.surfwhack.tv.ui

import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.GridLayout
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import com.surfwhack.tv.R
import com.surfwhack.tv.data.ProviderId
import com.surfwhack.tv.data.ProviderLock

/**
 * Number pad for the passcode. Works with the remote's d-pad (on-screen keys) and with
 * number keys on remotes/keyboards that have them.
 *
 * Modes: unlock the app, set a new passcode, change it, or remove it.
 */
class PasscodeFragment : Fragment(), KeyHandler {

    /** PROVIDER: the fixed PIN for switching to a source other than Redgifs. */
    enum class Mode { UNLOCK, SET, CHANGE, REMOVE, PROVIDER }

    private enum class Step { VERIFY, ENTER_NEW, CONFIRM_NEW }

    /** Kept after detaching, so a handler that closes this screen can still navigate. */
    private lateinit var main: MainActivity

    override fun onAttach(context: android.content.Context) {
        super.onAttach(context)
        main = context as MainActivity
    }
    private val prefs get() = main.app.prefs
    val mode: Mode by lazy { Mode.valueOf(requireArguments().getString(ARG_MODE)!!) }

    private lateinit var title: TextView
    private lateinit var message: TextView
    private lateinit var dots: TextView
    private lateinit var keys: GridLayout

    private var step = Step.VERIFY
    private val entered = StringBuilder()
    private var firstNew = ""

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_passcode, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        title = view.findViewById(R.id.pcTitle)
        message = view.findViewById(R.id.pcMessage)
        dots = view.findViewById(R.id.pcDots)
        keys = view.findViewById(R.id.pcKeys)

        step = if (mode == Mode.SET) Step.ENTER_NEW else Step.VERIFY
        buildKeys()
        render()
        keys.getChildAt(4)?.let { k -> k.post { k.requestFocus() } } // start on "5", the middle
    }

    private fun buildKeys() {
        val labels = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "⌫", "0", "✓")
        val dm = resources.displayMetrics
        val margin = (dm.density * 6).toInt()
        // Four rows must fit the screen's height inside the overscan-safe area (90%), with room
        // for the focus highlight: at most 88dp a key, smaller on short screens.
        val usable = (minOf(dm.heightPixels, dm.widthPixels) * 0.9f).toInt() - (dm.density * 16).toInt()
        val size = minOf((dm.density * 88).toInt(), usable / 4 - 2 * margin)
        for (label in labels) {
            val key = TextView(requireContext(), null, 0, R.style.TvButton).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 28f
                setPadding(0, 0, 0, 0)
                isFocusable = true
                isClickable = true
                layoutParams = GridLayout.LayoutParams().apply {
                    width = size; height = size
                    setMargins(margin, margin, margin, margin)
                }
                setOnClickListener { press(label) }
            }
            keys.addView(key)
        }
    }

    private fun press(label: String) {
        when (label) {
            "⌫" -> if (entered.isNotEmpty()) entered.setLength(entered.length - 1)
            "✓" -> { submit(); return }
            else -> if (entered.length < MAX_LEN) entered.append(label)
        }
        render(keepMessage = true)
        // When checking an existing passcode we know its length, so don't make them press ✓.
        val verifyLength = if (mode == Mode.PROVIDER) ProviderLock.PIN.length else prefs.passcodeLength
        if (step == Step.VERIFY && entered.length == verifyLength) submit()
    }

    private fun submit() {
        when (step) {
            Step.VERIFY -> {
                val wait = lockoutRemainingSec()
                if (wait > 0) { fail("Too many attempts. Try again in ${wait}s."); return }
                val ok = if (mode == Mode.PROVIDER) main.app.providerLock.check(entered.toString()) else prefs.checkPasscode(entered.toString())
                if (ok) {
                    failures = 0
                    when (mode) {
                        Mode.UNLOCK -> main.unlock()
                        Mode.REMOVE -> {
                            prefs.clearPasscode()
                            main.toast("Passcode removed")
                            main.closePasscode()
                        }
                        Mode.CHANGE -> { step = Step.ENTER_NEW; entered.clear(); render() }
                        Mode.PROVIDER -> {
                            main.app.providerLock.unlock()
                            val target = requireArguments().getString(ARG_TARGET)?.let { ProviderId.find(it) }
                            main.closePasscode()
                            // No target: opened from Menu → Manage sources or Extensions.
                            when {
                                target != null -> main.switchProvider(target)
                                requireArguments().getString(ARG_NEXT) == NEXT_EXTENSIONS -> main.openExtensions()
                                else -> main.openSourceManager()
                            }
                        }
                        Mode.SET -> Unit
                    }
                } else {
                    failures++
                    if (failures >= MAX_FAILURES) lockoutUntil = SystemClock.elapsedRealtime() + LOCKOUT_MS
                    fail(if (failures >= MAX_FAILURES) "Too many attempts. Try again in ${LOCKOUT_MS / 1000}s." else if (mode == Mode.PROVIDER) "Wrong PIN" else "Wrong passcode")
                }
            }
            Step.ENTER_NEW -> {
                if (entered.length < MIN_LEN) { fail("Use $MIN_LEN to $MAX_LEN digits"); return }
                firstNew = entered.toString()
                step = Step.CONFIRM_NEW
                entered.clear()
                render()
            }
            Step.CONFIRM_NEW -> {
                if (entered.toString() != firstNew) {
                    step = Step.ENTER_NEW
                    firstNew = ""
                    fail("Those didn't match. Enter a new passcode again.")
                    return
                }
                prefs.setPasscode(firstNew)
                main.toast("🔒 Passcode set")
                main.closePasscode()
            }
        }
    }

    private fun fail(text: String) {
        entered.clear()
        render()
        message.text = text
        message.setTextColor(requireContext().getColorCompat(R.color.heart))
        dots.animate().translationX(24f).setDuration(50).withEndAction {
            dots.animate().translationX(-24f).setDuration(80).withEndAction {
                dots.animate().translationX(0f).setDuration(50).start()
            }.start()
        }.start()
    }

    private fun render(keepMessage: Boolean = false) {
        title.text = when (step) {
            Step.VERIFY -> when (mode) {
                Mode.UNLOCK -> "🔒 Enter passcode"
                Mode.PROVIDER -> "🌐 Enter the source PIN"
                else -> "Enter current passcode"
            }
            Step.ENTER_NEW -> "Choose a new passcode"
            Step.CONFIRM_NEW -> "Enter it again to confirm"
        }
        if (!keepMessage) {
            message.text = when (step) {
                Step.VERIFY -> if (mode == Mode.UNLOCK) "" else "Press back to cancel"
                Step.ENTER_NEW -> "$MIN_LEN–$MAX_LEN digits, then ✓   ·   back to cancel"
                Step.CONFIRM_NEW -> "Then press ✓"
            }
            message.setTextColor(requireContext().getColorCompat(R.color.text_dim))
        }
        dots.text = if (entered.isEmpty()) " " else "●".repeat(entered.length)
    }

    override fun onKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        val digit = when (code) {
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> (code - KeyEvent.KEYCODE_0).toString()
            in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> (code - KeyEvent.KEYCODE_NUMPAD_0).toString()
            else -> null
        }
        if (digit != null) { if (event.action == KeyEvent.ACTION_DOWN) press(digit); return true }
        when (code) {
            KeyEvent.KEYCODE_DEL -> { if (event.action == KeyEvent.ACTION_DOWN) press("⌫"); return true }
            KeyEvent.KEYCODE_BACK -> {
                if (event.action == KeyEvent.ACTION_UP) {
                    if (mode == Mode.UNLOCK) main.finish() else main.closePasscode()
                }
                return true
            }
            // Keep focus inside the keypad; nothing else on screen should react while locked.
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> return true
        }
        return false
    }

    companion object {
        private const val ARG_MODE = "mode"
        private const val ARG_TARGET = "target"
        private const val ARG_NEXT = "next"
        private const val NEXT_EXTENSIONS = "extensions"
        const val MIN_LEN = 4
        const val MAX_LEN = 8
        private const val MAX_FAILURES = 5
        private const val LOCKOUT_MS = 30_000L

        // Shared across screens so closing and reopening the keypad doesn't reset the lockout.
        private var failures = 0
        private var lockoutUntil = 0L

        private fun lockoutRemainingSec(): Long {
            val left = lockoutUntil - SystemClock.elapsedRealtime()
            if (left <= 0 && failures >= MAX_FAILURES) failures = 0
            return if (left > 0) (left + 999) / 1000 else 0
        }

        fun create(mode: Mode) = PasscodeFragment().apply { arguments = bundleOf(ARG_MODE to mode.name) }

        /** Ask for the source PIN, then open Menu → Manage sources. */
        fun forSourceManager() = PasscodeFragment().apply { arguments = bundleOf(ARG_MODE to Mode.PROVIDER.name) }

        /** Ask for the source PIN, then open Menu → Extensions. */
        fun forExtensions() = PasscodeFragment().apply { arguments = bundleOf(ARG_MODE to Mode.PROVIDER.name, ARG_NEXT to NEXT_EXTENSIONS) }

        /** Ask for the source PIN, then switch to [target]. */
        fun forProvider(target: ProviderId) = PasscodeFragment().apply {
            arguments = bundleOf(ARG_MODE to Mode.PROVIDER.name, ARG_TARGET to target.name)
        }
    }
}
