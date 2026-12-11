package com.surfwhack.tv.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File
import java.net.URLEncoder

/*
 * Extensions: sources described by a JSON file (see extensions/README.md in the repo) rather
 * than Kotlin code. Menu → Extensions lists the files in the repo's extensions/ folder; an
 * installed one is saved on the device and runs as an [ExtensionProvider] — an
 * [ExternalProvider] whose requests and field mappings come from the file, through
 * [JsonClient] (JSON APIs) or [HtmlClient] (web pages). Both obey robots.txt.
 */

class ExtensionException(message: String) : Exception(message)

/** A parsed, checked extension file. */
class ExtensionSpec private constructor(val raw: JSONObject) {
    enum class Type { JSON, HTML }

    /** One field of a result: an expression (JSON path / CSS selector), template or "=literal", plus an optional regex. */
    class Field(val expr: String, val regex: Regex?)

    sealed class Paging {
        /** {page} = start, start + 1, ... until a page has no items (or [maxPages]). */
        class Pages(val start: Int, val maxPages: Int) : Paging()
        /** JSON: {cursor} = the value at [next] in the last response ("" at first). */
        class Cursor(val next: String) : Paging()
        /** The next page's URL: JSON path [next], or for HTML a link ([next] = CSS selector, or auto-detected). */
        class NextUrl(val next: String?) : Paging()
        object None : Paging()
    }

    class Request(val url: String, val paging: Paging, val items: String, val fields: Map<String, Field>)

    val id: String = raw.str("id") ?: fail("\"id\" is missing")
    val name: String = raw.str("name") ?: fail("\"name\" is missing")
    val prefix: String = raw.str("prefix") ?: (id.lowercase().filter { it.isLetterOrDigit() }.take(5) + ":")
    val version: Int = raw.optInt("version", 1)
    val description: String = raw.optString("description")
    val type: Type = when (raw.optString("type", "json").lowercase()) {
        "json" -> Type.JSON
        "html" -> Type.HTML
        else -> fail("\"type\" must be \"json\" or \"html\"")
    }
    val baseUrl: String = raw.str("baseUrl") ?: fail("\"baseUrl\" is missing")
    /** Old files listed extra hosts; requests may now go to any web host (each one's robots.txt is obeyed). */
    val hosts: Set<String> = raw.optJSONArray("hosts").strings().toSet()
    val minIntervalMs: Long = raw.optLong("minIntervalMs", 1_000).coerceAtLeast(250)
    val locked: Boolean = raw.optBoolean("locked", true)
    /** false: the site's robots.txt is ignored (it's meant for search-engine crawlers; e.g. your own site). */
    val obeyRobots: Boolean = raw.optBoolean("robots", true)
    val followCreators: Boolean = raw.optBoolean("followCreators", true)
    val headers: Map<String, String> = raw.optJSONObject("headers")?.let { h -> h.keys().asSequence().associateWith { h.optString(it) } }.orEmpty()
    val groupNoun: String = raw.optString("groupNoun", "category")
    val creatorNoun: String = raw.optString("creatorNoun", "creator")
    val groupLabel: String = raw.optString("groupLabel", "{name}")
    val creatorLabel: String = raw.optString("creatorLabel", "{id}")
    /** {sort} values by sort mode (HOT, NEW, TOP_WEEK, TOP_MONTH, TOP_ALL) and "default". */
    val sort: Map<String, String> = raw.optJSONObject("sort")?.let { s -> s.keys().asSequence().associateWith { s.optString(it) } }.orEmpty()

    private val feeds = raw.optJSONObject("feeds") ?: fail("\"feeds\" is missing")
    val explore: Request = request(feeds.optJSONObject("explore"), "feeds.explore", media = true) ?: fail("\"feeds.explore\" is missing")
    val group: Request? = request(feeds.optJSONObject("group"), "feeds.group", media = true)
    val creator: Request? = request(feeds.optJSONObject("creator"), "feeds.creator", media = true)
    val search: Request? = request(feeds.optJSONObject("search"), "feeds.search", media = true)

    private val groupsObj = raw.optJSONObject("groups")
    /** Fixed list of groups: {"id", "name", "image", "meta"}. */
    val staticGroups: List<JSONObject> = groupsObj?.optJSONArray("static")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }.orEmpty()
    val groupsList: Request? = request(groupsObj?.optJSONObject("list"), "groups.list", media = false)
    val groupsSearch: Request? = request(groupsObj?.optJSONObject("search"), "groups.search", media = false)
    /** Signing in to the site, if it has accounts. */
    val login: LoginSpec? = raw.optJSONObject("login")?.let { LoginSpec.parse(it) { m -> fail(m) } }

    /** Menu → Browse: a group's threads (or albums, posts...), each opening the creator feed. */
    val threads: Request? = request(raw.optJSONObject("browse")?.optJSONObject("threads"), "browse.threads", media = false)

    init {
        if (!id.matches(Regex("[A-Z][A-Z0-9_]{1,30}"))) fail("\"id\" must be 2-31 CAPITALS, digits or _, starting with a letter")
        if (!prefix.matches(Regex("[a-z0-9]{1,6}:"))) fail("\"prefix\" must be 1-6 lower-case letters/digits then ':'")
        val base = baseUrl.toHttpUrlOrNull() ?: fail("\"baseUrl\" isn't a web address")
        val local = base.host == "localhost" || base.host == "127.0.0.1"
        if (base.scheme != "https" && !local) fail("\"baseUrl\" must use https")
        if (threads != null && creator == null) fail("\"browse.threads\" needs \"feeds.creator\" to open a thread")
        if (threads != null && !threads.fields.containsKey("id")) fail("\"browse.threads.fields.id\" is missing")
        staticGroups.forEachIndexed { i, g -> if (g.str("id") == null) fail("\"groups.static[$i].id\" is missing") }
    }

    private fun request(o: JSONObject?, where: String, media: Boolean): Request? {
        o ?: return null
        val url = o.str("url") ?: fail("\"$where.url\" is missing")
        val items = o.str("items") ?: fail("\"$where.items\" is missing")
        val fo = o.optJSONObject("fields") ?: fail("\"$where.fields\" is missing")
        val fields = fo.keys().asSequence().associateWith { k ->
            when (val v = fo.get(k)) {
                is String -> Field(v, null)
                is JSONObject -> Field(v.str("value") ?: fail("\"$where.fields.$k.value\" is missing"),
                    v.str("regex")?.let { r -> runCatching { Regex(r) }.getOrElse { fail("\"$where.fields.$k.regex\" isn't a valid regex") } })
                else -> fail("\"$where.fields.$k\" must be text or {\"value\", \"regex\"}")
            }
        }
        if (!fields.containsKey("id")) fail("\"$where.fields.id\" is missing")
        if (media && !fields.containsKey("video") && !fields.containsKey("image")) fail("\"$where.fields\" needs \"video\" or \"image\"")
        if (!media && !fields.containsKey("name") && !fields.containsKey("title")) fail("\"$where.fields\" needs \"name\" or \"title\"")
        val p = o.optJSONObject("paging")
        val paging = when (p?.optString("type")?.lowercase()) {
            null, "", "none" -> Paging.None
            "page" -> Paging.Pages(p.optInt("start", 1), p.optInt("maxPages", 100).coerceIn(1, 1000))
            "cursor" -> Paging.Cursor(p.str("next") ?: fail("\"$where.paging.next\" is missing"))
            "nexturl", "next" -> Paging.NextUrl(p.str("next"))
            else -> fail("\"$where.paging.type\" must be page, cursor, nextUrl or none")
        }
        if (type == Type.JSON && paging is Paging.NextUrl && paging.next == null) fail("\"$where.paging.next\" (JSON path to the next URL) is missing")
        return Request(url, paging, items, fields)
    }

    companion object {
        const val SCHEMA = 1

        fun parse(text: String): ExtensionSpec {
            val o = try { JSONObject(text) } catch (e: Exception) { fail("not valid JSON (${e.message})") }
            val schema = o.optInt("schema", SCHEMA)
            if (schema > SCHEMA) fail("needs a newer version of the app (schema $schema)")
            return ExtensionSpec(o)
        }

        private fun JSONObject.str(k: String): String? = optString(k).takeIf { has(k) && !isNull(k) && it.isNotBlank() }
        private fun fail(msg: String): Nothing = throw ExtensionException(msg)
    }
}

/** A source run from an [ExtensionSpec]. */
class ExtensionProvider(
    val spec: ExtensionSpec, id: ProviderId, http: OkHttpClient, private val logins: ExtensionLogins? = null,
) : ExternalProvider(id) {
    /** With a login, requests carry the site's saved cookies. */
    private val client = if (spec.login != null && logins != null) http.newBuilder().cookieJar(logins.jar(spec.id)).build() else http
    private val json = if (spec.type == ExtensionSpec.Type.JSON)
        JsonClient(client, spec.baseUrl, spec.name, spec.minIntervalMs, spec.headers, spec.hosts, if (spec.obeyRobots) RobotsGate(client, spec.name) else null,
            anyHost = true, dynamicHeaders = ::loginHeaders) else null
    private val html = if (spec.type == ExtensionSpec.Type.HTML)
        HtmlClient(client, spec.baseUrl, spec.name, spec.minIntervalMs, spec.hosts, anyHost = true, headers = ::loginHeaders, obeyRobots = spec.obeyRobots) else null

    // ---- login -------------------------------------------------------------------------------

    val hasLogin get() = spec.login != null && logins != null
    val isLoggedIn get() = spec.login?.let { l -> logins?.isLoggedIn(spec.id, l) } == true
    /** The app should ask for the login now (has one, not optional, not logged in). */
    val wantsLogin get() = hasLogin && !spec.login!!.optional && !isLoggedIn
    val username get() = logins?.username(spec.id)

    private fun loginHeaders(): Map<String, String> {
        val l = spec.login ?: return emptyMap()
        if (l.headers.isEmpty() || logins == null || !isLoggedIn) return emptyMap()
        val token = logins.token(spec.id).orEmpty()
        return l.headers.mapValues { it.value.replace("{token}", token) }
    }

    /** A "form" login. Throws [ApiException] with a reason to show. */
    suspend fun logIn(username: String, password: String) {
        val l = spec.login ?: return
        val logins = logins ?: return
        val token = FormLogin.run(client, spec, l, username, password)
        logins.loggedIn(spec.id, username, token)
    }

    /** A "web" login finished: [cookies] are the login page's cookies by address. */
    fun webLoginDone(cookies: Map<String, String>, username: String) {
        val logins = logins ?: return
        cookies.forEach { (url, header) -> url.toHttpUrlOrNull()?.let { logins.jar(spec.id).addAll(it, header) } }
        logins.loggedIn(spec.id, username, null)
    }

    fun logOut() = logins?.logOut(spec.id)

    private fun loggedOut(status: Int = 0): Nothing {
        logins?.expired(spec.id)
        throw ApiException("Log in to ${spec.name} first: Menu → 🔑 Log in", status)
    }

    override val groupNoun get() = spec.groupNoun
    override val creatorNoun get() = spec.creatorNoun
    override val browseTitle get() = spec.name
    override val hasCreatorSearch get() = false

    // ---- feeds ------------------------------------------------------------------------------

    override suspend fun explore(sort: SortMode, cursor: String?) = media(spec.explore, mapOf("sort" to sortValue(sort)), cursor)

    override suspend fun group(groupId: String, sort: SortMode, cursor: String?) =
        spec.group?.let { media(it, mapOf("group" to groupId, "sort" to sortValue(sort)), cursor) } ?: CursorPage(emptyList(), null)

    override suspend fun creator(creatorId: String, sort: SortMode, cursor: String?) =
        spec.creator?.let { media(it, mapOf("creator" to creatorId, "sort" to sortValue(sort)), cursor) } ?: CursorPage(emptyList(), null)

    override suspend fun search(text: String, sort: SortMode, cursor: String?) =
        spec.search?.let { media(it, mapOf("query" to text, "sort" to sortValue(sort)), cursor) } ?: CursorPage(emptyList(), null)

    private fun sortValue(sort: SortMode) = spec.sort[sort.name] ?: spec.sort["default"].orEmpty()

    private suspend fun media(req: ExtensionSpec.Request, vars: Map<String, String>, cursor: String?): CursorPage<MediaItem> =
        fetch(req, vars, cursor) { get -> toMedia(get) }

    private fun toMedia(get: (String) -> String?): MediaItem? {
        val raw = get("id")?.takeIf { it.isNotBlank() } ?: return null
        val kindText = get("kind")?.lowercase()
        val video = get("video").orEmpty()
        val image = get("image").orEmpty()
        val isVideo = when {
            kindText != null && "video" in kindText -> true
            kindText != null && "image" in kindText -> false
            kindText != null -> return null // e.g. audio: not shown
            else -> video.isNotEmpty()
        }
        val hd = if (isVideo) video else image
        if (hd.isEmpty()) return null
        val sd = (if (isVideo) get("videoSd") else get("imageSd")).orEmpty().ifEmpty { hd }
        val thumb = get("thumb").orEmpty().ifEmpty { if (isVideo) "" else hd }
        val creator = get("creator").orEmpty()
        return MediaItem(
            id = mediaId(raw),
            creator = creator,
            title = get("title").orEmpty(),
            niches = listOfNotNull(get("group")?.takeIf { it.isNotBlank() }),
            kind = if (isVideo) MediaKind.VIDEO else MediaKind.IMAGE,
            hdUrl = hd,
            sdUrl = sd,
            thumb = thumb,
            poster = get("poster").orEmpty().ifEmpty { thumb },
            width = get("width")?.toDoubleOrNull()?.toInt() ?: 0,
            height = get("height")?.toDoubleOrNull()?.toInt() ?: 0,
            hasAudio = get("audio")?.let { it.equals("true", true) || it == "1" } ?: isVideo,
            durationSec = get("duration")?.toFloatOrNull() ?: 0f,
            provider = id,
            creatorName = get("creatorName").orEmpty().ifEmpty { if (creator.isNotEmpty()) id.creatorLabel(creator) else "" },
        )
    }

    // ---- browse page and Menu → Browse ---------------------------------------------------

    private fun staticGroups() = spec.staticGroups.map { g ->
        val gid = g.optString("id")
        groupOf(gid, labelFor(gid, g.optString("name").ifEmpty { gid }), g.optString("meta")).copy(image = g.optString("image"))
    }

    private fun labelFor(groupId: String, name: String) = spec.groupLabel.replace("{id}", groupId).replace("{name}", name)

    private fun toGroup(get: (String) -> String?): Followable? {
        val gid = get("id")?.takeIf { it.isNotBlank() } ?: return null
        val name = get("name") ?: get("title") ?: gid
        return groupOf(gid, labelFor(gid, name), get("meta").orEmpty()).copy(image = get("image").orEmpty())
    }

    override suspend fun listGroups(cursor: String?): CursorPage<Followable> = when {
        spec.groupsList != null -> fetch(spec.groupsList, emptyMap(), cursor) { toGroup(it) }
        else -> CursorPage(if (cursor == null) staticGroups() else emptyList(), null)
    }

    override suspend fun findGroups(query: String, cursor: String?): CursorPage<Followable> = when {
        spec.groupsSearch != null -> fetch(spec.groupsSearch, mapOf("query" to query), cursor) { toGroup(it) }
        cursor != null -> CursorPage(emptyList(), null)
        else -> CursorPage(listGroups(null).items.filter { it.name.contains(query, true) || it.id.contains(query, true) }, null)
    }

    override suspend fun featuredGroups(): List<Followable> = if (spec.groupsList != null) staticGroups() else emptyList()

    private val browseCursors = HashMap<String, HashMap<Int, String?>>()

    override suspend fun browse(path: String, page: Int): BrowseLevel {
        val threads = spec.threads ?: return super.browse(path, page)
        val cursors = browseCursors.getOrPut(path) { hashMapOf(1 to null) }
        if (page !in cursors) return BrowseLevel(emptyList())
        if (path.isEmpty()) {
            // Groups as folders, each opening its threads.
            val p = groups(page)
            return BrowseLevel(p.items.map { g -> BrowseNode.folder(g.name, "group:${g.id}", g.meta, g.image, follow = g) }, p.nextPage)
        }
        if (!path.startsWith("group:")) return BrowseLevel(emptyList())
        val gid = path.removePrefix("group:")
        val p = fetch(threads, mapOf("group" to gid), cursors[page]) { get ->
            val tid = get("id")?.takeIf { it.isNotBlank() } ?: return@fetch null
            BrowseNode.gallery((get("title") ?: get("name") ?: tid).take(80), FeedSource.Creator(tid, id), get("meta").orEmpty(), get("image").orEmpty(),
                follow = if (id.creatorsFollowable) creatorOf(tid, get("title") ?: tid) else null)
        }
        if (p.next != null) cursors[page + 1] = p.next
        val all = if (page == 1 && spec.group != null) {
            val g = groupOf(gid, labelFor(gid, gid))
            listOf(BrowseNode.gallery("▶  Everything in ${g.name}", g.source, follow = g)) + p.items
        } else p.items
        return BrowseLevel(all, if (p.next != null) page + 1 else null)
    }

    // ---- the request engine --------------------------------------------------------------

    /**
     * Runs [req] for one page and maps each result with [map], which reads fields by name.
     * [cursor] is this engine's own: a page number, a cursor value or a next-page URL.
     */
    private suspend fun <T> fetch(
        req: ExtensionSpec.Request, vars: Map<String, String>, cursor: String?, map: ((String) -> String?) -> T?,
    ): CursorPage<T> {
        val paging = req.paging
        val pageNo = (paging as? ExtensionSpec.Paging.Pages)?.let { cursor?.toIntOrNull() ?: it.start }
        val url = when {
            paging is ExtensionSpec.Paging.NextUrl && cursor != null -> cursor
            else -> fill(req.url, vars + mapOf(
                "page" to (pageNo ?: 1).toString(),
                "cursor" to (if (paging is ExtensionSpec.Paging.Cursor) cursor.orEmpty() else ""),
            ))
        }
        val out = ArrayList<T>()
        var next: String? = null
        when (spec.type) {
            ExtensionSpec.Type.JSON -> {
                val root: Any = authed { json!!.getAny(url) }
                spec.login?.loggedOutWhen?.let { if (JsonPaths.get(root, it) != null) loggedOut() }
                val arr = JsonPaths.get(root, req.items)
                val list = when (arr) {
                    is JSONArray -> (0 until arr.length()).map { arr.opt(it) }
                    null -> emptyList()
                    else -> listOf(arr)
                }
                withContext(Dispatchers.Default) {
                    list.forEach { el -> map { f -> req.fields[f]?.let { eval(it) { e -> JsonPaths.text(el, e) } } }?.let(out::add) }
                }
                next = when (paging) {
                    is ExtensionSpec.Paging.Cursor -> JsonPaths.text(root, paging.next)?.takeIf { it.isNotBlank() }
                    is ExtensionSpec.Paging.NextUrl -> JsonPaths.text(root, paging.next!!)?.takeIf { it.isNotBlank() }
                    else -> null
                }
            }
            ExtensionSpec.Type.HTML -> {
                val doc: Document = authed { html!!.document(url) }
                spec.login?.loggedOutWhen?.let { if (doc.selectFirst(it) != null) loggedOut() }
                withContext(Dispatchers.Default) {
                    doc.select(req.items).forEach { el -> map { f -> req.fields[f]?.let { eval(it) { e -> HtmlFields.text(el, e) } } }?.let(out::add) }
                }
                if (paging is ExtensionSpec.Paging.NextUrl) next = html!!.nextPageUrl(doc, paging.next)
            }
        }
        if (paging is ExtensionSpec.Paging.Pages) {
            val p = pageNo!!
            next = if (out.isNotEmpty() && p - paging.start + 1 < paging.maxPages) (p + 1).toString() else null
        }
        if (next == cursor) next = null // a site repeating its last page
        return CursorPage(out, next)
    }

    /** A refusal (401/403) from a site with a login means it wants one. */
    private inline fun <R> authed(block: () -> R): R = try {
        block()
    } catch (e: ApiException) {
        if (hasLogin && (e.status == 401 || e.status == 403)) loggedOut(e.status) else throw e
    }

    companion object {
        private val TEMPLATE = Regex("""\{([^{}]+)\}""")

        /** Fills {name} placeholders in a request URL, URL-encoding each value. */
        fun fill(template: String, vars: Map<String, String>): String = TEMPLATE.replace(template) { m ->
            val key = m.groupValues[1]
            vars[key]?.let { URLEncoder.encode(it, "UTF-8").replace("+", "%20") } ?: m.value
        }

        /**
         * One field: "=text" is literal; text with {expr|filter} is a template; anything else is
         * an expression read by [read]. Then [ExtensionSpec.Field.regex] keeps its first group.
         * Filters: url (encode), lower, upper, trim.
         */
        fun eval(field: ExtensionSpec.Field, read: (String) -> String?): String? {
            val e = field.expr
            val value = when {
                e.startsWith("=") -> e.substring(1)
                '{' in e -> {
                    var missing = false
                    val filled = TEMPLATE.replace(e) { m ->
                    val parts = m.groupValues[1].split('|').map { it.trim() }
                    var v = read(parts[0]) ?: run { missing = true; "" }
                    parts.drop(1).forEach { f ->
                        v = when (f) {
                            "url" -> URLEncoder.encode(v, "UTF-8").replace("+", "%20")
                            "lower" -> v.lowercase()
                            "upper" -> v.uppercase()
                            "trim" -> v.trim()
                            else -> v
                        }
                    }
                    v
                    }
                    if (missing) null else filled
                }
                else -> read(e)
            } ?: return null
            val r = field.regex ?: return value
            val m = r.find(value) ?: return null
            return m.groupValues.getOrNull(1) ?: m.value
        }
    }
}

/** Dot paths into JSON: "data.0.title", "$.items", "links.0.href". */
object JsonPaths {
    fun get(root: Any?, path: String): Any? {
        var cur: Any? = root
        val p = path.trim().removePrefix("$").removePrefix(".")
        if (p.isEmpty()) return cur
        for (seg in p.split('.')) {
            cur = when (cur) {
                is JSONObject -> if (cur.has(seg) && !cur.isNull(seg)) cur.get(seg) else return null
                is JSONArray -> seg.toIntOrNull()?.let { i -> if (i in 0 until cur.length()) cur.get(i) else null } ?: return null
                else -> return null
            }
        }
        return cur
    }

    fun text(root: Any?, path: String): String? = when (val v = get(root, path)) {
        null -> null
        is JSONObject, is JSONArray -> v.toString()
        else -> v.toString()
    }
}

/**
 * CSS selector fields: "h2" (text), "img@src" (attribute; links made absolute),
 * "@data-id" (the item's own attribute), "" or "." (the item's own text).
 */
object HtmlFields {
    private val URL_ATTRS = setOf("href", "src", "data-src", "poster", "srcset", "content", "data-href", "data-url")

    fun text(el: Element, expr: String): String? {
        val at = expr.lastIndexOf('@')
        val (sel, attr) = if (at >= 0 && !expr.substring(at + 1).contains(' ')) expr.substring(0, at).trim() to expr.substring(at + 1) else expr.trim() to null
        val target = if (sel.isEmpty() || sel == ".") el else el.selectFirst(sel) ?: return null
        return when {
            attr == null -> target.text().trim()
            attr in URL_ATTRS -> target.absUrl(attr).ifEmpty { target.attr(attr) }.takeIf { it.isNotEmpty() }
            else -> target.attr(attr).takeIf { target.hasAttr(attr) }
        }
    }
}

/** Installed extensions (files on the device) and the catalog (the repo's extensions/ folder). */
class ExtensionStore(context: Context, private val http: OkHttpClient) {
    val logins = ExtensionLogins(context)
    private val dir = File(context.filesDir, "extensions").apply { mkdirs() }

    class Installed(val spec: ExtensionSpec, val provider: ExtensionProvider)

    /** An extension file in the repo: [spec], or why it can't be used ([error]). */
    class CatalogEntry(val file: String, val spec: ExtensionSpec?, val error: String?, val text: String)

    private val installed = LinkedHashMap<String, Installed>()

    val all: List<Installed> get() = installed.values.toList()
    fun get(id: String) = installed[id]

    /** At start-up, before any saved data is read: registers installed extensions' ids. */
    fun loadInstalled(providers: Providers) {
        dir.listFiles { f -> f.name.endsWith(".json") }?.sortedBy { it.name }?.forEach { f ->
            try {
                activate(ExtensionSpec.parse(f.readText()), providers)
            } catch (e: Exception) {
                Log.w(JsonClient.TAG, "Extension ${f.name} not loaded: ${e.message}")
            }
        }
    }

    /** Installs or updates [text]. Throws [ExtensionException] with a readable reason. */
    fun install(text: String, providers: Providers): ExtensionSpec {
        val spec = ExtensionSpec.parse(text)
        activate(spec, providers)
        File(dir, "${spec.id}.json").writeText(text)
        return spec
    }

    fun uninstall(id: String, providers: Providers, prefs: Prefs) {
        val inst = installed.remove(id) ?: return
        logins.logOut(id)
        File(dir, "$id.json").delete()
        if (prefs.provider == inst.provider.id) prefs.provider = ProviderId.REDGIFS
        providers.remove(inst.provider.id)
    }

    private fun activate(spec: ExtensionSpec, providers: Providers) {
        val existing = ProviderId.find(spec.id)
        val pid = when {
            existing == null -> try {
                ProviderId.register(spec.id, spec.name, spec.prefix, locked = spec.locked, creatorsFollowable = spec.followCreators,
                    groupLabel = { g -> spec.groupLabel.replace("{id}", g).replace("{name}", g) },
                    creatorLabel = { c -> spec.creatorLabel.replace("{id}", c) })
            } catch (e: IllegalArgumentException) {
                throw ExtensionException(e.message ?: "id or prefix clashes with another source")
            }
            installed[spec.id] != null || !providers.has(existing) ->
                if (existing.prefix == spec.prefix) existing
                else throw ExtensionException("changing \"prefix\" needs the app restarting after removing the old version")
            else -> throw ExtensionException("\"id\" ${spec.id} is a built-in source")
        }
        val provider = ExtensionProvider(spec, pid, http, logins)
        installed[spec.id] = Installed(spec, provider)
        providers.put(provider)
    }

    /** The repo's extensions/ folder, each file checked. */
    suspend fun catalog(): List<CatalogEntry> = withContext(Dispatchers.IO) {
        val listing = http.newCall(Request.Builder().url(CATALOG_URL).header("Accept", "application/vnd.github+json").build()).execute().use { r ->
            if (!r.isSuccessful) throw ApiException("Couldn't list extensions (GitHub ${r.code})")
            JSONArray(r.body!!.string())
        }
        val files = (0 until listing.length()).mapNotNull { listing.optJSONObject(it) }
            .filter { it.optString("type") == "file" && it.optString("name").endsWith(".json") }
        coroutineScope {
            files.map { f ->
                async {
                    val name = f.optString("name")
                    try {
                        val text = http.newCall(Request.Builder().url(f.optString("download_url")).build()).execute().use { r ->
                            if (!r.isSuccessful) throw ApiException("download failed (${r.code})")
                            r.body!!.string()
                        }
                        try { CatalogEntry(name, ExtensionSpec.parse(text), null, text) }
                        catch (e: ExtensionException) { CatalogEntry(name, null, e.message, text) }
                    } catch (e: Exception) {
                        CatalogEntry(name, null, e.message ?: "couldn't download", "")
                    }
                }
            }.awaitAll()
        }
    }

    companion object {
        const val CATALOG_URL = "https://api.github.com/repos/matt159/surfwhack/contents/extensions?ref=main"
    }
}
