package com.surfwhack.tv.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem as ExoItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.imageLoader
import coil.load
import coil.memory.MemoryCache
import coil.request.Disposable
import coil.request.ImageRequest
import com.surfwhack.tv.R
import com.surfwhack.tv.data.Feed
import com.surfwhack.tv.data.FeedSource
import com.surfwhack.tv.data.MediaItem
import com.surfwhack.tv.data.MediaKind
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Full-screen, one-item-at-a-time viewer.
 *
 *  ▼ / ▲      next / previous
 *  ▶          more from this item's subreddit
 *  ◀          menu (on the explore page) or back
 *  OK         actions (favourite, star, grid...)   hold OK = quick favourite
 *  ⏯ ⏪ ⏩      pause, seek
 */
@OptIn(UnstableApi::class)
class ViewerFragment : Fragment(), KeyHandler, Feed.Listener {

    val source: FeedSource by lazy { FeedSource.fromId(requireArguments().getString(ARG_SOURCE)!!) }
    val isRoot: Boolean by lazy { requireArguments().getBoolean(ARG_ROOT) }

    private val main get() = requireActivity() as MainActivity
    private val app get() = main.app
    private lateinit var feed: Feed

    private lateinit var image: ImageView
    private lateinit var playerView: PlayerView
    private lateinit var spinner: ProgressBar
    private lateinit var message: TextView
    private lateinit var info: View
    private lateinit var subText: TextView
    private lateinit var titleText: TextView
    private lateinit var hint: TextView
    private lateinit var actions: ViewGroup
    private lateinit var actFav: TextView
    private lateinit var actStar: TextView
    private lateinit var actSub: TextView
    private lateinit var actGrid: TextView
    private lateinit var actMute: TextView
    private lateinit var progress: ProgressBar
    private lateinit var counter: TextView
    private lateinit var badges: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private var shownKey: String? = null
    private var imageRequest: Disposable? = null
    private var resolveJob: Job? = null
    private var centerLongPressed = false
    private var lastNavAt = 0L

    private val playerObserver: (ExoPlayer?) -> Unit = { p -> attachPlayer(p) }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            spinner.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            if (state == Player.STATE_ENDED && app.prefs.autoAdvance) move(+1)
        }

        override fun onRenderedFirstFrame() {
            // Video is drawing: drop the placeholder still underneath it.
            image.setImageDrawable(null)
        }

        override fun onPlayerError(error: PlaybackException) {
            spinner.visibility = View.GONE
            showMessage("Couldn't play this video (${error.errorCodeName}).\n▼ for next")
        }
    }

    // --- lifecycle ---------------------------------------------------------------------------

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_viewer, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        image = view.findViewById(R.id.image)
        playerView = view.findViewById(R.id.player)
        spinner = view.findViewById(R.id.spinner)
        message = view.findViewById(R.id.message)
        info = view.findViewById(R.id.info)
        subText = view.findViewById(R.id.sub)
        titleText = view.findViewById(R.id.title)
        hint = view.findViewById(R.id.hint)
        actions = view.findViewById(R.id.actions)
        actFav = view.findViewById(R.id.actFav)
        actStar = view.findViewById(R.id.actStar)
        actSub = view.findViewById(R.id.actSub)
        actGrid = view.findViewById(R.id.actGrid)
        actMute = view.findViewById(R.id.actMute)
        progress = view.findViewById(R.id.progress)
        counter = view.findViewById(R.id.counter)
        badges = view.findViewById(R.id.badges)

        actFav.setOnClickListener { toggleFavourite() }
        actStar.setOnClickListener { toggleStar() }
        actSub.setOnClickListener { hideActions(); openSubreddit() }
        actGrid.setOnClickListener { hideActions(); main.toggleViewMode() }
        actMute.setOnClickListener { toggleMute() }
        view.findViewById<View>(R.id.actMenu).setOnClickListener { hideActions(); main.openMenu() }

        feed = app.feeds.get(source)
    }

    override fun onStart() {
        super.onStart()
        feed.addListener(this)
        main.observePlayer(playerObserver)
        shownKey = null
        showCurrent(immediate = true)
        view?.requestFocus()
    }

    override fun onStop() {
        super.onStop()
        feed.removeListener(this)
        main.unobservePlayer(playerObserver)
        attachPlayer(null)
        handler.removeCallbacksAndMessages(null)
        imageRequest?.dispose()
        resolveJob?.cancel()
    }

    private fun attachPlayer(p: ExoPlayer?) {
        if (p === player) return
        player?.let {
            it.removeListener(playerListener)
            it.stop()
            it.clearMediaItems()
        }
        playerView.player = null
        player = p
        if (p != null) {
            p.addListener(playerListener)
            playerView.player = p
            shownKey = null
            if (isResumedOrStarted()) showCurrent(immediate = true)
        }
    }

    private fun isResumedOrStarted() = view != null && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)

    // --- feed --------------------------------------------------------------------------------

    override fun onFeedChanged(feed: Feed) {
        if (view == null) return
        if (feed.items.isEmpty()) {
            shownKey = null
        }
        showCurrent(immediate = true)
    }

    private fun current(): MediaItem? = feed.items.getOrNull(feed.position)

    private fun move(delta: Int) {
        if (feed.items.isEmpty()) return
        val target = feed.position + delta
        if (target < 0) { main.toast("This is the first one"); return }
        if (target >= feed.items.size) {
            feed.loadMore()
            main.toast(if (feed.endReached) "That's everything" else "Loading more…")
            return
        }
        val now = System.currentTimeMillis()
        val rapid = now - lastNavAt < 250
        lastNavAt = now
        feed.position = target
        showCurrent(immediate = !rapid)
    }

    /**
     * Updates the text immediately; loads the actual media straight away or, while the
     * user is holding ▼/▲, only once they pause (so we don't start a decode per item).
     */
    private fun showCurrent(immediate: Boolean) {
        if (view == null) return
        val item = current()
        if (item == null) {
            stopMedia()
            info.visibility = View.GONE
            counter.text = ""
            badges.text = ""
            when {
                feed.isLoading -> { spinner.visibility = View.VISIBLE; message.visibility = View.GONE }
                feed.error != null -> showMessage(feed.error!! + if (source != FeedSource.Favourites && !feed.endReached) "\n\nPress OK to retry" else "")
                else -> showMessage("Nothing here.")
            }
            return
        }
        feed.ensureAhead(feed.position)
        message.visibility = View.GONE
        info.visibility = View.VISIBLE
        updateTexts(item)
        if (item.key == shownKey) return
        shownKey = item.key
        handler.removeCallbacks(loadRunnable)
        handler.removeCallbacks(autoAdvanceRunnable)
        if (immediate) loadRunnable.run() else {
            // Show the small thumbnail right away, full media when scrolling settles.
            stopMedia()
            showThumb(item)
            handler.postDelayed(loadRunnable, 300)
        }
    }

    private val loadRunnable = Runnable { current()?.let { loadMedia(it) } }

    private val autoAdvanceRunnable = Runnable { if (app.prefs.autoAdvance && actions.visibility != View.VISIBLE) move(+1) }

    private fun updateTexts(item: MediaItem) {
        subText.text = buildString {
            append("r/").append(item.subreddit)
            if (app.prefs.isStarred(item.subreddit)) append("  ★")
            append("   ·   u/").append(item.author)
            if (item.kind == MediaKind.VIDEO) append(if (item.silent) "   ·   GIF" else "   ·   VIDEO")
            if (item.redgifsId != null) append(" (redgifs)")
        }
        titleText.text = item.title
        val onThisSub = source is FeedSource.Subreddit && (source as FeedSource.Subreddit).name.equals(item.subreddit, true)
        hint.text = buildString {
            append("▼ next   ▲ previous")
            if (!onThisSub) append("   ▶ more from r/").append(item.subreddit)
            append(if (isRoot) "   ◀ menu" else "   ◀ back")
            append("   OK actions")
        }
        counter.text = "${feed.title}   ${feed.position + 1} / ${feed.items.size}${if (feed.endReached) "" else "+"}"
        badges.text = if (app.prefs.isFavourite(item)) "♥" else ""
        actFav.text = if (app.prefs.isFavourite(item)) "♥ Unfavourite" else "♡ Favourite"
        actStar.text = if (app.prefs.isStarred(item.subreddit)) "★ Unstar r/${item.subreddit}" else "☆ Star r/${item.subreddit}"
        actSub.text = "More from r/${item.subreddit}"
        actSub.visibility = if (onThisSub) View.GONE else View.VISIBLE
        actGrid.text = "▦ Grid view"
        actMute.text = if (app.prefs.muted) "🔊 Unmute" else "🔇 Mute"
        actMute.visibility = if (item.kind == MediaKind.VIDEO && !item.silent) View.VISIBLE else View.GONE
        flashInfo()
    }

    // --- media -------------------------------------------------------------------------------

    private fun stopMedia() {
        imageRequest?.dispose()
        resolveJob?.cancel()
        player?.let { it.stop(); it.clearMediaItems() }
        playerView.visibility = View.GONE
        progress.visibility = View.GONE
        spinner.visibility = View.GONE
        handler.removeCallbacks(progressRunnable)
    }

    private fun showThumb(item: MediaItem) {
        imageRequest?.dispose()
        if (item.thumb.isEmpty()) { image.setImageDrawable(null); return }
        imageRequest = image.load(item.thumb) {
            size(480, 480)
            allowHardware(true)
        }
    }

    private fun loadMedia(item: MediaItem) {
        if (view == null) return
        stopMedia()
        when (item.kind) {
            MediaKind.IMAGE -> {
                spinner.visibility = View.VISIBLE
                imageRequest = image.load(item.url) {
                    size(SCREEN_W, SCREEN_H)
                    if (item.thumb.isNotEmpty()) placeholderMemoryCacheKey(MemoryCache.Key(item.thumb))
                    listener(
                        onSuccess = { _, _ -> spinner.visibility = View.GONE },
                        onError = { _, _ -> spinner.visibility = View.GONE; showMessage("Couldn't load this image.\n▼ for next") },
                    )
                }
                if (app.prefs.autoAdvance) handler.postDelayed(autoAdvanceRunnable, IMAGE_SECONDS * 1000L)
            }
            MediaKind.VIDEO -> {
                showThumb(item)
                val rg = item.redgifsId
                if (rg != null) {
                    spinner.visibility = View.VISIBLE
                    resolveJob = viewLifecycleOwner.lifecycleScope.launch {
                        try {
                            val url = app.redgifs.resolve(rg)
                            if (current()?.key == item.key) playVideo(item, url)
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            if (current()?.key == item.key) {
                                spinner.visibility = View.GONE
                                showMessage("${e.message ?: "Redgifs error"}\n▼ for next")
                            }
                        }
                    }
                } else {
                    playVideo(item, item.url)
                }
            }
        }
        prefetchAround(feed.position)
    }

    @OptIn(UnstableApi::class)
    private fun playVideo(item: MediaItem, url: String) {
        val p = player ?: return
        val builder = ExoItem.Builder().setUri(url).setMediaId(item.key)
        if (url.substringBefore('?').endsWith(".m3u8")) builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        else if (url.substringBefore('?').endsWith(".mp4")) builder.setMimeType(MimeTypes.VIDEO_MP4)
        playerView.visibility = View.VISIBLE
        p.repeatMode = if (app.prefs.autoAdvance) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE
        p.volume = if (app.prefs.muted || item.silent) 0f else 1f
        p.setMediaItem(builder.build())
        p.prepare()
        p.playWhenReady = true
        progress.visibility = View.VISIBLE
        progress.progress = 0
        handler.removeCallbacks(progressRunnable)
        handler.post(progressRunnable)
    }

    private val progressRunnable = object : Runnable {
        override fun run() {
            val p = player ?: return
            val dur = p.duration
            if (dur > 0) progress.progress = ((p.currentPosition * 1000) / dur).toInt()
            handler.postDelayed(this, 500)
        }
    }

    /** Warm the image cache for what's coming next so ▼ feels instant. */
    private fun prefetchAround(index: Int) {
        val ctx = context ?: return
        val loader = ctx.imageLoader
        for (i in index + 1..index + 3) {
            val it = feed.items.getOrNull(i) ?: break
            val url = if (it.kind == MediaKind.IMAGE && i <= index + 2) it.url else it.thumb
            if (url.isEmpty()) continue
            val req = ImageRequest.Builder(ctx).data(url).apply {
                if (url == it.url) size(SCREEN_W, SCREEN_H) else size(480, 480)
            }.build()
            loader.enqueue(req)
        }
        feed.items.getOrNull(index - 1)?.thumb?.takeIf { it.isNotEmpty() }?.let {
            loader.enqueue(ImageRequest.Builder(ctx).data(it).size(480, 480).build())
        }
    }

    private fun showMessage(text: String) {
        message.text = text
        message.visibility = View.VISIBLE
    }

    // --- overlay -----------------------------------------------------------------------------

    private val fadeInfo = Runnable {
        if (actions.visibility != View.VISIBLE) info.animate().alpha(0f).setDuration(400).start()
        counter.animate().alpha(0f).setDuration(400).start()
    }

    private fun flashInfo() {
        info.animate().cancel(); counter.animate().cancel()
        info.alpha = 1f; counter.alpha = 1f
        handler.removeCallbacks(fadeInfo)
        handler.postDelayed(fadeInfo, 4000)
    }

    private fun showActions() {
        if (current() == null) return
        actions.visibility = View.VISIBLE
        flashInfo()
        handler.removeCallbacks(fadeInfo)
        handler.removeCallbacks(autoAdvanceRunnable)
        actFav.requestFocus()
    }

    private fun hideActions() {
        actions.visibility = View.GONE
        view?.requestFocus()
        flashInfo()
    }

    // --- actions -----------------------------------------------------------------------------

    private fun toggleFavourite() {
        val item = current() ?: return
        val now = app.prefs.toggleFavourite(item)
        main.toast(if (now) "♥ Added to favourites" else "Removed from favourites")
        updateTexts(item)
    }

    private fun toggleStar() {
        val item = current() ?: return
        val now = app.prefs.toggleStar(item.subreddit)
        main.toast(if (now) "★ Starred r/${item.subreddit}" else "Unstarred r/${item.subreddit}")
        updateTexts(item)
        // The starred-only explore feed depends on this list; refresh it if we're not on it.
        if (app.prefs.starredOnly && !(isRoot && source == FeedSource.Explore)) app.feeds.reset(FeedSource.Explore)
    }

    private fun toggleMute() {
        app.prefs.muted = !app.prefs.muted
        val item = current()
        player?.volume = if (app.prefs.muted || item?.silent == true) 0f else 1f
        item?.let { updateTexts(it) }
    }

    private fun openSubreddit() {
        val item = current() ?: return
        val s = source
        if (s is FeedSource.Subreddit && s.name.equals(item.subreddit, true)) {
            main.toast("Already showing r/${item.subreddit}")
            return
        }
        main.openSubreddit(item.subreddit)
    }

    private fun togglePause() {
        val p = player ?: return
        if (p.mediaItemCount == 0) return
        p.playWhenReady = !p.playWhenReady
        main.toast(if (p.playWhenReady) "▶ Playing" else "⏸ Paused")
    }

    override fun restoreFocus() {
        if (actions.visibility == View.VISIBLE) actFav.requestFocus() else view?.requestFocus()
    }

    // --- keys --------------------------------------------------------------------------------

    override fun onKey(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        if (actions.visibility == View.VISIBLE) {
            return when (event.keyCode) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_UP -> { if (!down) hideActions(); true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { if (down) { hideActions(); move(+1) }; true }
                else -> false // let focus move between the buttons, OK clicks them
            }
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> {
                if (down) move(+1); return true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> {
                if (down) move(-1); return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (down && event.repeatCount == 0) openSubreddit(); return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (down && event.repeatCount == 0) { if (isRoot) main.openMenu() else main.goBack() }
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (down) {
                    if (event.repeatCount == 0) centerLongPressed = false
                    else if (event.repeatCount >= 3 && !centerLongPressed) {
                        centerLongPressed = true
                        toggleFavourite()
                    }
                } else if (!centerLongPressed) {
                    if (current() == null) feed.retry() else showActions()
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (down && event.repeatCount == 0) togglePause(); return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (down) player?.let { it.seekTo(it.currentPosition + 10_000) }; return true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (down) player?.let { it.seekTo((it.currentPosition - 10_000).coerceAtLeast(0)) }; return true
            }
            KeyEvent.KEYCODE_MENU -> {
                if (down && event.repeatCount == 0) main.openMenu(); return true
            }
        }
        return false
    }

    companion object {
        private const val ARG_SOURCE = "source"
        private const val ARG_ROOT = "root"
        private const val SCREEN_W = 1920
        private const val SCREEN_H = 1080
        private const val IMAGE_SECONDS = 7

        fun create(source: FeedSource, root: Boolean) = ViewerFragment().apply {
            arguments = bundleOf(ARG_SOURCE to source.id, ARG_ROOT to root)
        }
    }
}
