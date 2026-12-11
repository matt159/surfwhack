package com.surfwhack.tv.ui

import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.surfwhack.tv.R
import com.surfwhack.tv.data.ExtensionProvider
import com.surfwhack.tv.data.ProviderId

/**
 * Menu → Source: every source that's turned on, as a list on the main screen. OK on one
 * switches to it (asking for the PIN first if it's locked) and shows its Explore page.
 */
class SourcesFragment : Fragment(), KeyHandler {
    private lateinit var main: MainActivity
    private lateinit var list: LinearLayout
    private var firstFocus: View? = null

    override fun onAttach(context: android.content.Context) {
        super.onAttach(context)
        main = context as MainActivity
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        list = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding((48 * d).toInt(), (27 * d).toInt(), (48 * d).toInt(), (27 * d).toInt())
        }
        val scroll = ScrollView(ctx).apply {
            isFillViewport = true
            addView(list, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        return FrameLayout(ctx).apply {
            setBackgroundColor(ctx.getColorCompat(R.color.bg))
            isClickable = true
            addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) = build()

    override fun onResume() {
        super.onResume()
        build() // PIN, logins or Manage sources may have changed things
        restoreFocus()
    }

    private fun build() {
        val ctx = requireContext()
        val app = main.app
        val current = app.prefs.provider
        list.removeAllViews()
        firstFocus = null
        list.addView(TextView(ctx).apply {
            text = "Sources"
            setTextColor(ctx.getColorCompat(R.color.accent))
            textSize = 30f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, (12 * resources.displayMetrics.density).toInt())
        })
        app.providers.enabled(app.prefs).forEach { p ->
            val id = p.id
            val needsPin = id.locked && !app.providerLock.isUnlocked && id != current
            val ext = p as? ExtensionProvider
            val notes = buildList {
                if (id == current) add("current")
                if (needsPin) add("PIN")
                if (ext?.hasLogin == true) add(if (ext.isLoggedIn) "logged in" else "login")
            }
            val label = (if (id == current) "✓  " else if (needsPin) "🔒  " else "     ") + id.label +
                if (notes.isNotEmpty()) "   (" + notes.joinToString(", ") + ")" else ""
            val row = row(label) { pick(id) }
            if (id == current) firstFocus = row
        }
        row("🧩  Extensions…") { main.openExtensions() }
        row("🎛  Manage sources…") { main.openSourceManager() }
        if (firstFocus == null) firstFocus = list.getChildAt(1)
    }

    private fun row(label: String, onClick: () -> Unit): TextView {
        val tv = TextView(requireContext(), null, 0, R.style.TvButton).apply {
            text = label
            textSize = 22f
            isFocusable = true
            isClickable = true
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams((520 * resources.displayMetrics.density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = (8 * resources.displayMetrics.density).toInt()
            }
        }
        list.addView(tv)
        return tv
    }

    private fun pick(id: ProviderId) {
        if (id == main.app.prefs.provider) main.showHome() else main.switchProvider(id)
    }

    override fun restoreFocus() {
        firstFocus?.let { v -> v.post { v.requestFocus() } }
    }

    override fun onKey(event: KeyEvent): Boolean = false
}
