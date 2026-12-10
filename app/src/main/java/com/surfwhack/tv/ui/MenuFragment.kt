package com.surfwhack.tv.ui

import android.app.AlertDialog
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.surfwhack.tv.R
import com.surfwhack.tv.data.FeedSource
import com.surfwhack.tv.data.MediaFilter
import com.surfwhack.tv.data.SortMode

/** Slide-in side menu: navigation plus the quick toggles. */
class MenuFragment : Fragment(), KeyHandler {

    private val main get() = requireActivity() as MainActivity
    private val prefs get() = main.app.prefs
    private lateinit var container: LinearLayout
    private val rows = mutableListOf<Pair<TextView, () -> String>>()

    override fun onCreateView(inflater: LayoutInflater, parent: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_menu, parent, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        container = view.findViewById(R.id.items)
        view.setOnClickListener { main.closeMenu() }

        addSection("Browse")
        add({ "🏠  Explore" }) { main.closeMenu(); main.showHome() }
        add({ "📋  Subreddits" }) { main.openSubredditList() }
        add({ "♥  Favourites (${prefs.favourites.size})" }) { main.openFeed(FeedSource.Favourites) }

        addSection("Explore page")
        add({ "★  Starred only: ${onOff(prefs.starredOnly)}" }) {
            prefs.starredOnly = !prefs.starredOnly
            main.app.feeds.reset(FeedSource.Explore)
        }

        addSection("Display")
        add({ "🎞  Show: ${prefs.mediaFilter.label}" }) {
            prefs.mediaFilter = MediaFilter.entries[(prefs.mediaFilter.ordinal + 1) % MediaFilter.entries.size]
            main.settingsChanged()
        }
        add({ "▦  View: ${if (prefs.gridView) "Grid" else "Full screen"}" }) { main.toggleViewMode() }
        add({ "⇅  Sort: ${prefs.sort.label}" }) {
            prefs.sort = SortMode.entries[(prefs.sort.ordinal + 1) % SortMode.entries.size]
            main.settingsChanged()
        }
        add({ "⏭  Auto-advance: ${onOff(prefs.autoAdvance)}" }) { prefs.autoAdvance = !prefs.autoAdvance }
        add({ "🔇  Start muted: ${onOff(prefs.muted)}" }) { prefs.muted = !prefs.muted }
        add({ "🔞  NSFW (most Redgifs): ${onOff(prefs.showNsfw)}" }) {
            prefs.showNsfw = !prefs.showNsfw
            main.settingsChanged()
        }

        addSection("Other")
        add({ "🔑  Reddit client id: ${if (prefs.redditClientId.isBlank()) "not set" else "set"}" }) { editClientId() }
        add({ "❔  Controls" }) { showHelp() }

        rows.firstOrNull()?.first?.let { v -> v.post { v.requestFocus() } }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        // Give focus back to the screen underneath.
        (parentFragmentManager.findFragmentById(R.id.content) as? KeyHandler)?.restoreFocus()
    }

    private fun onOff(b: Boolean) = if (b) "On" else "Off"

    private fun addSection(title: String) {
        val tv = TextView(requireContext()).apply {
            text = title.uppercase()
            setTextColor(requireContext().getColorCompat(R.color.text_dim))
            textSize = 13f
            letterSpacing = 0.1f
            setPadding(8, 28, 8, 8)
        }
        container.addView(tv)
    }

    private fun add(label: () -> String, onClick: () -> Unit) {
        val tv = TextView(requireContext(), null, 0, R.style.TvButton).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = 6
            }
            isFocusable = true
            isClickable = true
            text = label()
            setOnClickListener {
                onClick()
                refresh()
            }
        }
        rows += tv to label
        container.addView(tv)
    }

    private fun refresh() {
        if (view == null) return
        rows.forEach { (tv, label) -> tv.text = label() }
    }

    private fun editClientId() {
        val ctx = requireContext()
        val v = LayoutInflater.from(ctx).inflate(R.layout.dialog_text, null)
        v.findViewById<TextView>(R.id.dlgMsg).text =
            "Optional. Reddit sometimes blocks anonymous apps. Create an \"installed app\" at reddit.com/prefs/apps " +
                "(redirect uri: http://localhost) and enter its client id here for reliable access. Leave empty to use anonymous access."
        val input = v.findViewById<EditText>(R.id.dlgInput)
        input.setText(prefs.redditClientId)
        AlertDialog.Builder(ctx, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Reddit client id")
            .setView(v)
            .setPositiveButton("Save") { _, _ ->
                prefs.redditClientId = input.text.toString()
                main.settingsChanged()
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showHelp() {
        AlertDialog.Builder(requireContext(), android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Controls")
            .setMessage(
                """
                Full-screen view
                  ▼ / ▲   next / previous
                  ▶       more from this subreddit
                  ◀       back (or this menu on the explore page)
                  OK      actions: favourite, star subreddit, grid…
                  Hold OK quick favourite
                  ⏯ ⏪ ⏩   pause / seek ±10s
                  ☰       this menu

                Grid view
                  OK opens full screen, hold OK or ☰ for actions,
                  ◀ on the first column goes back / opens the menu.

                Subreddits
                  Type to search. OK opens a subreddit,
                  ▶ then OK (or ⏯ / ☰) stars it.
                """.trimIndent()
            )
            .setPositiveButton("OK", null)
            .show()
    }

    override fun onKey(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT || event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_UP) main.closeMenu()
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) return true
        return false
    }
}

fun android.content.Context.getColorCompat(id: Int): Int = androidx.core.content.ContextCompat.getColor(this, id)
