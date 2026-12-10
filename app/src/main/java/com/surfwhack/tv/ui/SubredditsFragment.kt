package com.surfwhack.tv.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.surfwhack.tv.R
import com.surfwhack.tv.data.FeedSource
import com.surfwhack.tv.data.SubredditInfo
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.NumberFormat

/**
 * Searchable list of subreddits. Starred ones come first; below them either popular
 * subreddits or search results. OK opens one, the ☆ button (or ⏯ / ☰) stars it.
 */
class SubredditsFragment : Fragment(), KeyHandler {

    private val main get() = requireActivity() as MainActivity
    private val app get() = main.app

    private lateinit var search: EditText
    private lateinit var list: RecyclerView
    private lateinit var spinner: ProgressBar
    private lateinit var message: TextView

    private sealed class Row {
        data class Header(val text: String) : Row()
        data class Sub(val info: SubredditInfo) : Row()
    }

    private val rows = ArrayList<Row>()
    private val adapter = SubAdapter()

    private var query = ""
    private var remote = ArrayList<SubredditInfo>()
    private var after: String? = null
    private var endReached = false
    private var loadJob: Job? = null
    private var searchDebounce: Job? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_subreddits, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        search = view.findViewById(R.id.search)
        list = view.findViewById(R.id.list)
        spinner = view.findViewById(R.id.spinner)
        message = view.findViewById(R.id.message)

        list.layoutManager = LinearLayoutManager(requireContext())
        list.adapter = adapter
        list.itemAnimator = null
        list.setItemViewCacheSize(12)

        search.setText(query)
        search.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                searchDebounce?.cancel()
                startQuery(search.text.toString().trim())
                hideKeyboard()
                list.post { focusFirstRow() }
                true
            } else false
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim().orEmpty()
                if (q == query) return
                searchDebounce?.cancel()
                searchDebounce = viewLifecycleOwner.lifecycleScope.launch {
                    delay(700)
                    startQuery(q)
                }
            }
        })

        if (remote.isEmpty()) startQuery(query) else rebuild()
        list.post { focusFirstRow() }
    }

    private fun startQuery(q: String) {
        query = q
        remote = ArrayList()
        after = null
        endReached = false
        loadJob?.cancel()
        loadJob = null
        rebuild()
        loadMore()
    }

    private fun loadMore() {
        if (loadJob?.isActive == true || endReached) return
        spinner.visibility = View.VISIBLE
        message.visibility = View.GONE
        val q = query
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val nsfw = app.prefs.showNsfw
                val page = if (q.isEmpty()) app.reddit.popularSubreddits(after, nsfw) else app.reddit.searchSubreddits(q, after, nsfw)
                if (q != query) return@launch
                after = page.after
                if (after == null) endReached = true
                val known = remote.mapTo(HashSet()) { it.name.lowercase() }
                page.items.filterTo(remote) { known.add(it.name.lowercase()) }
                rebuild()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                message.text = e.message ?: "Couldn't load subreddits"
                message.visibility = View.VISIBLE
            } finally {
                spinner.visibility = View.GONE
            }
        }
    }

    private fun rebuild() {
        val focusedName = (list.focusedChild?.let { list.getChildAdapterPosition(it) }
            ?.let { rows.getOrNull(it) } as? Row.Sub)?.info?.name
        rows.clear()
        val starred = app.prefs.starred.filter { query.isEmpty() || it.contains(query, ignoreCase = true) }
        if (starred.isNotEmpty()) {
            rows += Row.Header("★ Starred (${starred.size})")
            starred.forEach { name ->
                val info = remote.firstOrNull { it.name.equals(name, true) } ?: SubredditInfo(name, "", -1, false)
                rows += Row.Sub(info)
            }
        }
        val starredSet = starred.mapTo(HashSet()) { it.lowercase() }
        val others = remote.filter { it.name.lowercase() !in starredSet }
        rows += Row.Header(if (query.isEmpty()) "Popular" else "Results for \"$query\"")
        // Let people jump straight to an exact name even if search doesn't rank it.
        if (query.matches(Regex("[A-Za-z0-9_]{2,21}")) && query.lowercase() !in starredSet &&
            remote.none { it.name.equals(query, true) }
        ) rows += Row.Sub(SubredditInfo(query, "Open r/$query directly", -1, false))
        others.forEach { rows += Row.Sub(it) }
        adapter.notifyDataSetChanged()
        if (focusedName != null) {
            val idx = rows.indexOfFirst { it is Row.Sub && it.info.name.equals(focusedName, true) }
            if (idx >= 0) list.post { list.findViewHolderForAdapterPosition(idx)?.itemView?.findViewById<View>(R.id.row)?.requestFocus() }
        }
    }

    private fun focusFirstRow() {
        val idx = rows.indexOfFirst { it is Row.Sub }
        if (idx < 0) return
        list.scrollToPosition(idx)
        list.post { list.findViewHolderForAdapterPosition(idx)?.itemView?.findViewById<View>(R.id.row)?.requestFocus() }
    }

    private fun hideKeyboard() {
        val imm = requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(search.windowToken, 0)
    }

    private fun toggleStar(info: SubredditInfo, starView: TextView?) {
        val now = app.prefs.toggleStar(info.name)
        main.toast(if (now) "★ Starred r/${info.name}" else "Unstarred r/${info.name}")
        starView?.let { bindStar(it, info.name) }
        if (app.prefs.starredOnly) app.feeds.reset(FeedSource.Explore)
    }

    private fun bindStar(v: TextView, name: String) {
        val on = app.prefs.isStarred(name)
        v.text = if (on) "★ Starred" else "☆ Star"
        v.setTextColor(requireContext().getColorCompat(if (on) R.color.star else R.color.text))
    }

    override fun onKey(event: KeyEvent): Boolean {
        // Fire TV keyboard handles its own keys; only intercept when the list has focus.
        if (search.hasFocus()) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                focusFirstRow(); return true
            }
            return false
        }
        val focused = list.focusedChild ?: return false
        val pos = list.getChildAdapterPosition(focused)
        val row = rows.getOrNull(pos) as? Row.Sub ?: return false
        when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MENU -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) toggleStar(row.info, focused.findViewById(R.id.star))
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                // ◀ from the name goes back; from the star button it moves to the name.
                val star = focused.findViewById<View>(R.id.star)
                if (!star.hasFocus()) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) main.goBack()
                    return true
                }
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (event.action == KeyEvent.ACTION_DOWN && pos >= rows.size - 8) loadMore()
            }
        }
        return false
    }

    private inner class SubAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = rows.size
        override fun getItemViewType(position: Int) = if (rows[position] is Row.Header) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            val v = if (viewType == 0) inf.inflate(R.layout.item_sub_header, parent, false) else inf.inflate(R.layout.item_sub, parent, false)
            return object : RecyclerView.ViewHolder(v) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val r = rows[position]) {
                is Row.Header -> (holder.itemView as TextView).text = r.text
                is Row.Sub -> {
                    val v = holder.itemView
                    val info = r.info
                    v.findViewById<TextView>(R.id.name).text = "r/${info.name}" + if (info.nsfw) "  🔞" else ""
                    v.findViewById<TextView>(R.id.meta).text = buildString {
                        if (info.subscribers >= 0) append(NumberFormat.getIntegerInstance().format(info.subscribers)).append(" members")
                        if (info.title.isNotBlank()) { if (isNotEmpty()) append("  ·  "); append(info.title) }
                    }
                    val star = v.findViewById<TextView>(R.id.star)
                    bindStar(star, info.name)
                    star.setOnClickListener { toggleStar(info, star) }
                    v.findViewById<View>(R.id.row).setOnClickListener { main.openFeed(FeedSource.Subreddit(info.name)) }
                    if (position >= rows.size - 8) list.post { loadMore() }
                }
            }
        }
    }
}
