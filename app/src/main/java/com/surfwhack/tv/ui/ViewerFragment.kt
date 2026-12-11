package com.surfwhack.tv.ui

import android.app.AlertDialog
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.media3.common.MediaItem as ExoItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.imageLoader
import coil.load
import coil.memory.MemoryCache
import coil.request.Disposable
import coil.request.ImageRequest
import com.surfwhack.tv.R
import com.surfwhack.tv.data.BlockRule
import com.surfwhack.tv.data.Feed
import com.surfwhack.tv.data.FeedSource
import com.surfwhack.tv.data.Followable
import com.surfwhack.tv.data.MediaItem
import com.surfwhack.tv.data.MediaKind
import com.surfwhack.tv.data.ProviderId

/**
 * Full-screen, one-item-at-a-time viewer.
 *
 *  ▼ / ▲      next / previous
 *  ▶          more from this clip's creator
 *  ◀          menu (on the explore page) or back
 *  OK         actions (favourite, star, grid...)   hold OK = quick favourite
 *  ⏯ ⏪ ⏩      pause, seek
 */
@OptIn(UnstableApi::class)
class ViewerFragment : Fragment(), KeyHandler, Feed.Listener {

    val source: FeedSource by lazy { FeedSource.fromId(requireArguments().getString(ARG_SOURCE)!!) }
    val isRoot: Boolean by lazy { requireArguments().getBoolean(ARG_ROOT) }

    /** Kept after detaching, so a handler that closes this screen can still navigate. */
    private lateinit var main: MainActivity

    override fun onAttach(context: android.content.Context) {
        super.onAttach(context)
        main = context as MainActivity
    }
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
    private lateinit var actNiches: TextView
    private lateinit var actGrid: TextView
    private lateinit var actMute: TextView
    private lateinit var actAuto: TextView
    /** Auto-scroll reached the end of what is loaded; advance as soon as more arrives. */
    private var pendingAutoNext = false
    private lateinit var progress: ProgressBar
    private lateinit var counter: TextView
    private lateinit var badges: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private var shownKey: String? = null
    private var imageRequest: Disposable? = null
    private var centerLongPressed = false
    private var lastNavAt = 0L

    private val playerObserver: (ExoPlayer?) -> Unit = { p -> attachPlayer(p) }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            spinner.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
            // Current clip is playing: use the spare bandwidth to fetch the start of the next ones.
            if (state == Player.STATE_READY) preloadUpcoming()
            if (state == Player.STATE_ENDED && app.prefs.autoAdvance) autoNext()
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
        actAuto = view.findViewById(R.id.actAuto)
        progress = view.findViewById(R.id.progress)
        counter = view.findViewById(R.id.counter)
        badges = view.findViewById(R.id.badges)

        actFav.setOnClickListener { toggleFavourite() }
        actStar.setOnClickListener { toggleStar() }
        actSub.setOnClickListener { hideActions(); openCreator() }
        actNiches = view.findViewById(R.id.actNiches)
        actNiches.setOnClickListener { showNiches() }
        view.findViewById<View>(R.id.actHide).setOnClickListener { notInterested() }
        actGrid.setOnClickListener { hideActions(); main.toggleViewMode() }
        actMute.setOnClickListener { toggleMute() }
        actAuto.setOnClickListener {
            app.prefs.autoAdvance = !app.prefs.autoAdvance
            main.toast(if (app.prefs.autoAdvance) "⏭ Auto-scroll on: next item when this one ends" else "Auto-scroll off: clips loop")
            current()?.let { updateTexts(it) }
            applyAutoScroll()
        }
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
        if (pendingAutoNext && feed.position + 1 < feed.items.size) {
            pendingAutoNext = false
            if (app.prefs.autoAdvance) { move(+1); return }
        }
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
                feed.isLoading -> {
                    spinner.visibility = View.VISIBLE
                    feed.progress?.let { showMessage(it) } ?: run { message.visibility = View.GONE }
                }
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

    private val autoAdvanceRunnable = Runnable { if (app.prefs.autoAdvance && actions.visibility != View.VISIBLE) autoNext() }

    /** Auto-scroll step: next item, or wait for the next page at the end of what is loaded. */
    private fun autoNext() {
        if (feed.position + 1 < feed.items.size) move(+1)
        else if (!feed.endReached) { pendingAutoNext = true; feed.loadMore() }
    }

    /** Apply the auto-scroll setting to whatever is showing right now. */
    private fun applyAutoScroll() {
        if (view == null) return
        val auto = app.prefs.autoAdvance
        player?.let { p ->
            p.repeatMode = if (auto) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE
            if (auto && p.playbackState == Player.STATE_ENDED) autoNext()
        }
        handler.removeCallbacks(autoAdvanceRunnable)
        if (auto && current()?.kind == MediaKind.IMAGE && actions.visibility != View.VISIBLE) {
            handler.postDelayed(autoAdvanceRunnable, app.prefs.imageSeconds * 1000L)
        }
    }

    private fun creatorOf(item: MediaItem) = item.creatorFollowable

    private fun updateTexts(item: MediaItem) {
        val following = item.canFollowCreator && app.prefs.isFollowed(creatorOf(item))
        val fourChan = item.provider == ProviderId.FOURCHAN
        subText.text = buildString {
            append(item.creatorDisplay)
            if (item.replies > 0) append("   ·   💬 ").append(item.replies).append(if (item.replies == 1) " reply" else " replies")
            if (following) append("  ★")
            if (item.niches.isNotEmpty() && !fourChan) append("   ·   ").append(item.niches.take(3).joinToString(", ") { item.groupName(it) })
            if (item.kind == MediaKind.VIDEO) {
                if (item.durationSec > 0) append("   ·   ").append(formatDuration(item.durationSec))
                if (!item.hasAudio) append("   ·   no sound")
            } else append("   ·   IMAGE")
        }
        titleText.text = item.title
        titleText.visibility = if (item.title.isBlank()) View.GONE else View.VISIBLE
        val onThisCreator = isCreatorFeed(item)
        hint.text = buildString {
            append("▼ next   ▲ previous")
            if (!onThisCreator) append("   ▶ ").append(item.moreLabel.replaceFirstChar { it.lowercase() })
            append(if (isRoot) "   ◀ menu" else "   ◀ back")
            append("   OK actions")
        }
        counter.text = "${feed.title}   ${feed.position + 1} / ${feed.items.size}${if (feed.endReached) "" else "+"}"
        badges.text = if (app.prefs.isFavourite(item)) "♥" else ""
        actFav.text = if (app.prefs.isFavourite(item)) "♥ Unfavourite" else "♡ Favourite"
        actStar.text = if (following) "★ Unfollow ${item.creatorDisplay}" else "☆ Follow ${item.creatorDisplay}"
        actStar.visibility = if (item.canFollowCreator) View.VISIBLE else View.GONE
        actSub.text = item.moreLabel
        actNiches.text = app.providers[item.provider].groupButtonLabel(item.niches.firstOrNull().orEmpty())
        actSub.visibility = if (onThisCreator) View.GONE else View.VISIBLE
        actNiches.visibility = if (item.niches.isEmpty()) View.GONE else View.VISIBLE
        actGrid.text = "▦ Grid view"
        actMute.text = if (app.prefs.muted) "🔊 Unmute" else "🔇 Mute"
        actMute.visibility = if (item.kind == MediaKind.VIDEO && item.hasAudio) View.VISIBLE else View.GONE
        actAuto.text = if (app.prefs.autoAdvance) "⏭ Auto-scroll: On" else "⏭ Auto-scroll: Off"
        flashInfo()
    }

    private fun isCreatorFeed(item: MediaItem): Boolean {
        val s = source
        return s is FeedSource.Creator && s.provider == item.provider && s.username.equals(item.creator, true)
    }

    private fun formatDuration(sec: Float): String {
        val t = sec.toInt()
        return "%d:%02d".format(t / 60, t % 60)
    }

    // --- media -------------------------------------------------------------------------------

    private fun applyScaling() {
        val fill = app.prefs.fillScreen
        playerView.resizeMode = if (fill) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
        image.scaleType = if (fill) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
    }

    /** Fetching a detail page for the item on screen. */
    private var resolveJob: Job? = null

    private fun stopMedia() {
        resolveJob?.cancel()
        resolveJob = null
        imageRequest?.dispose()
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

    private fun loadMedia(listed: MediaItem) {
        if (view == null) return
        var item = listed
        if (item.needsResolve) {
            // An extension item whose media URL is on its own page: fetch that first.
            val provider = app.providers[item.provider]
            val ready = provider.resolvedNow(item)
            if (ready == null) {
                stopMedia()
                showThumb(item)
                spinner.visibility = View.VISIBLE
                resolveJob = viewLifecycleOwner.lifecycleScope.launch {
                    val result = try {
                        provider.resolve(item)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (current()?.key == item.key) {
                            spinner.visibility = View.GONE
                            showMessage("${e.message ?: "Couldn't open this"}\n▼ for next")
                        }
                        return@launch
                    }
                    resolveJob = null
                    if (current()?.key == item.key) loadMedia(result)
                }
                return
            }
            item = ready
        }
        stopMedia()
        applyScaling()
        app.preloader.cancel() // don't compete with the clip we're about to play
        preloadedFor = null
        app.history.markWatched(item)
        if (source != FeedSource.History) app.prefs.lastSourceId = source.id
        when (item.kind) {
            MediaKind.IMAGE -> {
                spinner.visibility = View.VISIBLE
                imageRequest = image.load(if (app.prefs.preferHd) item.hdUrl else item.sdUrl) {
                    size(SCREEN_W, SCREEN_H)
                    if (item.thumb.isNotEmpty()) placeholderMemoryCacheKey(MemoryCache.Key(item.thumb))
                    listener(
                        onSuccess = { _, _ -> spinner.visibility = View.GONE },
                        onError = { _, _ -> spinner.visibility = View.GONE; showMessage("Couldn't load this image.\n▼ for next") },
                    )
                }
                if (app.prefs.autoAdvance) handler.postDelayed(autoAdvanceRunnable, app.prefs.imageSeconds * 1000L)
                preloadUpcoming()
            }
            MediaKind.VIDEO -> {
                showThumb(item)
                playVideo(item, if (app.prefs.preferHd) item.hdUrl else item.sdUrl)
            }
        }
        prefetchAround(feed.position)
    }

    private var preloadedFor: String? = null

    /** Start downloading the first seconds of the next two videos (once per shown item). */
    private fun preloadUpcoming() {
        val key = current()?.key ?: return
        if (preloadedFor == key) return
        preloadedFor = key
        val hd = app.prefs.preferHd
        val upcoming = feed.items.drop(feed.position + 1)
        // Detail pages for the next item, so it's ready when ▼ is pressed.
        upcoming.firstOrNull()?.takeIf { it.needsResolve }?.let { next ->
            val provider = app.providers[next.provider]
            if (provider.resolvedNow(next) == null) app.appScope.launch { runCatching { provider.resolve(next) } }
        }
        val urls = upcoming.asSequence()
            .map { if (it.needsResolve) app.providers[it.provider].resolvedNow(it) ?: it else it }
            .filter { it.kind == MediaKind.VIDEO && !it.needsResolve }
            .take(2)
            .map { if (hd) it.hdUrl else it.sdUrl }
            .toList()
        app.preloader.preload(urls)
    }

    /** "Not interested": hide this creator, a niche or a tag everywhere. */
    private fun notInterested() {
        val item = current() ?: return
        val rules = buildList {
            if (item.creator.isNotEmpty()) add(BlockRule(BlockRule.Type.CREATOR, item.creator, item.provider))
            item.niches.forEach { add(BlockRule(BlockRule.Type.NICHE, it, item.provider)) }
            item.tags.take(10).forEach { add(BlockRule(BlockRule.Type.TAG, it, item.provider)) }
        }
        if (rules.isEmpty()) return
        AlertDialog.Builder(requireContext(), android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Hide everything from…")
            .setItems(rules.map { "🚫  " + it.display }.toTypedArray()) { _, which ->
                val rule = rules[which]
                app.prefs.addBlock(rule)
                main.toast("Hidden: ${rule.display}  (Menu → Hidden to undo)")
                hideActions()
                // Never leave a hidden creator followed.
                if (rule.type == BlockRule.Type.CREATOR && app.prefs.isFollowed(creatorOf(item))) app.prefs.toggleFollow(creatorOf(item))
                // Drops matching clips from every loaded feed; this screen then shows the next one.
                app.feeds.removeEverywhere(rule::matches)
                if (source.isLocal) move(+1)
            }
            .show()
    }

    @OptIn(UnstableApi::class)
    private fun playVideo(item: MediaItem, url: String) {
        val p = player ?: return
        val builder = ExoItem.Builder().setUri(url).setMediaId(item.key)
        if (url.substringBefore('?').endsWith(".mp4")) builder.setMimeType(MimeTypes.VIDEO_MP4)
        else if (url.substringBefore('?').endsWith(".webm")) builder.setMimeType(MimeTypes.VIDEO_WEBM)
        playerView.visibility = View.VISIBLE
        p.repeatMode = if (app.prefs.autoAdvance) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE
        p.volume = if (app.prefs.muted || !item.hasAudio) 0f else 1f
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
            val full = (if (app.prefs.preferHd) it.hdUrl else it.sdUrl).takeUnless { _ -> it.needsResolve }.orEmpty()
            val url = if (it.kind == MediaKind.IMAGE && i <= index + 2) full else it.thumb
            if (url.isEmpty()) continue
            val req = ImageRequest.Builder(ctx).data(url).apply {
                if (url == full) size(SCREEN_W, SCREEN_H) else size(480, 480)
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
        applyAutoScroll() // restart the image timer that the action bar paused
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
        if (!item.canFollowCreator) return
        val now = app.prefs.toggleFollow(creatorOf(item))
        main.toast(if (now) "★ Following ${item.creatorDisplay}" else "Unfollowed ${item.creatorDisplay}")
        updateTexts(item)
        followChanged()
    }

    /** The following-only explore feed depends on the follow list; refresh it if we're not on it. */
    private fun followChanged() {
        if (app.prefs.followingOnly && !(isRoot && source == FeedSource.Explore)) app.feeds.reset(FeedSource.Explore)
    }

    /** Lists the clip's niches: pick one to open it or follow it. */
    private fun showNiches() {
        val item = current() ?: return
        val niches = item.niches.map { item.groupFollowable(it) }
        AlertDialog.Builder(requireContext(), android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(app.providers[item.provider].groupDialogTitle)
            .setItems(niches.map { (if (app.prefs.isFollowed(it)) "★ " else "") + it.name }.toTypedArray()) { _, which ->
                val n = niches[which]
                val following = app.prefs.isFollowed(n)
                AlertDialog.Builder(requireContext(), android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle(n.name)
                    .setItems(arrayOf("Open ${n.name}", if (following) "★ Unfollow" else "☆ Follow")) { _, w ->
                        if (w == 0) { hideActions(); main.openFeedViewer(n.source) }
                        else {
                            val now = app.prefs.toggleFollow(n)
                            main.toast(if (now) "★ Following ${n.name}" else "Unfollowed ${n.name}")
                            followChanged()
                        }
                    }
                    .show()
            }
            .show()
    }

    private fun toggleMute() {
        app.prefs.muted = !app.prefs.muted
        val item = current()
        player?.volume = if (app.prefs.muted || item?.hasAudio == false) 0f else 1f
        item?.let { updateTexts(it) }
    }

    private fun openCreator() {
        val item = current() ?: return
        if (item.creator.isEmpty()) return
        if (isCreatorFeed(item)) {
            main.toast("Already showing ${if (item.provider == ProviderId.FOURCHAN) "this thread" else item.creatorDisplay}")
            return
        }
        main.openFeedViewer(item.creatorSource)
    }

    private fun togglePause() {
        val p = player ?: return
        if (p.mediaItemCount == 0) return
        p.playWhenReady = !p.playWhenReady
        main.toast(if (p.playWhenReady) "▶ Playing" else "⏸ Paused")
    }

    override fun restoreFocus() {
        if (view == null) return
        applyScaling() // "Fill screen" may have changed in the menu
        applyAutoScroll()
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
                if (down && event.repeatCount == 0) openCreator(); return true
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

        fun create(source: FeedSource, root: Boolean) = ViewerFragment().apply {
            arguments = bundleOf(ARG_SOURCE to source.id, ARG_ROOT to root)
        }
    }
}
