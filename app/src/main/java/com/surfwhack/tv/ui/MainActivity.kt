package com.surfwhack.tv.ui

import android.os.Bundle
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
import androidx.media3.datasource.okhttp.OkHttpDataSource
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        toastView = findViewById(R.id.toast)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (savedInstanceState == null) showHome()
    }

    override fun onStart() {
        // Create the player before fragments start so they can attach to it straight away.
        if (player == null) {
            player = buildPlayer()
            playerListeners.toList().forEach { it(player) }
        }
        super.onStart()
    }

    override fun onStop() {
        super.onStop()
        player?.release()
        player = null
        playerListeners.toList().forEach { it(null) }
    }

    fun observePlayer(l: (ExoPlayer?) -> Unit) { playerListeners.add(l); l(player) }
    fun unobservePlayer(l: (ExoPlayer?) -> Unit) { playerListeners.remove(l) }

    @OptIn(UnstableApi::class)
    private fun buildPlayer(): ExoPlayer {
        val dataSource = OkHttpDataSource.Factory(app.http)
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
    fun openFeed(source: FeedSource) = push(feedFragment(source, root = false, viewer = !app.prefs.gridView))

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

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val top = fm.findFragmentById(R.id.overlay) ?: fm.findFragmentById(R.id.content)
        if (top is KeyHandler && top.isResumed && top.onKey(event)) return true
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
    }
}
