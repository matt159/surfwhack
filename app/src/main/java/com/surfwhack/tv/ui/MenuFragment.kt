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
import com.surfwhack.tv.data.BlockRule
import com.surfwhack.tv.data.FeedSource
import com.surfwhack.tv.data.MediaFilter
import com.surfwhack.tv.data.ProviderId
import com.surfwhack.tv.data.SortMode

/** Slide-in side menu: navigation plus the quick toggles. */
class MenuFragment : Fragment(), KeyHandler {

    /** Kept after detaching: some rows close the menu and then keep navigating. */
    private lateinit var main: MainActivity

    override fun onAttach(context: android.content.Context) {
        super.onAttach(context)
        main = context as MainActivity
    }
    private val prefs get() = main.app.prefs
    private lateinit var container: LinearLayout
    private val rows = mutableListOf<Pair<TextView, () -> String>>()
    private var lastClicked: View? = null

    override fun restoreFocus() {
        (lastClicked ?: rows.firstOrNull()?.first)?.requestFocus()
    }

    override fun onCreateView(inflater: LayoutInflater, parent: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_menu, parent, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        container = view.findViewById(R.id.items)
        view.setOnClickListener { main.closeMenu() }

        addSection("Browse")
        add({ "🌐  Source: ${prefs.provider.label}" }) {
            val next = main.nextProvider()
            if (next == prefs.provider) main.toast("No other sources are on (Menu → Manage sources)")
            else main.switchProvider(next)
        }
        add({ main.accountLabel() }) { main.openAccount() }
        add({ "🏠  Explore" }) { main.closeMenu(); main.showHome() }
        add({ "🧭  Browse ${prefs.provider.label}" }) { main.openNavigatorHome() }
        add({ main.app.providers[prefs.provider].browseMenuLabel }) { main.openBrowse() }
        add({ "♥  Favourites (${prefs.favourites.size})" }) { main.openFeed(FeedSource.Favourites) }
        add({ "🕘  History" }) { main.openFeed(FeedSource.History) }

        addSection("Explore page")
        add({ "★  Following only: ${onOff(prefs.followingOnly)} (${prefs.followed.count { it.provider == prefs.provider }})" }) {
            prefs.followingOnly = !prefs.followingOnly
            main.app.feeds.reset(FeedSource.Explore)
        }
        add({ "👁  Hide clips I've seen: ${onOff(prefs.hideSeen)}" }) {
            prefs.hideSeen = !prefs.hideSeen
            main.app.feeds.reset(FeedSource.Explore)
        }
        add({ "🔀  Shuffle (Favourites, Following): ${onOff(prefs.shuffle)}" }) {
            prefs.shuffle = !prefs.shuffle
            main.settingsChanged()
        }
        add({ "🚫  Hidden (${prefs.blocked.size})" }) { manageHidden() }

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
        add({ "⛶  Fill screen: ${onOff(prefs.fillScreen)}" }) { prefs.fillScreen = !prefs.fillScreen }
        add({ "📺  Quality: ${if (prefs.preferHd) "HD" else "SD (faster)"}" }) { prefs.preferHd = !prefs.preferHd }
        add({ "⏭  Auto-scroll: ${onOff(prefs.autoAdvance)}" }) { prefs.autoAdvance = !prefs.autoAdvance }
        add({ "🖼  Image time (auto-scroll): ${prefs.imageSeconds}s" }) {
            val i = IMAGE_TIMES.indexOf(prefs.imageSeconds)
            prefs.imageSeconds = IMAGE_TIMES[(i + 1) % IMAGE_TIMES.size]
        }
        add({ "🔇  Start muted: ${onOff(prefs.muted)}" }) { prefs.muted = !prefs.muted }

        addSection("Privacy & timers")
        add({ "🔒  Passcode: ${if (prefs.hasPasscode) "On" else "Off"}" }) { passcodeSettings() }
        add({ "⏲  Auto-lock when idle: ${if (prefs.autoLockMinutes == 0) "Off" else "${prefs.autoLockMinutes} min"}" }) {
            if (!prefs.hasPasscode) {
                main.toast("Set a passcode first")
            } else {
                val i = AUTO_LOCK.indexOf(prefs.autoLockMinutes)
                prefs.autoLockMinutes = AUTO_LOCK[(i + 1) % AUTO_LOCK.size]
            }
        }
        add({ "😴  Sleep timer: ${main.sleepMinutesLeft.let { if (it == 0) "Off" else "$it min left" }}" }) {
            val left = main.sleepMinutesLeft
            // Next choice above what's left; after the longest, off.
            main.setSleepTimer(SLEEP.firstOrNull { it > left } ?: 0)
        }
        add({ "🙈  Quick hide: hold ⏯ anywhere" }) { main.quickHide() }

        addSection("Other")
        add({ "↩  Pick up where I left off: ${onOff(prefs.resume)}" }) { prefs.resume = !prefs.resume }
        add({ "💾  Backup & restore" }) { main.openBackup() }
        add({ "🧹  Clear watch history" }) {
            main.app.history.clear()
            main.app.feeds.reset(FeedSource.Explore)
            main.toast("History cleared")
        }
        add({ "🧩  Extensions" }) { main.openExtensions() }
        add({ "🎛  Manage sources" }) { main.openSourceManager() }
        add({ "❔  Controls" }) { showHelp() }
        add({ "⬆  Check for updates (you have build ${main.app.updater.installedVersion})" }) { main.checkForUpdate(manual = true) }
        add({ "🔔  Check for updates on start: ${onOff(prefs.autoUpdateCheck)}" }) { prefs.autoUpdateCheck = !prefs.autoUpdateCheck }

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
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            setOnClickListener {
                lastClicked = this
                onClick()
                refresh()
            }
        }
        rows += tv to label
        container.addView(tv)
    }

    private fun passcodeSettings() {
        if (!prefs.hasPasscode) {
            main.openPasscode(PasscodeFragment.Mode.SET)
            return
        }
        AlertDialog.Builder(requireContext(), android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Passcode")
            .setItems(arrayOf("Change passcode", "Remove passcode")) { _, which ->
                main.openPasscode(if (which == 0) PasscodeFragment.Mode.CHANGE else PasscodeFragment.Mode.REMOVE)
            }
            .show()
    }

    fun refresh() {
        if (view == null) return
        rows.forEach { (tv, label) ->
            tv.text = label()
            // Rows with nothing to say (e.g. no account for this source) are hidden.
            tv.visibility = if (tv.text.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun showHelp() {
        AlertDialog.Builder(requireContext(), android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Controls")
            .setMessage(
                """
                Full-screen view
                  ▼ / ▲   next / previous
                  ▶       more from this creator
                  ◀       back (or this menu on the explore page)
                  OK      actions: favourite, follow, niches, grid, auto-scroll…
                  Hold OK quick favourite
                  ⏯ ⏪ ⏩   pause / seek ±10s
                  Hold ⏯  quick hide (locks if a passcode is set)
                  ☰       this menu

                Grid view
                  OK opens full screen, hold OK or ☰ for actions,
                  ◀ on the first column goes back / opens the menu.

                Niches & creators
                  Type to search. OK opens one,
                  ▶ then OK (or ⏯ / ☰) follows it.
                """.trimIndent()
            )
            .setPositiveButton("OK", null)
            .show()
    }

    /** The hidden list: pick an entry to un-hide it, or add a tag to hide. */
    private fun manageHidden() {
        val rules = prefs.blocked
        val labels = listOf("➕  Hide a tag…") + rules.map { "✖  " + it.display }
        AlertDialog.Builder(requireContext(), android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(if (rules.isEmpty()) "Nothing hidden yet" else "Hidden — choose one to show it again")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == 0) addHiddenTag() else {
                    val rule = rules[which - 1]
                    prefs.removeBlock(rule)
                    main.toast("Showing ${rule.display} again")
                    main.settingsChanged()
                    refresh()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun addHiddenTag() {
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            hint = "e.g. Feet"
            isSingleLine = true
            setTextColor(ctx.getColorCompat(R.color.text))
            setHintTextColor(ctx.getColorCompat(R.color.text_dim))
        }
        AlertDialog.Builder(ctx, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Hide clips with this tag")
            .setView(input)
            .setPositiveButton("Hide") { _, _ ->
                val tag = input.text.toString().trim()
                if (tag.isNotEmpty()) {
                    val rule = BlockRule(BlockRule.Type.TAG, tag)
                    prefs.addBlock(rule)
                    main.app.feeds.removeEverywhere(rule::matches)
                    main.toast("Hidden: ${rule.display}")
                    refresh()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private companion object {
        /** Choices for how long images show before auto-scroll moves on, in seconds. */
        val IMAGE_TIMES = listOf(3, 5, 7, 10, 15, 20, 30, 60)
        val AUTO_LOCK = listOf(0, 5, 15, 30, 60)
        val SLEEP = listOf(15, 30, 60, 90, 120)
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
