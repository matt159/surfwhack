package com.surfwhack.tv.data

import androidx.core.text.HtmlCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * 4chan's official read-only JSON API (a.4cdn.org). Its rules: at most one request per
 * second, and don't re-fetch the same thing too often, so requests are queued one at a time
 * and boards/catalogs are cached briefly.
 */
class FourChanApi(private val http: OkHttpClient) {

    data class Thread(
        val board: String, val no: Long, val subject: String, val teaser: String, val replies: Int, val images: Int, val time: Long,
        /** The opening post's thumbnail, or "" if it has no file. */
        val thumb: String = "",
    )

    private val gate = Mutex()
    private var lastRequestAt = 0L
    private var boardsCache: List<Followable>? = null
    private val catalogCache = HashMap<String, Pair<Long, List<Thread>>>()
    private val threadCache = HashMap<String, Pair<Long, List<MediaItem>>>()

    private suspend fun getJson(path: String): String = gate.withLock {
        val wait = 1_000 - (System.currentTimeMillis() - lastRequestAt)
        if (wait > 0) delay(wait)
        try {
            withContext(Dispatchers.IO) {
                http.newCall(Request.Builder().url("https://a.4cdn.org$path").build()).execute().use { r ->
                    when {
                        r.code == 404 -> throw ApiException("That thread or board is gone (4chan threads expire).")
                        r.code == 403 || r.code == 451 -> throw ApiException("4chan refused access (${r.code}). Try a different VPN server.")
                        !r.isSuccessful -> throw ApiException("4chan error ${r.code}")
                        else -> r.body!!.string()
                    }
                }
            }
        } finally {
            lastRequestAt = System.currentTimeMillis()
        }
    }

    suspend fun boards(): List<Followable> {
        boardsCache?.let { return it }
        val json = JSONObject(getJson("/boards.json"))
        val arr = json.optJSONArray("boards") ?: JSONArray()
        val out = ArrayList<Followable>()
        for (i in 0 until arr.length()) {
            val b = arr.optJSONObject(i) ?: continue
            val board = b.optString("board")
            if (board.isEmpty()) continue
            val nsfw = b.optInt("ws_board", 1) == 0
            out.add(
                Followable(
                    Followable.Type.NICHE, board, "/$board/ – ${b.optString("title")}",
                    meta = (if (nsfw) "NSFW" else "Work safe") + "  ·  " + HtmlCompat.fromHtml(b.optString("meta_description"), 0).toString().trim().take(100),
                    provider = ProviderId.FOURCHAN,
                )
            )
        }
        return out.also { boardsCache = it }
    }

    /** Live threads on a board (stickies removed), in 4chan's bump order. Cached for a minute. */
    suspend fun catalog(board: String): List<Thread> {
        catalogCache[board]?.takeIf { System.currentTimeMillis() - it.first < 60_000 }?.let { return it.second }
        val pages = JSONArray(getJson("/$board/catalog.json"))
        val out = ArrayList<Thread>()
        for (p in 0 until pages.length()) {
            val threads = pages.optJSONObject(p)?.optJSONArray("threads") ?: continue
            for (t in 0 until threads.length()) {
                val o = threads.optJSONObject(t) ?: continue
                if (o.optInt("sticky") == 1) continue
                val images = o.optInt("images") + (if (o.has("tim")) 1 else 0)
                if (images == 0) continue
                out.add(Thread(board, o.optLong("no"), clean(o.optString("sub")), clean(o.optString("com")).take(200),
                    o.optInt("replies"), images, o.optLong("time"),
                    if (o.has("tim")) "https://i.4cdn.org/$board/${o.optLong("tim")}s.jpg" else ""))
            }
        }
        catalogCache[board] = System.currentTimeMillis() to out
        return out
    }

    /** Every file posted in a thread, in posting order. */
    suspend fun thread(board: String, no: Long): List<MediaItem> {
        val key = "$board/$no"
        threadCache[key]?.takeIf { System.currentTimeMillis() - it.first < 180_000 }?.let { return it.second }
        val json = JSONObject(getJson("/$board/thread/$no.json"))
        return parseThread(board, no, json).also {
            threadCache[key] = System.currentTimeMillis() to it
            if (threadCache.size > 200) threadCache.entries.removeAll { e -> System.currentTimeMillis() - e.value.first > 180_000 }
        }
    }

    private suspend fun parseThread(board: String, no: Long, json: JSONObject): List<MediaItem> {
        return withContext(Dispatchers.Default) {
            val posts = json.optJSONArray("posts") ?: JSONArray()
            val op = posts.optJSONObject(0)
            val threadTitle = op?.let { clean(it.optString("sub")).ifEmpty { firstLine(clean(it.optString("com"))) } }.orEmpty()
            val creatorName = "/$board/" + if (threadTitle.isNotEmpty()) " · ${threadTitle.take(70)}" else " · thread $no"
            // Replies per post: each post that links ">>no" counts once for that post.
            val replies = HashMap<Long, Int>()
            for (i in 0 until posts.length()) {
                val com = posts.optJSONObject(i)?.optString("com").orEmpty()
                if (com.isEmpty()) continue
                QUOTE.findAll(com).map { it.groupValues[1].toLong() }.toSet().forEach { replies[it] = (replies[it] ?: 0) + 1 }
            }
            val out = ArrayList<MediaItem>()
            for (i in 0 until posts.length()) {
                val p = posts.optJSONObject(i) ?: continue
                if (!p.has("tim") || p.optInt("filedeleted") == 1) continue
                val tim = p.optLong("tim")
                val ext = p.optString("ext").lowercase()
                val url = "https://i.4cdn.org/$board/$tim$ext"
                val thumb = "https://i.4cdn.org/$board/${tim}s.jpg"
                val isVideo = ext == ".webm" || ext == ".mp4"
                val text = firstLine(clean(p.optString("com")))
                out.add(
                    MediaItem(
                        id = "4c:$board:${p.optLong("no")}",
                        creator = "$board/$no",
                        title = text.ifEmpty { if (i == 0) threadTitle else p.optString("filename") + ext },
                        niches = listOf(board),
                        kind = if (isVideo) MediaKind.VIDEO else MediaKind.IMAGE,
                        hdUrl = url,
                        sdUrl = url,
                        thumb = thumb,
                        poster = if (isVideo) thumb else url,
                        width = p.optInt("w"),
                        height = p.optInt("h"),
                        hasAudio = isVideo,
                        durationSec = 0f,
                        provider = ProviderId.FOURCHAN,
                        creatorName = creatorName,
                        replies = replies[p.optLong("no")] ?: 0,
                    )
                )
            }
            out
        }
    }

    /** 4chan comments are HTML: drop tags/entities and ">>12345" reply links. */
    private fun clean(html: String): String {
        if (html.isEmpty()) return ""
        val withBreaks = html.replace("<br>", "\n")
        return HtmlCompat.fromHtml(withBreaks, HtmlCompat.FROM_HTML_MODE_LEGACY).toString()
            .lines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.matches(Regex(">>+\\d+.*")) }
            .joinToString("\n")
    }

    private companion object {
        /** A same-thread reply link in a comment's HTML: <a href="#p12345" class="quotelink">. */
        val QUOTE = Regex("""href="#p(\d+)"""")
    }

    private fun firstLine(text: String) = text.lineSequence().firstOrNull { it.isNotBlank() }?.take(200).orEmpty()
}

class FourChanProvider(private val api: FourChanApi) : Provider {
    override val id = ProviderId.FOURCHAN
    override val groupNoun = "board"
    override val creatorNoun = "thread"
    override val browseTitle = "Boards"
    override val canFollowCreators = false // threads expire within hours
    override val hasCreatorSearch = false
    override val browseMenuLabel = "📋  Boards"
    override val featuredTitle = "Explore boards"
    override val searchHint = "Threads whose subject or opening post match (followed boards, or /b/ /gif/ /hc/ /s/)"
    override val groupDialogTitle = "Board"
    override fun groupButtonLabel(first: String) = "Board /$first/…"

    /** Explore when not following-only. */
    private val defaultBoards = listOf("b", "gif", "hc", "s")

    private fun sorted(threads: List<FourChanApi.Thread>, sort: SortMode) = when (sort) {
        SortMode.HOT -> threads // 4chan's bump order
        SortMode.NEW -> threads.sortedByDescending { it.time }
        else -> threads.sortedByDescending { it.images }
    }

    /** Page N of a board = the Nth thread's files. */
    private fun boardStream(board: String, sort: SortMode) = MediaStream(0) { page, _ ->
        val threads = sorted(api.catalog(board), sort)
        val t = threads.getOrNull(page - 1) ?: return@MediaStream Page(emptyList(), null)
        val items = runCatching { api.thread(board, t.no) }.getOrDefault(emptyList()) // thread may have just expired
        Page(items, if (page < threads.size) page + 1 else null)
    }

    /** Threads whose subject/opening post contains [text], across [boards]. */
    private fun searchStream(text: String, boards: List<String>, sort: SortMode) = MediaStream(0) { page, _ ->
        val matches = sorted(boards.flatMap { b -> runCatching { api.catalog(b) }.getOrDefault(emptyList()) }
            .filter { it.subject.contains(text, true) || it.teaser.contains(text, true) }, sort)
        val t = matches.getOrNull(page - 1) ?: return@MediaStream Page(emptyList(), null)
        val items = runCatching { api.thread(t.board, t.no) }.getOrDefault(emptyList())
        Page(items, if (page < matches.size) page + 1 else null)
    }

    /**
     * Explore: the files people reply to most, most replies first. The first page reads the
     * [FIRST_SCAN] busiest threads on every board before showing anything, so the top of
     * the feed really is the most-replied. Later pages read the next-busiest thread on each
     * board, and the feed slots their files into reply order ([MediaStream.ranked]).
     */
    private fun mostRepliedStream(boards: List<String>): MediaStream {
        var ranked: List<List<FourChanApi.Thread>>? = null
        return MediaStream(0, ranked = true) { page, _ ->
            progress("Reading ${boards.joinToString(" ") { "/$it/" }}…")
            val lists = ranked ?: boards.map { b ->
                runCatching { api.catalog(b) }.getOrDefault(emptyList()).sortedByDescending { it.replies }
            }.also { ranked = it }
            val range = if (page == 1) 0 until FIRST_SCAN else (FIRST_SCAN + page - 2).let { it..it }
            // Busiest first across boards: 1st of each board, then 2nd of each...
            val batch = range.flatMap { i -> lists.mapNotNull { it.getOrNull(i) } }
            if (batch.isEmpty()) return@MediaStream Page(emptyList(), null)
            val items = ArrayList<MediaItem>()
            batch.forEachIndexed { n, t ->
                if (page == 1) progress("Finding the most-replied posts…\n${n + 1} / ${batch.size} threads")
                items += runCatching { api.thread(t.board, t.no) }.getOrDefault(emptyList()).filter { it.replies > 0 }
            }
            items.sortByDescending { it.replies }
            Page(items, if (lists.any { it.size > range.last + 1 }) page + 1 else null)
        }
    }

    override fun streams(source: FeedSource, prefs: Prefs, followed: List<Followable>): List<MediaStream> {
        val sort = prefs.sort
        val boards = followed.filter { it.type == Followable.Type.NICHE }.map { it.id }
        return when (source) {
            FeedSource.Explore -> {
                val list = if (prefs.followingOnly) boards else defaultBoards
                if (list.isEmpty()) emptyList() else listOf(mostRepliedStream(list))
            }
            is FeedSource.Niche -> listOf(boardStream(source.nicheId, sort))
            is FeedSource.Creator -> {
                val board = source.username.substringBefore('/')
                val no = source.username.substringAfter('/').toLongOrNull() ?: return emptyList()
                listOf(MediaStream(0) { _, _ -> Page(api.thread(board, no), null) })
            }
            is FeedSource.Search -> listOf(searchStream(source.text, boards.ifEmpty { defaultBoards }, sort))
            FeedSource.Favourites, FeedSource.History -> emptyList()
        }
    }

    private companion object {
        /** Threads per board read before Explore shows anything. */
        const val FIRST_SCAN = 5
    }

    // ---- Menu → Browse: boards → a board's threads → the thread's gallery -------------------

    override val hasBrowse = true

    override suspend fun browse(path: String, page: Int): BrowseLevel = when {
        path.isEmpty() -> {
            val all = api.boards()
            val featured = defaultBoards.mapNotNull { b -> all.firstOrNull { it.id == b } }
            BrowseLevel(
                listOf(BrowseNode.heading("Explore boards")) + featured.map(::boardTile) +
                    BrowseNode.heading("All boards") + all.filter { it !in featured }.map(::boardTile)
            )
        }
        path.startsWith("board:") -> {
            val board = path.removePrefix("board:")
            val f = Followable(Followable.Type.NICHE, board, "/$board/", provider = ProviderId.FOURCHAN)
            val threads = api.catalog(board)
            BrowseLevel(
                listOf(BrowseNode.gallery("▶  Whole board", FeedSource.Niche(board, "/$board/", ProviderId.FOURCHAN),
                    "Every thread, one after another", threads.firstOrNull { it.thumb.isNotEmpty() }?.thumb.orEmpty(), follow = f)) +
                    threads.map { t ->
                        val title = t.subject.ifEmpty { t.teaser.lineSequence().firstOrNull().orEmpty() }.ifEmpty { "Thread ${t.no}" }
                        BrowseNode.gallery(title.take(80), FeedSource.Creator("$board/${t.no}", ProviderId.FOURCHAN),
                            "💬 ${t.replies}   🖼 ${t.images}", t.thumb)
                    }
            )
        }
        else -> BrowseLevel(emptyList())
    }

    private fun boardTile(b: Followable) = BrowseNode.folder(b.name, "board:${b.id}", b.meta, follow = b)

    override suspend fun featuredGroups(): List<Followable> {
        val all = api.boards()
        return defaultBoards.mapNotNull { b -> all.firstOrNull { it.id == b } }
    }

    override suspend fun groups(page: Int): Page<Followable> = Page(if (page == 1) api.boards() else emptyList(), null)

    override suspend fun searchGroups(query: String, page: Int): Page<Followable> = Page(
        if (page == 1) api.boards().filter { it.id.contains(query, true) || it.name.contains(query, true) || it.meta.contains(query, true) } else emptyList(),
        null,
    )

    override suspend fun searchCreators(query: String) = emptyList<Followable>()
}
