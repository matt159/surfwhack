package com.surfwhack.tv.ui

import android.app.AlertDialog
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import com.surfwhack.tv.R
import com.surfwhack.tv.data.BlockRule
import com.surfwhack.tv.data.Feed
import com.surfwhack.tv.data.FeedSource
import com.surfwhack.tv.data.Followable
import com.surfwhack.tv.data.nicheName
import com.surfwhack.tv.data.MediaItem
import com.surfwhack.tv.data.MediaKind

/** Grid of thumbnails for a feed. OK opens full-screen; hold OK / ☰ for actions. */
class GridFragment : Fragment(), KeyHandler, Feed.Listener {

    val source: FeedSource by lazy { FeedSource.fromId(requireArguments().getString(ARG_SOURCE)!!) }
    val isRoot: Boolean by lazy { requireArguments().getBoolean(ARG_ROOT) }

    private val main get() = requireActivity() as MainActivity
    private val app get() = main.app
    private lateinit var feed: Feed

    private lateinit var grid: RecyclerView
    private lateinit var heading: TextView
    private lateinit var message: TextView
    private lateinit var spinner: ProgressBar
    private val adapter = TileAdapter()
    private var shownCount = 0
    private var shownVersion = -1

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_grid, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        grid = view.findViewById(R.id.grid)
        heading = view.findViewById(R.id.heading)
        message = view.findViewById(R.id.message)
        spinner = view.findViewById(R.id.spinner)
        feed = app.feeds.get(source)

        grid.layoutManager = GridLayoutManager(requireContext(), SPAN)
        grid.adapter = adapter
        grid.setHasFixedSize(true)
        grid.setItemViewCacheSize(SPAN * 2)
        grid.itemAnimator = null
        message.setOnClickListener { feed.retry() }
    }

    override fun onStart() {
        super.onStart()
        feed.addListener(this)
        shownCount = feed.items.size
        shownVersion = feed.structureVersion
        adapter.notifyDataSetChanged()
        render()
        focusPosition(feed.position)
    }

    override fun onStop() {
        super.onStop()
        feed.removeListener(this)
    }

    override fun onFeedChanged(feed: Feed) {
        if (view == null) return
        val newCount = feed.items.size
        when {
            feed.structureVersion != shownVersion -> adapter.notifyDataSetChanged()
            newCount > shownCount -> adapter.notifyItemRangeInserted(shownCount, newCount - shownCount)
            newCount != shownCount -> adapter.notifyDataSetChanged()
        }
        shownCount = newCount
        shownVersion = feed.structureVersion
        render()
        if (newCount > 0 && grid.focusedChild == null && !grid.hasFocus()) focusPosition(feed.position)
    }

    private fun render() {
        heading.text = feed.title + if (feed.items.isNotEmpty()) "  ·  ${feed.items.size}${if (feed.endReached) "" else "+"}" else ""
        spinner.visibility = if (feed.isLoading) View.VISIBLE else View.GONE
        if (feed.items.isEmpty() && !feed.isLoading) {
            message.text = (feed.error ?: "Nothing here.") +
                if (source != FeedSource.Favourites && feed.error != null) "\n\nPress OK to retry" else ""
            message.visibility = View.VISIBLE
            message.requestFocus()
        } else {
            message.visibility = View.GONE
        }
    }

    private fun focusPosition(pos: Int) {
        if (feed.items.isEmpty()) return
        val p = pos.coerceIn(0, feed.items.size - 1)
        grid.scrollToPosition(p)
        grid.post {
            grid.findViewHolderForAdapterPosition(p)?.itemView?.requestFocus()
                ?: grid.getChildAt(0)?.requestFocus()
        }
    }

    private fun focusedPosition(): Int {
        val child = grid.focusedChild ?: return RecyclerView.NO_POSITION
        return grid.getChildAdapterPosition(child)
    }

    private fun showActions(pos: Int) {
        val item = feed.items.getOrNull(pos) ?: return
        val prefs = app.prefs
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        labels += if (prefs.isFavourite(item)) "♥ Unfavourite" else "♡ Favourite"
        actions += {
            val now = prefs.toggleFavourite(item)
            main.toast(if (now) "♥ Added to favourites" else "Removed from favourites")
            adapter.notifyItemChanged(pos)
        }
        val creator = Followable(Followable.Type.CREATOR, item.creator, item.creator)
        labels += if (prefs.isFollowed(creator)) "★ Unfollow @${item.creator}" else "☆ Follow @${item.creator}"
        actions += {
            val now = prefs.toggleFollow(creator)
            main.toast(if (now) "★ Following @${item.creator}" else "Unfollowed @${item.creator}")
            if (prefs.followingOnly && !(isRoot && source == FeedSource.Explore)) app.feeds.reset(FeedSource.Explore)
        }
        val s = source
        if (!(s is FeedSource.Creator && s.username.equals(item.creator, true))) {
            labels += "More from @${item.creator}"
            actions += { feed.position = pos; main.openFeedViewer(FeedSource.Creator(item.creator)) }
        }
        item.niches.take(4).forEach { n ->
            if (!(s is FeedSource.Niche && s.nicheId == n)) {
                labels += "# ${nicheName(n)}"
                actions += { feed.position = pos; main.openFeed(FeedSource.Niche(n, nicheName(n))) }
            }
        }
        if (item.creator.isNotEmpty() && !source.isLocal) {
            labels += "🚫 Hide @${item.creator}"
            actions += {
                val rule = BlockRule(BlockRule.Type.CREATOR, item.creator)
                prefs.addBlock(rule)
                if (prefs.isFollowed(creator)) prefs.toggleFollow(creator)
                main.toast("Hidden: ${rule.display}  (Menu → Hidden to undo)")
                app.feeds.removeEverywhere(rule::matches)
            }
        }
        labels += "⛶ Full-screen view"
        actions += { feed.position = pos; main.toggleViewMode() }
        labels += "☰ Menu"
        actions += { main.openMenu() }
        AlertDialog.Builder(requireContext(), android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(item.title.take(120))
            .setItems(labels.toTypedArray()) { d, which -> d.dismiss(); actions[which]() }
            .show()
    }

    override fun restoreFocus() {
        if (view != null) focusPosition(feed.position)
    }

    override fun onKey(event: KeyEvent): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                val pos = focusedPosition()
                val atLeftEdge = pos == RecyclerView.NO_POSITION || pos % SPAN == 0
                if (atLeftEdge) {
                    if (down && event.repeatCount == 0) { if (isRoot) main.openMenu() else main.goBack() }
                    return true
                }
            }
            KeyEvent.KEYCODE_MENU -> {
                if (down && event.repeatCount == 0) {
                    val pos = focusedPosition()
                    if (pos != RecyclerView.NO_POSITION) showActions(pos) else main.openMenu()
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                // Load ahead as the user scrolls down.
                val pos = focusedPosition()
                if (down && pos != RecyclerView.NO_POSITION) {
                    feed.ensureAhead(pos, SPAN * 4)
                    // Hold on the last row while the next page arrives, instead of focus escaping.
                    if (pos + SPAN >= feed.items.size && (pos / SPAN) == (feed.items.size - 1) / SPAN) {
                        if (!feed.endReached) feed.loadMore()
                        return true
                    }
                }
            }
        }
        return false
    }

    private inner class TileAdapter : RecyclerView.Adapter<TileHolder>() {
        init { setHasStableIds(true) }

        override fun getItemCount() = shownCount
        override fun getItemId(position: Int) = feed.items[position].key.hashCode().toLong()

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TileHolder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_tile, parent, false)
            val usable = parent.width - parent.paddingLeft - parent.paddingRight
            val w = if (usable > 0) usable / SPAN else 360
            v.layoutParams.height = (w * 1.3f).toInt() // clips are mostly portrait
            return TileHolder(v)
        }

        override fun onBindViewHolder(holder: TileHolder, position: Int) {
            val item = feed.items[position]
            holder.bind(item)
            holder.itemView.setOnClickListener {
                feed.position = holder.bindingAdapterPosition
                main.openViewer(source, holder.bindingAdapterPosition)
            }
            holder.itemView.setOnLongClickListener { showActions(holder.bindingAdapterPosition); true }
            holder.itemView.setOnFocusChangeListener { _, has ->
                // Only while the grid is the live screen: when it's torn down behind the viewer,
                // focus briefly jumps to another tile and must not move the shared position.
                if (has && isResumed) {
                    val p = holder.bindingAdapterPosition
                    if (p != RecyclerView.NO_POSITION) { feed.position = p; feed.ensureAhead(p, SPAN * 4) }
                }
            }
        }

        override fun onViewRecycled(holder: TileHolder) {
            holder.thumb.dispose()
            holder.thumb.setImageDrawable(null)
        }
    }

    private inner class TileHolder(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: ImageView = v.findViewById(R.id.thumb)
        private val kind: TextView = v.findViewById(R.id.kind)
        private val label: TextView = v.findViewById(R.id.label)

        fun bind(item: MediaItem) {
            thumb.load(item.thumb.ifEmpty { item.poster }) {
                size(480, 480)
            }
            kind.text = buildString {
                if (app.prefs.isFavourite(item)) append("♥ ")
                append(if (item.kind == MediaKind.VIDEO) (if (item.hasAudio) "▶ 🔊" else "▶") else "IMG")
            }
            label.text = "@${item.creator}" + if (item.title.isNotBlank()) " · ${item.title}" else ""
        }
    }

    companion object {
        private const val ARG_SOURCE = "source"
        private const val ARG_ROOT = "root"
        private const val SPAN = 6

        fun create(source: FeedSource, root: Boolean) = GridFragment().apply {
            arguments = bundleOf(ARG_SOURCE to source.id, ARG_ROOT to root)
        }
    }
}
