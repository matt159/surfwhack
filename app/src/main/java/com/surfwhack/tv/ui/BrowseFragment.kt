package com.surfwhack.tv.ui

import android.content.Context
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
import com.surfwhack.tv.data.Followable
import com.surfwhack.tv.data.ProviderId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Searchable list of niches and creators. Followed ones come first. With no search text it
 * shows trending niches then every niche (most popular first); with a search it shows a
 * "search clips" row, matching creators and matching niches.
 * OK opens one; the ☆ button (or ⏯ / ☰) follows it.
 */
class BrowseFragment : Fragment(), KeyHandler {

    /** Kept after detaching, so a handler that closes this screen can still navigate. */
    private lateinit var main: MainActivity

    override fun onAttach(context: android.content.Context) {
        super.onAttach(context)
        main = context as MainActivity
    }
    private val app get() = main.app
    /** The site being browsed; fixed for this page's lifetime. */
    private val provider by lazy { app.providers[app.prefs.provider] }

    private lateinit var search: EditText
    private lateinit var list: RecyclerView
    private lateinit var spinner: ProgressBar
    private lateinit var message: TextView

    private sealed class Row {
        data class Header(val text: String) : Row()
        data class Item(val f: Followable) : Row()
        data class SearchClips(val text: String) : Row()
    }

    private val rows = ArrayList<Row>()
    private val adapter = RowAdapter()

    private var query = ""
    private var trending = listOf<Followable>()
    private var creators = listOf<Followable>()
    private var niches = ArrayList<Followable>()
    private var nichePage: Int? = 1
    private var loadJob: Job? = null
    private var searchDebounce: Job? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_browse, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        search = view.findViewById(R.id.search)
        list = view.findViewById(R.id.list)
        spinner = view.findViewById(R.id.spinner)
        message = view.findViewById(R.id.message)
        view.findViewById<TextView>(R.id.browseTitle).text = provider.browseTitle
        search.hint = if (provider.hasCreatorSearch) "🔍  Search niches, creators and clips" else "🔍  Search ${provider.groupNoun}s and threads"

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

        if (niches.isEmpty() && creators.isEmpty()) startQuery(query) else rebuild()
        list.post { focusFirstRow() }
    }

    private fun startQuery(q: String) {
        query = q
        niches = ArrayList()
        creators = emptyList()
        nichePage = 1
        loadJob?.cancel()
        loadJob = null
        rebuild()
        loadMore()
    }

    private fun loadMore() {
        val page = nichePage ?: return
        if (loadJob?.isActive == true) return
        spinner.visibility = View.VISIBLE
        message.visibility = View.GONE
        val q = query
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val api = provider
                if (q.isEmpty()) {
                    if (page == 1 && trending.isEmpty()) trending = runCatching { api.featuredGroups() }.getOrDefault(emptyList())
                    val p = api.groups(page)
                    if (q != query) return@launch
                    add(p.items); nichePage = p.nextPage
                } else {
                    val creatorsJob: Deferred<List<Followable>>? = if (page == 1 && api.hasCreatorSearch) {
                        async { runCatching { api.searchCreators(q) }.getOrDefault(emptyList()) }
                    } else null
                    val p = api.searchGroups(q, page)
                    val c = creatorsJob?.await()
                    if (q != query) return@launch
                    if (c != null) creators = c
                    add(p.items); nichePage = p.nextPage
                }
                rebuild()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message.text = e.message ?: "Couldn't load ${provider.groupNoun}s"
                message.visibility = View.VISIBLE
            } finally {
                spinner.visibility = View.GONE
            }
        }
    }

    private fun add(items: List<Followable>) {
        val known = niches.mapTo(HashSet()) { it.storeKey }
        items.filterTo(niches) { known.add(it.storeKey) }
    }

    private fun rebuild() {
        val focusedKey = (list.focusedChild?.let { list.getChildAdapterPosition(it) }
            ?.let { rows.getOrNull(it) } as? Row.Item)?.f?.storeKey
        rows.clear()
        val followed = app.prefs.followed.filter { it.provider == provider.id && (query.isEmpty() || it.name.contains(query, ignoreCase = true)) }
        if (query.isNotEmpty()) rows += Row.SearchClips(query)
        if (followed.isNotEmpty()) {
            rows += Row.Header("★ Following (${followed.size})")
            followed.forEach { rows += Row.Item(it) }
        }
        val followedKeys = followed.mapTo(HashSet()) { it.storeKey }
        if (query.isEmpty()) {
            val t = trending.filter { it.storeKey !in followedKeys }
            if (t.isNotEmpty()) {
                rows += Row.Header(if (provider.id == ProviderId.FOURCHAN) "Explore boards" else "Trending niches")
                t.forEach { rows += Row.Item(it) }
            }
            rows += Row.Header("All ${provider.groupNoun}s")
            niches.filter { it.storeKey !in followedKeys }.forEach { rows += Row.Item(it) }
        } else {
            val c = creators.filter { it.storeKey !in followedKeys }
            if (c.isNotEmpty()) {
                rows += Row.Header("Creators")
                c.forEach { rows += Row.Item(it) }
            }
            rows += Row.Header(provider.groupNoun.replaceFirstChar { it.uppercase() } + "s")
            niches.filter { it.storeKey !in followedKeys }.forEach { rows += Row.Item(it) }
        }
        adapter.notifyDataSetChanged()
        if (focusedKey != null) {
            val idx = rows.indexOfFirst { it is Row.Item && it.f.storeKey == focusedKey }
            if (idx >= 0) list.post { list.findViewHolderForAdapterPosition(idx)?.itemView?.findViewById<View>(R.id.row)?.requestFocus() }
        }
    }

    private fun focusFirstRow() {
        val idx = rows.indexOfFirst { it !is Row.Header }
        if (idx < 0) return
        list.scrollToPosition(idx)
        list.post { list.findViewHolderForAdapterPosition(idx)?.itemView?.findViewById<View>(R.id.row)?.requestFocus() }
    }

    private fun hideKeyboard() {
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(search.windowToken, 0)
    }

    private fun toggleFollow(f: Followable, starView: TextView?) {
        val now = app.prefs.toggleFollow(f)
        main.toast(if (now) "★ Following ${f.display}" else "Unfollowed ${f.display}")
        starView?.let { bindStar(it, f) }
        if (app.prefs.followingOnly) app.feeds.reset(FeedSource.Explore)
    }

    private fun bindStar(v: TextView, f: Followable) {
        val on = app.prefs.isFollowed(f)
        v.text = if (on) "★ Following" else "☆ Follow"
        v.setTextColor(requireContext().getColorCompat(if (on) R.color.star else R.color.text))
    }

    override fun onKey(event: KeyEvent): Boolean {
        // The on-screen keyboard handles its own keys; only intercept when the list has focus.
        if (search.hasFocus()) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                focusFirstRow(); return true
            }
            return false
        }
        val focused = list.focusedChild ?: return false
        val pos = list.getChildAdapterPosition(focused)
        val row = rows.getOrNull(pos) ?: return false
        when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MENU -> {
                if (row is Row.Item && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    toggleFollow(row.f, focused.findViewById(R.id.star))
                }
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                // ◀ from the name goes back; from the follow button it moves to the name.
                val star = focused.findViewById<View>(R.id.star)
                if (star == null || !star.hasFocus()) {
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

    private inner class RowAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = rows.size
        override fun getItemViewType(position: Int) = if (rows[position] is Row.Header) 0 else 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            val v = if (viewType == 0) inf.inflate(R.layout.item_sub_header, parent, false) else inf.inflate(R.layout.item_sub, parent, false)
            return object : RecyclerView.ViewHolder(v) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val v = holder.itemView
            when (val r = rows[position]) {
                is Row.Header -> (v as TextView).text = r.text
                is Row.SearchClips -> {
                    v.findViewById<TextView>(R.id.name).text = "🔍  Search clips for \"${r.text}\""
                    v.findViewById<TextView>(R.id.meta).text =
                        if (provider.id == ProviderId.FOURCHAN) "Threads whose subject or opening post match (followed boards, or /b/ /gif/ /hc/ /s/)"
                        else if (provider.id == ProviderId.REDDIT) "Posts across Reddit whose title matches"
                        else "Clips whose tags or description match"
                    v.findViewById<View>(R.id.star).visibility = View.GONE
                    v.findViewById<View>(R.id.row).setOnClickListener { main.openFeed(FeedSource.Search(r.text, provider.id)) }
                }
                is Row.Item -> {
                    val f = r.f
                    v.findViewById<TextView>(R.id.name).text =
                        (if (f.type == Followable.Type.CREATOR) "👤  " else if (f.provider == ProviderId.REDGIFS) "#  " else "") + f.display
                    v.findViewById<TextView>(R.id.meta).text = f.meta.ifEmpty { if (f.type == Followable.Type.CREATOR) "Creator" else provider.groupNoun.replaceFirstChar { it.uppercase() } }
                    val star = v.findViewById<TextView>(R.id.star)
                    star.visibility = View.VISIBLE
                    bindStar(star, f)
                    star.setOnClickListener { toggleFollow(f, star) }
                    v.findViewById<View>(R.id.row).setOnClickListener { main.openFeed(f.source) }
                    if (position >= rows.size - 8) list.post { loadMore() }
                }
            }
        }
    }
}
