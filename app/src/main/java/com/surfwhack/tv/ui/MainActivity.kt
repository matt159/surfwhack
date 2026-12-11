package com.surfwhack.tv.ui

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.surfwhack.tv.data.ProviderId
import com.surfwhack.tv.data.ExtensionException
import com.surfwhack.tv.data.ExtensionSpec
import com.surfwhack.tv.data.ExtensionProvider
import com.surfwhack.tv.data.ApiException
import com.surfwhack.tv.data.LoginSpec
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.surfwhack.tv.data.Updater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentManager
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import com.surfwhack.tv.App
import com.surfwhack.tv.R
import com.surfwhack.tv.data.FeedSource

/** Fragments that want raw remote-control keys implement this. */
interface KeyHandler {
    /** Return true to consume the event. Called for both ACTION_DOWN and ACTION_UP. */
    fun onKey(event: KeyEvent): Boolean

    /** Called when an overlay on top of this screen closes. */
    fun restoreFocus() {}
}

@OptIn(UnstableApi::class)
class MainActivity : FragmentActivity() {
    val app get() = application as App

    /** One player shared by every viewer screen, so only one hardware decoder is ever in use. */
    var player: ExoPlayer? = null
        private set
    private val playerListeners = ArrayList<(ExoPlayer?) -> Unit>()

    private lateinit var toastView: TextView
    private var lastBackAt = 0L

    /** True while the passcode screen is guarding the app. */
    private var locked = false
    /** Ask for the passcode on the next onStart (app opened, or brought back from the background). */
    private var lockOnStart = true
    /** On a new start: ask for the current source's login (if it wants one) once unlocked. */
    private var loginCheckPending = false
    /** The login web page is open: coming back isn't a new session. */
    private var inLoginPage = false
    private var webLoginFor: ExtensionProvider? = null
    private val webLogin = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        inLoginPage = false
        val p = webLoginFor ?: return@registerForActivityResult
        webLoginFor = null
        val urls = r.data?.getStringArrayExtra(LoginActivity.EXTRA_URLS)
        val cookies = r.data?.getStringArrayExtra(LoginActivity.EXTRA_COOKIES)
        if (r.resultCode == RESULT_OK && urls != null && cookies != null) {
            p.webLoginDone(urls.indices.associate { urls[it] to cookies.getOrElse(it) { "" } }.filterValues { it.isNotBlank() }, "")
            loggedIn(p)
        } else toast("Not logged in to ${p.spec.name}")
    }
    /** Quick hide / sleep timer: black screen, nothing playing. */
    private var blanked = false

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var lastInteraction = android.os.SystemClock.elapsedRealtime()
    private var sleepAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Activity recreated while unlocked (e.g. config change): don't ask again.
        if (savedInstanceState != null) lockOnStart = savedInstanceState.getBoolean(STATE_LOCKED, true)
        setContentView(R.layout.activity_main)
        toastView = findViewById(R.id.toast)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (savedInstanceState == null) {
            app.providerLock.endSession()
            loginCheckPending = true
            showHome()
            resumeLastSession()
        }
    }

    /** "Pick up where you left off": reopen the last feed with the last clip first. */
    private fun resumeLastSession() {
        val prefs = app.prefs
        if (!prefs.resume) return
        val last = app.history.last ?: return
        if (!app.providerLock.canSee(last.provider)) return
        var source = prefs.lastSourceId?.let { FeedSource.fromId(it) } ?: FeedSource.Explore
        // Don't reopen a feed from a source that's locked or turned off.
        val sourceProvider = when (val s = source) {
            is FeedSource.Niche -> s.provider
            is FeedSource.Creator -> s.provider
            is FeedSource.Search -> s.provider
            else -> null
        }
        if (sourceProvider != null && !app.providerLock.canSee(sourceProvider)) source = FeedSource.Explore
        if (source == FeedSource.Explore) {
            // Only bring the clip back if it's from the source Explore currently shows.
            if (last.provider == prefs.provider) app.feeds.get(FeedSource.Explore).pin(last)
        } else {
            openFeed(source)
            app.feeds.get(source).pin(last)
        }
    }

    override fun onStart() {
        // Create the player before fragments start so they can attach to it straight away.
        if (lockOnStart && app.prefs.hasPasscode) locked = true
        // New session: other sources need the PIN again.
        val relock = lockOnStart && app.providerLock.endSession()
        lockOnStart = false
        // No player while locked, so nothing plays behind the passcode screen.
        if (!locked) ensurePlayer()
        super.onStart()
        if (!locked) maybeAskLogin()
        if (relock) {
            // Drop anything from the locked source that's loaded or on screen.
            app.feeds.resetAll()
            closeMenu()
            showHome()
        }
        if (locked) showLock() else maybeCheckForUpdate()
        lastInteraction = android.os.SystemClock.elapsedRealtime()
        handler.post(idleCheck)
    }

    // ---- auto-lock, sleep timer, quick hide ---------------------------------------------------

    private val idleCheck = object : Runnable {
        override fun run() {
            val prefs = app.prefs
            val idleMs = android.os.SystemClock.elapsedRealtime() - lastInteraction
            if (!locked && prefs.hasPasscode && prefs.autoLockMinutes > 0 && idleMs > prefs.autoLockMinutes * 60_000L) {
                lockNow()
            }
            handler.postDelayed(this, 20_000)
        }
    }

    private val sleepRunnable = Runnable {
        sleepAt = 0
        if (app.prefs.hasPasscode) lockNow() else showBlank("Sleep timer finished.\nPress OK to keep watching.")
    }

    /** Minutes left on the sleep timer, or 0 when it's off. */
    val sleepMinutesLeft: Int
        get() = if (sleepAt == 0L) 0 else ((sleepAt - android.os.SystemClock.elapsedRealtime()) / 60_000L + 1).toInt().coerceAtLeast(1)

    fun setSleepTimer(minutes: Int) {
        handler.removeCallbacks(sleepRunnable)
        sleepAt = 0
        if (minutes > 0) {
            sleepAt = android.os.SystemClock.elapsedRealtime() + minutes * 60_000L
            handler.postDelayed(sleepRunnable, minutes * 60_000L)
        }
    }

    /** Hold ⏯: stop everything and hide the screen; with a passcode, lock. */
    fun quickHide() {
        if (app.prefs.hasPasscode) lockNow() else showBlank("Press OK to continue")
    }

    private fun lockNow() {
        if (locked) return
        locked = true
        hideBlankViews()
        stopPlayback()
        showLock()
    }

    private fun showBlank(text: String) {
        blanked = true
        findViewById<TextView>(R.id.blank).apply { this.text = text; visibility = View.VISIBLE }
        findViewById<View>(R.id.content).visibility = View.INVISIBLE
        findViewById<View>(R.id.overlay).visibility = View.INVISIBLE
        stopPlayback()
    }

    private fun hideBlankViews() {
        blanked = false
        findViewById<View>(R.id.blank).visibility = View.GONE
    }

    private fun unblank() {
        hideBlankViews()
        findViewById<View>(R.id.content).visibility = View.VISIBLE
        findViewById<View>(R.id.overlay).visibility = View.VISIBLE
        ensurePlayer()
        val top = fm.findFragmentById(R.id.overlay) ?: fm.findFragmentById(R.id.content)
        (top as? KeyHandler)?.restoreFocus()
    }

    /** Release the player (viewers see null and stop) and any preloading. */
    private fun stopPlayback() {
        app.preloader.cancel()
        player?.release()
        player = null
        playerListeners.toList().forEach { it(null) }
    }

    private fun ensurePlayer() {
        if (player == null) {
            player = buildPlayer()
            playerListeners.toList().forEach { it(player) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_LOCKED, locked)
    }

    // ---- passcode ---------------------------------------------------------------------------

    private fun showLock() {
        findViewById<View>(R.id.content).visibility = View.INVISIBLE
        findViewById<View>(R.id.overlay).visibility = View.INVISIBLE
        val current = fm.findFragmentById(R.id.lock)
        if (current is PasscodeFragment && current.mode == PasscodeFragment.Mode.UNLOCK) return
        fm.beginTransaction().replace(R.id.lock, PasscodeFragment.create(PasscodeFragment.Mode.UNLOCK)).commitNow()
    }

    fun unlock() {
        locked = false
        fm.findFragmentById(R.id.lock)?.let { fm.beginTransaction().remove(it).commitNow() }
        findViewById<View>(R.id.content).visibility = View.VISIBLE
        findViewById<View>(R.id.overlay).visibility = View.VISIBLE
        ensurePlayer()
        val top = fm.findFragmentById(R.id.overlay) ?: fm.findFragmentById(R.id.content)
        (top as? KeyHandler)?.restoreFocus()
        maybeCheckForUpdate()
        maybeAskLogin()
    }

    /** Menu → Source. Locked sources need the source PIN, once per session (up to 30 min). */
    fun switchProvider(target: ProviderId) {
        if (!app.providers.has(target) || !app.prefs.isProviderEnabled(target)) {
            toast("${target.label} is turned off (Menu → Manage sources)")
            return
        }
        if (target.locked && !app.providerLock.isUnlocked) {
            fm.beginTransaction().replace(R.id.lock, PasscodeFragment.forProvider(target)).commitNow()
            return
        }
        app.prefs.provider = target
        app.feeds.reset(FeedSource.Explore)
        // Favourites/History show or hide the other source's clips.
        app.feeds.reset(FeedSource.Favourites)
        app.feeds.reset(FeedSource.History)
        toast("Source: ${target.label}")
        (fm.findFragmentById(R.id.overlay) as? MenuFragment)?.refresh()
        // Picked from the Sources list: show the new source's Explore page.
        if (fm.findFragmentById(R.id.content) is SourcesFragment) showHome()
        // A source with accounts: log in now if not already.
        (app.providers[target] as? ExtensionProvider)?.takeIf { it.wantsLogin }?.let { showLogin(it) }
    }

    // ---- extension logins -------------------------------------------------------------------

    private val currentExtension get() = app.providers[app.prefs.provider] as? ExtensionProvider

    private fun maybeAskLogin() {
        if (!loginCheckPending) return
        loginCheckPending = false
        currentExtension?.takeIf { it.wantsLogin }?.let { showLogin(it) }
    }

    /** Menu row for the current source's account, or "" (hidden) if it has none. */
    fun accountLabel(): String {
        val p = currentExtension?.takeIf { it.hasLogin } ?: return ""
        return if (p.isLoggedIn) "🔑  ${p.spec.name}: ${p.username?.takeIf { it.isNotBlank() } ?: "logged in"} (log out)"
        else "🔑  Log in to ${p.spec.name}"
    }

    fun openAccount() {
        val p = currentExtension?.takeIf { it.hasLogin } ?: return
        if (!p.isLoggedIn) { showLogin(p); return }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Log out of ${p.spec.name}?")
            .setPositiveButton("Log out") { _, _ ->
                p.logOut()
                resetFeedsFor(p)
                toast("Logged out of ${p.spec.name}")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Asks for [p]'s login: a username/password box, or the site's own login page. */
    fun showLogin(p: ExtensionProvider, username: String = "") {
        val login = p.spec.login ?: return
        if (login.type == LoginSpec.Type.WEB) {
            AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Log in to ${p.spec.name}")
                .setMessage(login.message.ifBlank { "${p.spec.name}'s login page will open. Log in there and you'll come straight back." })
                .setPositiveButton("Open login page") { _, _ ->
                    webLoginFor = p
                    inLoginPage = true
                    webLogin.launch(LoginActivity.intent(this, p.spec, login))
                }
                .setNegativeButton("Not now", null)
                .show()
            return
        }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val user = EditText(this).apply {
            hint = login.usernameLabel
            isSingleLine = true
            setText(username)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        }
        val pass = EditText(this).apply {
            hint = login.passwordLabel
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, 0, pad, 0)
            addView(user)
            addView(pass)
        }
        val host = p.spec.baseUrl.toHttpUrlOrNull()?.host ?: p.spec.name
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Log in to ${p.spec.name}")
            .setMessage((login.message.ifBlank { "" } + "\nYour password is sent only to $host and isn't saved.").trim())
            .setView(box)
            .setPositiveButton("Log in") { _, _ ->
                val u = user.text.toString().trim()
                val pw = pass.text.toString()
                if (u.isEmpty() || pw.isEmpty()) { toast("Enter your ${login.usernameLabel.lowercase()} and ${login.passwordLabel.lowercase()}"); showLogin(p, u); return@setPositiveButton }
                toast("Logging in to ${p.spec.name}…")
                lifecycleScope.launch {
                    try {
                        p.logIn(u, pw)
                        loggedIn(p)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: ApiException) {
                        toast(e.message ?: "Login failed")
                        showLogin(p, u)
                    }
                }
            }
            .setNegativeButton("Not now", null)
            .show()
        (if (username.isEmpty()) user else pass).requestFocus()
    }

    private fun loggedIn(p: ExtensionProvider) {
        toast("Logged in to ${p.spec.name}")
        resetFeedsFor(p)
    }

    /** Reloads what's on screen for [p] after logging in or out. */
    private fun resetFeedsFor(p: ExtensionProvider) {
        if (app.prefs.provider == p.id) app.feeds.reset(FeedSource.Explore)
        app.feeds.reset(FeedSource.Favourites)
        app.feeds.reset(FeedSource.History)
        (fm.findFragmentById(R.id.overlay) as? MenuFragment)?.refresh()
    }

    /** The next source the Menu → Source row switches to (enabled ones only). */
    fun nextProvider(): ProviderId {
        val list = app.providers.enabled(app.prefs).map { it.id }
        return list[(list.indexOf(app.prefs.provider) + 1) % list.size]
    }

    /**
     * Menu → Manage sources: turn sources on or off. Behind the source PIN, since it names
     * the locked sources.
     */
    fun openSourceManager() {
        val optional = app.providers.all.filter { it.id != ProviderId.REDGIFS }
        if (optional.isEmpty()) { toast("Redgifs is the only source"); return }
        if (optional.any { it.id.locked } && !app.providerLock.isUnlocked) {
            fm.beginTransaction().replace(R.id.lock, PasscodeFragment.forSourceManager()).commitNow()
            return
        }
        val prefs = app.prefs
        val checked = optional.map { prefs.isProviderEnabled(it.id) }.toBooleanArray()
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Sources shown in Menu → Source")
            .setMultiChoiceItems(optional.map { it.id.label + if (it.id.locked) "  (PIN)" else "" }.toTypedArray(), checked) { _, i, on ->
                checked[i] = on
            }
            .setPositiveButton("Save") { _, _ ->
                prefs.disabledProviders = optional.filterIndexed { i, _ -> !checked[i] }.mapTo(HashSet()) { it.id.name }
                // The current source may have just been turned off: prefs.provider falls back to Redgifs.
                app.feeds.reset(FeedSource.Explore)
                app.feeds.reset(FeedSource.Favourites)
                app.feeds.reset(FeedSource.History)
                toast("Sources saved · now on ${prefs.provider.label}")
                (fm.findFragmentById(R.id.overlay) as? MenuFragment)?.refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Menu → Extensions: the sources described in the repo's extensions/ folder. Pick one to
     * install, update or remove it. Behind the source PIN.
     */
    fun openExtensions() {
        if (!app.providerLock.isUnlocked) {
            fm.beginTransaction().replace(R.id.lock, PasscodeFragment.forExtensions()).commitNow()
            return
        }
        toast("Loading extensions…")
        lifecycleScope.launch {
            val catalog = try {
                app.extensions.catalog()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(e.message ?: "Couldn't load extensions")
                null
            }
            // Installed ones no longer in the repo are still listed, so they can be removed.
            val entries = ArrayList<Pair<String, () -> Unit>>()
            catalog?.forEach { c ->
                val spec = c.spec
                if (spec == null) {
                    entries += "⚠  ${c.file}: ${c.error}" to { toast("${c.file} can't be used: ${c.error}") }
                    return@forEach
                }
                val inst = app.extensions.get(spec.id)
                val status = when {
                    inst == null -> ""
                    inst.spec.version < spec.version -> "   ⬆ update (v${inst.spec.version} → v${spec.version})"
                    else -> "   ✓ installed"
                }
                entries += "${spec.name}  v${spec.version}$status" to { extensionDetails(spec, c.text, inst != null) }
            }
            app.extensions.all.filter { i -> catalog?.none { it.spec?.id == i.spec.id } != false }.forEach { i ->
                entries += "${i.spec.name}  v${i.spec.version}   ✓ installed (not in repo)" to { extensionDetails(i.spec, null, true) }
            }
            if (entries.isEmpty()) { toast("No extensions in the repo's extensions/ folder yet"); return@launch }
            AlertDialog.Builder(this@MainActivity, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Extensions")
                .setItems(entries.map { it.first }.toTypedArray()) { _, i -> entries[i].second() }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun extensionDetails(spec: ExtensionSpec, text: String?, installed: Boolean) {
        val host = spec.baseUrl.toHttpUrlOrNull()?.host ?: spec.baseUrl
        val b = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("${spec.name}  v${spec.version}")
            .setMessage(buildString {
                if (spec.description.isNotBlank()) append(spec.description).append("\n\n")
                append("Site: ").append(host).append("  ·  ").append(if (spec.type == ExtensionSpec.Type.JSON) "API (JSON)" else "web pages (HTML)")
                append("\n").append(if (spec.locked) "Needs the source PIN" else "No PIN needed")
                if (spec.detail != null) append("\nOpens each item's own page to find its media (when you play it)")
                if (spec.renders) append("\nRenders some pages in a browser view (slower)")
                if (spec.login != null) append("\nHas a login (").append(if (spec.login.type == LoginSpec.Type.WEB) "the site's login page" else "username and password").append(")")
                append("\n").append(if (spec.obeyRobots) "Obeys the site's robots.txt" else "Ignores robots.txt")
                append(" and asks at most once every ${spec.minIntervalMs / 1000.0}s.")
            })
            .setNegativeButton("Close", null)
        if (text != null) b.setPositiveButton(if (installed) "Reinstall / update" else "Install") { _, _ ->
            try {
                val s = app.extensions.install(text, app.providers)
                app.prefs.disabledProviders = app.prefs.disabledProviders - s.id
                toast("Installed ${s.name} — it's in Menu → Source" + if (s.login != null) " (you'll be asked to log in)" else "")
                (fm.findFragmentById(R.id.overlay) as? MenuFragment)?.refresh()
            } catch (e: ExtensionException) {
                toast("Couldn't install ${spec.name}: ${e.message}")
            }
        }
        if (installed) b.setNeutralButton("Remove") { _, _ ->
            app.extensions.uninstall(spec.id, app.providers, app.prefs)
            app.feeds.reset(FeedSource.Explore)
            app.feeds.reset(FeedSource.Favourites)
            app.feeds.reset(FeedSource.History)
            toast("Removed ${spec.name}")
            (fm.findFragmentById(R.id.overlay) as? MenuFragment)?.refresh()
        }
        b.show()
    }

    /** Settings: set, change or remove the passcode. */
    fun openPasscode(mode: PasscodeFragment.Mode) {
        fm.beginTransaction().replace(R.id.lock, PasscodeFragment.create(mode)).commitNow()
    }

    fun closePasscode() {
        fm.findFragmentById(R.id.lock)?.let { fm.beginTransaction().remove(it).commitNow() }
        val top = fm.findFragmentById(R.id.overlay) ?: fm.findFragmentById(R.id.content)
        (top as? KeyHandler)?.restoreFocus()
        (fm.findFragmentById(R.id.overlay) as? MenuFragment)?.refresh()
    }

    override fun onStop() {
        super.onStop()
        // Coming back to the app later counts as opening it again.
        if (!isChangingConfigurations && !inLoginPage) lockOnStart = true
        handler.removeCallbacks(idleCheck)
        // Leaving the app ends a quick hide; the passcode (if any) guards the way back in.
        if (blanked && !isChangingConfigurations) {
            hideBlankViews()
            findViewById<View>(R.id.content).visibility = View.VISIBLE
            findViewById<View>(R.id.overlay).visibility = View.VISIBLE
        }
        stopPlayback()
    }

    fun observePlayer(l: (ExoPlayer?) -> Unit) { playerListeners.add(l); l(player) }
    fun unobservePlayer(l: (ExoPlayer?) -> Unit) { playerListeners.remove(l) }

    @OptIn(UnstableApi::class)
    private fun buildPlayer(): ExoPlayer {
        val dataSource = app.mediaDataSource
        val loadControl = DefaultLoadControl.Builder()
            // Start quickly, keep buffers small: these are short clips on a low-RAM device.
            .setBufferDurationsMs(8_000, 30_000, 700, 1_500)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val trackSelector = DefaultTrackSelector(this).apply {
            setParameters(buildUponParameters().setMaxVideoSize(1920, 1080))
        }
        return ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource))
            .setLoadControl(loadControl)
            .setTrackSelector(trackSelector)
            .setVideoScalingMode(C.VIDEO_SCALING_MODE_SCALE_TO_FIT)
            .build()
    }

    // ---- navigation -------------------------------------------------------------------------

    private val fm: FragmentManager get() = supportFragmentManager

    /** Back to the main explore page, clearing everything else. */
    fun showHome() {
        fm.popBackStackImmediate(null, FragmentManager.POP_BACK_STACK_INCLUSIVE)
        fm.beginTransaction()
            .replace(R.id.content, feedFragment(FeedSource.Explore, root = true, viewer = !app.prefs.gridView))
            .commitNow()
    }

    private fun feedFragment(source: FeedSource, root: Boolean, viewer: Boolean): Fragment =
        if (viewer) ViewerFragment.create(source, root) else GridFragment.create(source, root)

    private fun push(f: Fragment) {
        closeMenu()
        fm.beginTransaction()
            .replace(R.id.content, f)
            .addToBackStack(null)
            .commit()
    }

    /** Open a feed in whichever view mode the user prefers. */
    fun openFeed(source: FeedSource) {
        // Favourites / History are local lists that change while browsing: reload them.
        if (source.isLocal) app.feeds.reset(source)
        push(feedFragment(source, root = false, viewer = !app.prefs.gridView))
    }

    /** Open a feed full-screen at [index] (e.g. from the grid). */
    fun openViewer(source: FeedSource, index: Int) {
        app.feeds.get(source).position = index
        push(ViewerFragment.create(source, root = false))
    }

    /** "More from this creator/niche" from the viewer: always full screen, ◀ comes back. */
    fun openFeedViewer(source: FeedSource) {
        push(ViewerFragment.create(source, root = false))
    }

    fun openBrowse() = push(BrowseFragment())

    /** Menu → Browse: the current source's top level of tiles. */
    fun openNavigatorHome() {
        val p = app.providers[app.prefs.provider]
        if (!p.hasBrowse) { toast("${p.id.label} has nothing to browse"); return }
        openNavigator(p.id, "", "Browse ${p.id.label}")
    }

    /** One level of Menu → Browse. */
    fun openNavigator(provider: ProviderId, path: String, title: String) = push(NavFragment.create(provider, path, title))

    /** A Browse tile's media: always as a grid ("gallery"); OK on a tile opens it full screen. */
    fun openGallery(source: FeedSource) = push(GridFragment.create(source, root = false))

    fun openBackup() = push(BackupFragment())

    /** Menu → Source: the list of sources, on the main screen. */
    fun openSources() = push(SourcesFragment())

    fun goBack() {
        if (fm.backStackEntryCount > 0) fm.popBackStack() else showHome()
    }

    /** Swap the current feed screen between full-screen and grid, keeping position. */
    fun toggleViewMode() {
        val prefs = app.prefs
        prefs.gridView = !prefs.gridView
        closeMenu()
        val current = fm.findFragmentById(R.id.content)
        val (source, root) = when (current) {
            is ViewerFragment -> current.source to current.isRoot
            is GridFragment -> current.source to current.isRoot
            else -> { toast(if (prefs.gridView) "Grid view on" else "Full-screen view on"); return }
        }
        val replacement = feedFragment(source, root, viewer = !prefs.gridView)
        if (fm.backStackEntryCount == 0) {
            fm.beginTransaction().replace(R.id.content, replacement).commit()
        } else {
            // Swap the top back-stack entry so popping still lands on the right screen.
            fm.popBackStackImmediate()
            push(replacement)
        }
    }

    fun openMenu() {
        if (fm.findFragmentById(R.id.overlay) != null) return
        fm.beginTransaction()
            .add(R.id.overlay, MenuFragment(), MENU_TAG)
            .addToBackStack(MENU_TAG)
            .commit()
    }

    fun closeMenu() {
        if (fm.findFragmentByTag(MENU_TAG) != null) {
            fm.popBackStackImmediate(MENU_TAG, FragmentManager.POP_BACK_STACK_INCLUSIVE)
        }
    }

    /** Filters/sort/etc changed: reload every feed. */
    fun settingsChanged() {
        app.feeds.resetAll()
    }

    // ---- keys -------------------------------------------------------------------------------

    private var swallowPlayPauseUp = false

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        lastInteraction = android.os.SystemClock.elapsedRealtime()
        // Hold ⏯ anywhere = quick hide.
        if (event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && !locked && !blanked) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == QUICK_HIDE_REPEATS) {
                swallowPlayPauseUp = true
                quickHide()
                return true
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) return true
            if (event.action == KeyEvent.ACTION_UP && swallowPlayPauseUp) { swallowPlayPauseUp = false; return true }
        }
        if (blanked) {
            val ok = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER ||
                event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER || event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            if (event.action == KeyEvent.ACTION_UP) {
                if (ok) unblank() else if (event.keyCode == KeyEvent.KEYCODE_BACK) finish()
            }
            return true
        }
        val top = fm.findFragmentById(R.id.lock) ?: fm.findFragmentById(R.id.overlay) ?: fm.findFragmentById(R.id.content)
        if (top is KeyHandler && top.isResumed && top.onKey(event)) return true
        if (locked) return super.dispatchKeyEvent(event) // keypad focus navigation only
        if (event.keyCode == KeyEvent.KEYCODE_BACK && fm.backStackEntryCount == 0) {
            if (event.action == KeyEvent.ACTION_UP) {
                val now = System.currentTimeMillis()
                if (now - lastBackAt < 2500) finish() else {
                    lastBackAt = now
                    toast("Press back again to exit")
                }
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    // ---- updates ----------------------------------------------------------------------------

    private var updateBusy = false
    /** Downloaded APK waiting for the "install unknown apps" permission. */
    private var pendingInstall: File? = null

    /** On opening the app: look for a new build, at most every 6 hours. */
    private fun maybeCheckForUpdate() {
        val prefs = app.prefs
        if (!prefs.autoUpdateCheck || updateBusy || blanked) return
        val now = System.currentTimeMillis()
        if (now - prefs.lastUpdateCheck < 6 * 3_600_000L) return
        prefs.lastUpdateCheck = now
        checkForUpdate(manual = false)
    }

    /** [manual]: from the menu, so report "up to date" and errors, and ignore "skip". */
    fun checkForUpdate(manual: Boolean) {
        if (updateBusy) return
        updateBusy = true
        if (manual) toast("Checking for updates…")
        lifecycleScope.launch {
            try {
                val rel = app.updater.check()
                when {
                    rel == null -> if (manual) toast("Up to date (build ${app.updater.installedVersion})")
                    !manual && rel.versionCode == app.prefs.skippedVersion -> {}
                    locked || blanked -> {}
                    else -> offerUpdate(rel)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (manual) toast(e.message ?: "Couldn't check for updates")
            } finally {
                updateBusy = false
            }
        }
    }

    private fun offerUpdate(rel: Updater.Release) {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Update available")
            .setMessage("Build ${rel.versionCode} is out (you have build ${app.updater.installedVersion}).\n\n" +
                "It downloads now, then Fire TV asks you to confirm the install. Your favourites and settings are kept.")
            .setPositiveButton("Install") { _, _ -> downloadUpdate() }
            .setNegativeButton("Later", null)
            .setNeutralButton("Skip this build") { _, _ -> app.prefs.skippedVersion = rel.versionCode }
            .show()
    }

    private fun downloadUpdate() {
        if (updateBusy) return
        updateBusy = true
        stopPlayback()
        toast("Downloading update…")
        lifecycleScope.launch {
            try {
                val file = app.updater.download { pct -> toast("Downloading update… $pct%") }
                install(file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(e.message ?: "Update download failed")
            } finally {
                updateBusy = false
            }
        }
    }

    private fun install(file: File) {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            // First time: SurfWhack has to be allowed to install apps.
            pendingInstall = file
            toast("Allow SurfWhack to install apps, then press ◀ to come back")
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            } catch (e: ActivityNotFoundException) {
                pendingInstall = null
                AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Allow installs first")
                    .setMessage("On the Fire TV go to Settings → My Fire TV → Developer options → Install unknown apps, " +
                        "turn on SurfWhack, then choose Menu → Check for updates again.")
                    .setPositiveButton("OK", null)
                    .show()
            }
            return
        }
        pendingInstall = null
        val uri = if (Build.VERSION.SDK_INT >= 24) FileProvider.getUriForFile(this, "$packageName.updates", file)
        else Uri.fromFile(file.also { it.setReadable(true, false); it.parentFile?.setExecutable(true, false) })
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            toast("This device has no package installer")
        }
    }

    override fun onResume() {
        super.onResume()
        // Back from the "install unknown apps" screen.
        val file = pendingInstall ?: return
        if (Build.VERSION.SDK_INT >= 26 && packageManager.canRequestPackageInstalls() && file.exists()) install(file)
        else pendingInstall = null
    }

    // ---- toast ------------------------------------------------------------------------------

    private val hideToast = Runnable { toastView.visibility = View.GONE }

    fun toast(msg: String) {
        toastView.text = msg
        toastView.visibility = View.VISIBLE
        toastView.removeCallbacks(hideToast)
        toastView.postDelayed(hideToast, 2200)
    }

    companion object {
        private const val MENU_TAG = "menu"
        private const val STATE_LOCKED = "locked"
        /** Key-repeat count for "hold ⏯" (roughly a second). */
        private const val QUICK_HIDE_REPEATS = 8
    }
}
