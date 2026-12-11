package com.surfwhack.tv.ui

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
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.surfwhack.tv.App
import com.surfwhack.tv.R
import com.surfwhack.tv.data.BrowseNode
import com.surfwhack.tv.data.FeedSource
import com.surfwhack.tv.data.JsonClient
import com.surfwhack.tv.data.ProviderId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Menu → Browse: one level of a site as tiles (categories, boards, threads...). A tile opens
 * the next level (another NavFragment, so ◀ / back goes up) or a gallery of media.
 */
class NavFragment : Fragment(), KeyHandler {

    /** Kept after detaching, so a handler that closes this screen can still navigate. */
    private lateinit var main: MainActivity

    override fun onAttach(context: android.content.Context) {
        super.onAttach(context)
        main = context as MainActivity
    }

    private val app get() = main.app
    private val providerId by lazy { ProviderId.find(requireArguments().getString(ARG_PROVIDER)!!) ?: ProviderId.REDGIFS }
    private val path by lazy { requireArguments().getString(ARG_PATH).orEmpty() }
    private val title by lazy { requireArguments().getString(ARG_TITLE).orEmpty() }

    private lateinit var grid: RecyclerView
    private lateinit var heading: TextView
    private lateinit var message: TextView
    private lateinit var spinner: ProgressBar

    // Kept while this level is on the back stack, so coming back doesn't reload.
    private val nodes = ArrayList<BrowseNode>()
    private var nextPage: Int? = 1
    private var loadJob: Job? = null
    private var focusedPos = 0
    private var error: String? = null
    private val adapter = TileAdapter()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_nav, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        heading = view.findViewById(R.id.heading)
        grid = view.findViewById(R.id.grid)
        message = view.findViewById(R.id.message)
        spinner = view.findViewById(R.id.spinner)
        heading.text = title
        message.setOnClickListener { error = null; loadMore() }

        val lm = GridLayoutManager(requireContext(), SPAN)
        lm.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) = if (nodes.getOrNull(position)?.isHeading == true) SPAN else 1
        }
        grid.layoutManager = lm
        grid.adapter = adapter
        grid.itemAnimator = null
        grid.setItemViewCacheSize(SPAN * 3)

        if (nodes.isEmpty()) loadMore() else { render(); restoreFocus() }
    }

    private fun loadMore() {
        val page = nextPage ?: return
        if (loadJob?.isActive == true || error != null) return
        spinner.visibility = View.VISIBLE
        loadJob = lifecycleScope.launch {
            try {
                val level = app.providers[providerId].browse(path, page)
                val wasEmpty = nodes.isEmpty()
                val start = nodes.size
                nodes += level.nodes
                nextPage = level.nextPage
                if (view == null) return@launch
                if (wasEmpty) adapter.notifyDataSetChanged() else adapter.notifyItemRangeInserted(start, level.nodes.size)
                if (wasEmpty) restoreFocus()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(JsonClient.TAG, "Browse ${providerId.name} \"$path\" failed", e)
                error = (e.message ?: "Couldn't load") + "\n\nPress OK to retry"
            } finally {
                if (view != null) render()
            }
        }
    }

    private fun render() {
        spinner.visibility = if (loadJob?.isActive == true) View.VISIBLE else View.GONE
        val text = error ?: if (nodes.isEmpty() && nextPage == null) "Nothing here." else null
        message.text = text
        message.visibility = if (text != null) View.VISIBLE else View.GONE
        if (text != null && error != null) message.requestFocus()
    }

    override fun restoreFocus() {
        if (view == null || nodes.isEmpty()) return
        var pos = focusedPos.coerceIn(0, nodes.size - 1)
        if (nodes[pos].isHeading) pos = nodes.indexOfFirst { !it.isHeading }.coerceAtLeast(0)
        grid.scrollToPosition(pos)
        grid.post { grid.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus() }
    }

    private fun open(node: BrowseNode) {
        node.path?.let { p ->
            main.openNavigator(providerId, p, "$title  ›  ${node.title.trimStart('▶', ' ')}")
            return
        }
        node.feed?.let { main.openGallery(it) }
    }

    private fun toggleFollow(pos: Int) {
        val f = nodes.getOrNull(pos)?.follow ?: return
        val now = app.prefs.toggleFollow(f)
        main.toast(if (now) "★ Following ${f.display}" else "Unfollowed ${f.display}")
        if (app.prefs.followingOnly) app.feeds.reset(FeedSource.Explore)
        adapter.notifyItemChanged(pos)
    }

    private fun focusedPosition(): Int =
        grid.focusedChild?.let { grid.getChildAdapterPosition(it) } ?: RecyclerView.NO_POSITION

    override fun onKey(event: KeyEvent): Boolean {
        if (message.visibility == View.VISIBLE && message.hasFocus()) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        val pos = focusedPosition()
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                // ◀ at the left edge goes up a level.
                val atLeftEdge = pos == RecyclerView.NO_POSITION ||
                    (grid.layoutManager as GridLayoutManager).spanSizeLookup.getSpanIndex(pos, SPAN) == 0
                if (atLeftEdge) {
                    if (down && event.repeatCount == 0) main.goBack()
                    return true
                }
            }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (down && event.repeatCount == 0 && pos != RecyclerView.NO_POSITION) toggleFollow(pos)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> if (down && pos >= nodes.size - SPAN * 2) loadMore()
        }
        return false
    }

    private inner class TileAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = nodes.size
        override fun getItemViewType(position: Int) = if (nodes[position].isHeading) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            if (viewType == 0) {
                val v = inf.inflate(R.layout.item_sub_header, parent, false)
                v.setPadding(v.paddingLeft + 16, v.paddingTop, v.paddingRight, v.paddingBottom)
                return object : RecyclerView.ViewHolder(v) {}
            }
            val v = inf.inflate(R.layout.item_nav_tile, parent, false)
            // Pictures are 4:3 across the column width.
            val colWidth = (parent.width - parent.paddingLeft - parent.paddingRight) / SPAN
            v.findViewById<ImageView>(R.id.navImage).layoutParams.height = (colWidth * 0.75f).toInt()
            return object : RecyclerView.ViewHolder(v) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val node = nodes[position]
            val v = holder.itemView
            if (node.isHeading) { (v as TextView).text = node.title; return }
            val image = v.findViewById<ImageView>(R.id.navImage)
            val titleView = v.findViewById<TextView>(R.id.navTitle)
            if (node.image.isNotEmpty()) {
                image.visibility = View.VISIBLE
                image.load(node.image) { size(480, 360) }
                titleView.textSize = 16f
            } else {
                image.visibility = View.GONE
                titleView.textSize = 22f
            }
            titleView.text = node.title
            v.findViewById<TextView>(R.id.navSubtitle).apply {
                text = node.subtitle
                visibility = if (node.subtitle.isEmpty()) View.GONE else View.VISIBLE
            }
            v.findViewById<View>(R.id.navStar).visibility =
                if (node.follow != null && app.prefs.isFollowed(node.follow)) View.VISIBLE else View.GONE
            v.setOnClickListener { focusedPos = holder.bindingAdapterPosition; open(node) }
            v.setOnFocusChangeListener { _, has -> if (has && isResumed) focusedPos = holder.bindingAdapterPosition }
            if (position >= nodes.size - SPAN * 2) grid.post { loadMore() }
        }
    }

    companion object {
        private const val SPAN = 5
        private const val ARG_PROVIDER = "provider"
        private const val ARG_PATH = "path"
        private const val ARG_TITLE = "title"

        fun create(provider: ProviderId, path: String, title: String) = NavFragment().apply {
            arguments = bundleOf(ARG_PROVIDER to provider.name, ARG_PATH to path, ARG_TITLE to title)
        }
    }
}
