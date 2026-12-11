package com.surfwhack.tv.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.File

/*
 * Extensions: sources described by a JSON file (see extensions/README.md in the repo) rather
 * than Kotlin code. Menu → Extensions lists the files in the repo's extensions/ folder; an
 * installed one is saved on the device and runs as an [ExtensionProvider]: an
 * [ExternalProvider] whose requests, field mappings, paging, detail pages and Browse come
 * from the file, run by the engine in ExtensionEngine.kt.
 */

class ExtensionException(message: String) : Exception(message)

/** A parsed, checked extension file. */
class ExtensionSpec private constructor(val raw: JSONObject) {
    /** The default way responses are read (each response is also sniffed: JSON or HTML). */
    enum class Type { JSON, HTML }

    /** One way to read a field: an expression, template or "=literal", then an optional regex. */
    class Alt(val expr: String, val regex: Regex?)

    /** A field: alternatives tried in order (the first with a value wins), and headers its media URL needs. */
    class Field(val alts: List<Alt>, val headers: Map<String, String> = emptyMap()) {
        constructor(expr: String, regex: Regex?) : this(listOf(Alt(expr, regex)))
    }

    sealed class Paging {
        /** {page} = start, start + 1, ... until a page has no items (or [maxPages]). */
        class Pages(val start: Int, val maxPages: Int) : Paging()
        /** {offset} = start, start + step, ... until a page has no items (or [maxPages]). */
        class Offset(val start: Int, val step: Int, val maxPages: Int) : Paging()
        /** {cursor} = "" at first, then the value [next] reads from the last response. */
        class Cursor(val next: String) : Paging()
        /** The next page's URL, read by [next]; for HTML without [next], found automatically. */
        class NextUrl(val next: String?) : Paging()
        object None : Paging()
    }

    /** One HTTP call. */
    class Call(
        val url: String,
        val method: String,
        /** A template string, or a JSON object/array whose string values are templates. */
        val body: Any?,
        /** "json", "form" or "raw". */
        val bodyType: String,
        val headers: Map<String, String>,
        /** Load it in a browser view (JavaScript runs) instead of a plain request. */
        val render: RenderSpec?,
    )

    /** A request made first, whose [extract]ed values become {variables} for what follows. */
    class Step(val call: Call, val extract: Map<String, Field>)

    class Request(
        val call: Call,
        val steps: List<Step>,
        val paging: Paging,
        /** Where the results are: one or more expressions, joined. Empty = the whole response (detail). */
        val items: List<String>,
        /** Each result expands into several media (an album or carousel in one post). */
        val each: String?,
        val fields: Map<String, Field>,
        /** Headers for this request's media URLs (templates). */
        val mediaHeaders: Map<String, String>,
        val format: Type?,
        /** Where it is in the file ("feeds.explore"). */
        val where: String,
        /** This feed's own per-item detail page (else the extension-wide [ExtensionSpec.detail]). */
        val detail: Detail?,
    ) {
        val url get() = call.url
    }

    /**
     * Per-item detail page: [urlTemplate] is filled from the listed item's fields; the page is
     * read when the item is played ([lazy]) or as soon as the feed loads, and the answer is kept
     * for [cacheTtlMs] (never longer than a signed media URL stays valid).
     */
    class Detail(val urlTemplate: String, val always: Boolean, val request: Request, val lazy: Boolean, val cacheTtlMs: Long)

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
    /** Old files listed extra hosts; requests may now go to any web host. */
    val hosts: Set<String> = raw.optJSONArray("hosts").strings().toSet()
    val minIntervalMs: Long = raw.optLong("minIntervalMs", 1_000).coerceAtLeast(250)
    val locked: Boolean = raw.optBoolean("locked", true)
    /** false: the site's robots.txt is ignored (it's meant for search-engine crawlers; e.g. your own site). */
    val obeyRobots: Boolean = raw.optBoolean("robots", true)
    val followCreators: Boolean = raw.optBoolean("followCreators", true)
    val headers: Map<String, String> = raw.optJSONObject("headers").strMap()
    /** Headers every media URL of this extension needs (e.g. {"Referer": "https://site/"}). */
    val mediaHeaders: Map<String, String> = raw.optJSONObject("mediaHeaders").strMap()
    val groupNoun: String = raw.optString("groupNoun", "category")
    val creatorNoun: String = raw.optString("creatorNoun", "creator")
    val groupLabel: String = raw.optString("groupLabel", "{name}")
    val creatorLabel: String = raw.optString("creatorLabel", "{id}")
    /** {sort} values by sort mode (HOT, NEW, TOP_WEEK, TOP_MONTH, TOP_ALL) and "default". */
    val sort: Map<String, String> = raw.optJSONObject("sort").strMap()
    /** Uses page rendering somewhere (slower). */
    val renders: Boolean get() = raw.toString().contains("\"render\"")

    val detail: Detail? = raw.optJSONObject("detail")?.let { detailOf(it, "detail", alwaysByDefault = false) }

    private val feeds = raw.optJSONObject("feeds") ?: fail("\"feeds\" is missing")
    val explore: Request = request(feeds.optJSONObject("explore"), "feeds.explore", Kind.MEDIA) ?: fail("\"feeds.explore\" is missing")
    val group: Request? = request(feeds.optJSONObject("group"), "feeds.group", Kind.MEDIA)
    val creator: Request? = request(feeds.optJSONObject("creator"), "feeds.creator", Kind.MEDIA)
    val search: Request? = request(feeds.optJSONObject("search"), "feeds.search", Kind.MEDIA)

    private val groupsObj = raw.optJSONObject("groups")
    /** Fixed list of groups: {"id", "name", "image", "meta"}. */
    val staticGroups: List<JSONObject> = groupsObj?.optJSONArray("static")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }.orEmpty()
    val groupsList: Request? = request(groupsObj?.optJSONObject("list"), "groups.list", Kind.GROUP)
    val groupsSearch: Request? = request(groupsObj?.optJSONObject("search"), "groups.search", Kind.GROUP)
    /** Signing in to the site, if it has accounts. */
    val login: LoginSpec? = raw.optJSONObject("login")?.let { LoginSpec.parse(it) { m -> fail(m) } }

    /** Menu → Browse: a group's threads (or albums, posts...), each opening the creator feed. */
    val threads: Request? = request(raw.optJSONObject("browse")?.optJSONObject("threads"), "browse.threads", Kind.GROUP)

    init {
        if (!id.matches(Regex("[A-Z][A-Z0-9_]{1,30}"))) fail("\"id\" must be 2-31 CAPITALS, digits or _, starting with a letter")
        if (!prefix.matches(Regex("[a-z0-9]{1,6}:"))) fail("\"prefix\" must be 1-6 lower-case letters/digits then ':'")
        val base = baseUrl.toHttpUrlOrNull() ?: fail("\"baseUrl\" isn't a web address")
        val local = base.host == "localhost" || base.host == "127.0.0.1"
        if (base.scheme != "https" && !local) fail("\"baseUrl\" must use https")
        if (threads != null && creator == null) fail("\"browse.threads\" needs \"feeds.creator\" to open a thread")
        staticGroups.forEachIndexed { i, g -> if (g.str("id") == null) fail("\"groups.static[$i].id\" is missing") }
    }

    /** The detail page for an item listed by the request at [where] ("" = the extension-wide one). */
    fun detailFor(where: String): Detail? =
        listOfNotNull(explore, group, creator, search).firstOrNull { it.where == where }?.detail ?: detail

    private fun detailOf(d: JSONObject, where: String, alwaysByDefault: Boolean): Detail {
        val r = request(d, where, Kind.DETAIL)!!
        if (!r.fields.containsKey("video") && !r.fields.containsKey("image")) fail("\"$where.fields\" needs \"video\" or \"image\"")
        val ttl = when (val t = d.opt("cacheTtl")) {
            null -> DETAIL_TTL_MS
            is Number -> t.toLong() * 1000
            is String -> when {
                t.equals("session", true) -> Long.MAX_VALUE
                t.toLongOrNull() != null -> t.toLong() * 1000
                else -> fail("\"$where.cacheTtl\" must be seconds or \"session\"")
            }
            else -> fail("\"$where.cacheTtl\" must be seconds or \"session\"")
        }.coerceAtLeast(0)
        return Detail(d.optString("url", "{\$url}"), d.optBoolean("always", alwaysByDefault), r, d.optBoolean("lazy", true), ttl)
    }

    private enum class Kind { MEDIA, GROUP, DETAIL }

    private fun call(o: JSONObject, where: String, urlRequired: Boolean = true): Call {
        val url = o.str("url") ?: if (urlRequired) fail("\"$where.url\" is missing") else ""
        val body = if (o.has("body") && !o.isNull("body")) o.get("body") else null
        if (body != null && body !is String && body !is JSONObject && body !is JSONArray) fail("\"$where.body\" must be text or JSON")
        val method = o.optString("method", if (body != null) "POST" else "GET").uppercase()
        if (method !in METHODS) fail("\"$where.method\" must be one of ${METHODS.joinToString()}")
        val bodyType = o.optString("bodyType", if (body is String) "form" else "json").lowercase()
        if (bodyType !in setOf("json", "form", "raw")) fail("\"$where.bodyType\" must be json, form or raw")
        val render = when (val r = o.opt("render")) {
            is JSONObject -> RenderSpec(r.str("waitFor"), r.str("click"), r.optInt("clicks", 1).coerceIn(1, 50), r.str("then"),
                r.optLong("timeoutMs", 20_000).coerceIn(2_000, 60_000))
            true -> RenderSpec(null, null, 1, null, 20_000)
            null, false -> null
            else -> fail("\"$where.render\" must be true or {\"waitFor\", \"click\", \"then\"}")
        }
        return Call(url, method, body, bodyType, o.optJSONObject("headers").strMap(), render)
    }

    private fun field(v: Any?, where: String): Field {
        fun alt(x: Any?, regex: Regex?): List<Alt> = when (x) {
            is String -> listOf(Alt(x, regex))
            is JSONArray -> (0 until x.length()).flatMap { i ->
                when (val e = x.opt(i)) {
                    is String -> listOf(Alt(e, regex))
                    is JSONObject -> field(e, "$where[$i]").alts
                    else -> fail("\"$where[$i]\" must be text or {\"value\", \"regex\"}")
                }
            }
            else -> fail("\"$where.value\" must be text or a list")
        }
        return when (v) {
            is String -> Field(listOf(Alt(v, null)))
            is JSONArray -> Field(alt(v, null))
            is JSONObject -> {
                val regex = v.str("regex")?.let { r -> runCatching { Regex(r) }.getOrElse { fail("\"$where.regex\" isn't a valid regex") } }
                if (!v.has("value")) fail("\"$where.value\" is missing")
                Field(alt(v.get("value"), regex), v.optJSONObject("headers").strMap())
            }
            else -> fail("\"$where\" must be text, a list, or {\"value\", \"regex\"}")
        }
    }

    private fun fields(o: JSONObject?, where: String): Map<String, Field> =
        o?.let { fo -> fo.keys().asSequence().associateWith { k -> field(fo.get(k), "$where.$k") } }.orEmpty()

    private fun request(o: JSONObject?, where: String, kind: Kind): Request? {
        o ?: return null
        val c = call(o, where, urlRequired = kind != Kind.DETAIL)
        val items = when (val i = o.opt("items")) {
            is String -> listOf(i)
            is JSONArray -> i.strings()
            null -> if (kind == Kind.DETAIL) emptyList() else fail("\"$where.items\" is missing")
            else -> fail("\"$where.items\" must be text or a list")
        }
        val fo = o.optJSONObject("fields") ?: fail("\"$where.fields\" is missing")
        val fields = fields(fo, "$where.fields")
        if (kind != Kind.DETAIL && !fields.containsKey("id")) fail("\"$where.fields.id\" is missing")
        val own = if (kind == Kind.MEDIA) o.optJSONObject("detail")?.let { detailOf(it, "$where.detail", alwaysByDefault = true) } else null
        if (kind == Kind.MEDIA && own == null && detail == null && !fields.containsKey("video") && !fields.containsKey("image"))
            fail("\"$where.fields\" needs \"video\" or \"image\" (or a \"detail\" page that has them)")
        if (kind == Kind.GROUP && !fields.containsKey("name") && !fields.containsKey("title")) fail("\"$where.fields\" needs \"name\" or \"title\"")
        val p = o.optJSONObject("paging")
        val paging = when (p?.optString("type")?.lowercase()) {
            null, "", "none" -> Paging.None
            "page" -> Paging.Pages(p.optInt("start", 1), p.optInt("maxPages", 100).coerceIn(1, 1000))
            "offset" -> Paging.Offset(p.optInt("start", 0), p.optInt("step", 20).coerceAtLeast(1), p.optInt("maxPages", 100).coerceIn(1, 1000))
            "cursor" -> Paging.Cursor(p.str("next") ?: fail("\"$where.paging.next\" is missing"))
            "nexturl", "next" -> Paging.NextUrl(p.str("next"))
            else -> fail("\"$where.paging.type\" must be page, offset, cursor, nextUrl or none")
        }
        val steps = o.optJSONArray("steps")?.let { a ->
            (0 until a.length()).map { i ->
                val so = a.optJSONObject(i) ?: fail("\"$where.steps[$i]\" must be an object")
                Step(call(so, "$where.steps[$i]"), fields(so.optJSONObject("extract") ?: fail("\"$where.steps[$i].extract\" is missing"), "$where.steps[$i].extract"))
            }
        }.orEmpty()
        val format = when (o.optString("format").lowercase()) {
            "" , "auto" -> null
            "json" -> Type.JSON
            "html" -> Type.HTML
            else -> fail("\"$where.format\" must be json, html or auto")
        }
        return Request(c, steps, paging, items, o.str("each"), fields, o.optJSONObject("mediaHeaders").strMap(), format, where, own)
    }

    companion object {
        const val SCHEMA = 2
        /** How long a detail page's answer is kept unless "cacheTtl" says otherwise. */
        const val DETAIL_TTL_MS = 20 * 60_000L
        private val METHODS = listOf("GET", "POST", "PUT", "PATCH", "DELETE")

        fun parse(text: String): ExtensionSpec {
            val o = try { JSONObject(text) } catch (e: Exception) { fail("not valid JSON (${e.message})") }
            val schema = o.optInt("schema", 1)
            if (schema > SCHEMA) fail("needs a newer version of the app (schema $schema)")
            return ExtensionSpec(o)
        }

        private fun JSONObject.str(k: String): String? = optString(k).takeIf { has(k) && !isNull(k) && it.isNotBlank() }
        private fun JSONObject?.strMap(): Map<String, String> = this?.let { m -> m.keys().asSequence().associateWith { m.optString(it) } }.orEmpty()
        private fun fail(msg: String): Nothing = throw ExtensionException(msg)
    }
}

/**
 * Values for one result: its [fields] read from [node], with {variables} from [vars], other
 * fields as {$name} (and regex groups as {$name.1}), and the enclosing result as ^expr /
 * {^expr} when this is an "each" child ([parent]; missing fields fall back to it).
 */
class FieldScope(
    val node: Any?,
    val vars: Map<String, String>,
    private val fields: Map<String, ExtensionSpec.Field>,
    val parent: FieldScope? = null,
) {
    private val values = HashMap<String, String?>()
    private val groups = HashMap<String, List<String>>()
    private val busy = HashSet<String>()

    fun has(name: String) = fields.containsKey(name)

    fun field(name: String): String? {
        if (values.containsKey(name)) return values[name]
        val f = fields[name] ?: return parent?.field(name)
        if (!busy.add(name)) return null // a field that refers to itself
        var out: String? = null
        for (alt in f.alts) {
            val v = evalAlt(name, alt)
            if (!v.isNullOrEmpty()) { out = v; break }
        }
        busy.remove(name)
        if (out == null) out = parent?.field(name)
        values[name] = out
        return out
    }

    /** Headers named on [name]'s field, filled in. */
    fun headersOf(name: String): Map<String, String> = fields[name]?.headers.orEmpty().fill()

    fun Map<String, String>.fill(): Map<String, String> = mapNotNull { (k, v) -> Templates.fill(v, ::resolve)?.let { k to it } }.toMap()

    private fun evalAlt(name: String, alt: ExtensionSpec.Alt): String? {
        val e = alt.expr
        val re = alt.regex
        if (re != null && !e.startsWith("=") && !e.startsWith("^") && !Templates.has(e)) {
            // A regex over HTML tries every element the selector matches ("script@html").
            for (t in Exprs.texts(node, e)) {
                val m = re.find(t) ?: continue
                groups[name] = m.groupValues
                return m.groupValues.getOrNull(1) ?: m.value
            }
            return null
        }
        val v = when {
            e.startsWith("=") -> e.substring(1)
            Templates.has(e) -> Templates.fill(e, ::resolve)
            else -> read(e)
        } ?: return null
        val r = alt.regex ?: return v.also { groups[name] = listOf(it) }
        val m = r.find(v) ?: return null
        groups[name] = m.groupValues
        return m.groupValues.getOrNull(1) ?: m.value
    }

    /** An expression against this result (^ = the enclosing one). */
    fun read(expr: String): String? =
        if (expr.startsWith("^")) parent?.read(expr.substring(1)) else Exprs.text(node, expr)

    /**
     * A {placeholder}: $field, $field.N, ^..., a field of this result by name ({id}; not inside
     * its own definition), a variable, or an expression.
     */
    fun resolve(key: String): String? {
        if (key.length > 1 && key[0] == '$' && key[1].isLetter()) {
            val ref = key.substring(1)
            val name = ref.substringBefore('.')
            val v = field(name) ?: return null
            val n = ref.substringAfter('.', "").ifEmpty { return v }.toIntOrNull() ?: return null
            return groups[name]?.getOrNull(n)
        }
        if (key.startsWith("^")) return parent?.resolve(key.substring(1))
        if (fields.containsKey(key) && key !in busy) field(key)?.let { return it }
        vars[key]?.let { return it }
        return read(key)
    }
}

/** A source run from an [ExtensionSpec]. */
class ExtensionProvider(
    val spec: ExtensionSpec,
    id: ProviderId,
    http: OkHttpClient,
    private val logins: ExtensionLogins? = null,
    renderer: PageRenderer? = null,
) : ExternalProvider(id) {
    /** With a login, requests carry the site's saved cookies. */
    private val client = if (spec.login != null && logins != null) http.newBuilder().cookieJar(logins.jar(spec.id)).build() else http
    private val net = ExtensionHttp(client, spec.name, spec.minIntervalMs, spec.obeyRobots, renderer)
    private val base: HttpUrl = spec.baseUrl.toHttpUrl()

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

    private suspend fun media(req: ExtensionSpec.Request, vars: Map<String, String>, cursor: String?): CursorPage<MediaItem> {
        val page = fetch(req, vars, cursor) { scope, index -> toMedia(req, scope, index) }
        val detail = req.detail ?: spec.detail
        if (detail == null || detail.lazy) return page
        // "lazy": false — read every detail page now (paced like any request). One that fails
        // is left to be read again when it's played.
        return CursorPage(page.items.map { item ->
            if (!item.needsResolve) item
            else try { resolve(item) } catch (e: ApiException) { item } catch (e: java.io.IOException) { item }
        }, page.next)
    }

    private fun toMedia(req: ExtensionSpec.Request, s: FieldScope, index: Int): MediaItem? {
        var raw = s.field("id")?.takeIf { it.isNotBlank() } ?: return null
        if (index >= 0 && raw == s.parent?.field("id")) raw = "$raw#$index"
        val kindText = s.field("kind")?.lowercase()
        val video = s.field("video").orEmpty()
        val image = s.field("image").orEmpty()
        val detail = req.detail ?: spec.detail
        val isVideo = when {
            kindText != null && "video" in kindText -> true
            kindText != null && ("image" in kindText || "photo" in kindText || "picture" in kindText) -> false
            kindText != null && detail == null -> return null // e.g. audio: not shown
            video.isNotEmpty() -> true
            image.isNotEmpty() -> false
            detail != null -> detail.request.fields.containsKey("video")
            else -> return null
        }
        val hd = if (isVideo) video else image
        val needsDetail = detail != null && (detail.always || hd.isEmpty())
        if (hd.isEmpty() && !needsDetail) return null
        val detailUrl = if (!needsDetail) "" else {
            val u = Templates.fill(detail!!.urlTemplate, s::resolve)?.takeIf { it.isNotBlank() } ?: return null
            (s.vars["response.url"]?.toHttpUrlOrNull() ?: base).resolve(u)?.toString() ?: return null
        }
        val sd = (if (isVideo) s.field("videoSd") else s.field("imageSd")).orEmpty().ifEmpty { hd }
        val thumb = s.field("thumb").orEmpty().ifEmpty { if (isVideo) "" else hd }
        val creator = s.field("creator").orEmpty()
        val headers = with(s) { spec.mediaHeaders.fill() + req.mediaHeaders.fill() } + MEDIA_FIELDS.flatMap { s.headersOf(it).entries }.associate { it.key to it.value }
        return MediaItem(
            id = mediaId(raw),
            creator = creator,
            title = s.field("title").orEmpty(),
            niches = listOfNotNull(s.field("group")?.takeIf { it.isNotBlank() }),
            kind = if (isVideo) MediaKind.VIDEO else MediaKind.IMAGE,
            hdUrl = hd,
            sdUrl = sd,
            thumb = thumb,
            poster = s.field("poster").orEmpty().ifEmpty { thumb },
            width = s.field("width")?.toDoubleOrNull()?.toInt() ?: 0,
            height = s.field("height")?.toDoubleOrNull()?.toInt() ?: 0,
            hasAudio = s.field("audio")?.let { it.equals("true", true) || it == "1" } ?: isVideo,
            durationSec = s.field("duration")?.toFloatOrNull() ?: 0f,
            provider = id,
            creatorName = s.field("creatorName").orEmpty().ifEmpty { if (creator.isNotEmpty()) id.creatorLabel(creator) else "" },
            headers = headers,
            detailUrl = detailUrl,
            detailVia = if (detailUrl.isNotEmpty() && req.detail != null) req.where else "",
        )
    }

    // ---- detail pages ------------------------------------------------------------------------

    /** Resolved items by key, with when each answer stops being good. */
    private val resolved = object : LinkedHashMap<String, Pair<Long, MediaItem>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, MediaItem>>?) = size > 300
    }

    override fun resolvedNow(item: MediaItem): MediaItem? {
        if (!item.needsResolve) return item
        return synchronized(resolved) { resolved[item.key]?.takeIf { System.currentTimeMillis() < it.first }?.second }
    }

    /**
     * Reads [item]'s detail page and merges it in: the page's fields win, and anything it lacks
     * keeps the listed value (with no video or picture found, the listed picture stands).
     */
    override suspend fun resolve(item: MediaItem): MediaItem {
        resolvedNow(item)?.let { return it }
        val detail = spec.detailFor(item.detailVia) ?: return item.copy(detailUrl = "", detailVia = "")
        val req = detail.request
        // The listed item's values, for the detail request's templates ({id}, {url}, {title}...).
        val vars = baseVars() + mapOf(
            "id" to item.id.removePrefix(id.prefix), "url" to item.detailUrl, "detailUrl" to item.detailUrl,
            "title" to item.title, "creator" to item.creator, "thumb" to item.thumb, "poster" to item.poster,
            "group" to item.niches.firstOrNull().orEmpty(),
            (if (item.kind == MediaKind.VIDEO) "video" else "image") to item.hdUrl,
        ).filterValues { it.isNotEmpty() }
        val stepVars = runSteps(req.steps, vars)
        val loaded = load(req.call, stepVars, req.format, urlOverride = item.detailUrl)
        val node = req.items.firstNotNullOfOrNull { Exprs.list(loaded.root, it).firstOrNull() } ?: loaded.root
        val s = FieldScope(node, loaded.vars, req.fields)
        val kindText = s.field("kind")?.lowercase()
        val video = s.field("video").orEmpty().ifEmpty { if (item.kind == MediaKind.VIDEO) item.hdUrl else "" }
        val image = s.field("image").orEmpty().ifEmpty { if (item.kind == MediaKind.IMAGE) item.hdUrl else "" }
        var isVideo = when {
            kindText != null && "video" in kindText -> video.isNotEmpty() || image.isEmpty()
            kindText != null && ("image" in kindText || "photo" in kindText) -> image.isEmpty() && video.isNotEmpty()
            video.isNotEmpty() -> true
            image.isNotEmpty() -> false
            else -> item.kind == MediaKind.VIDEO
        }
        var hd = if (isVideo) video else image
        val thumb = s.field("thumb") ?: item.thumb
        val poster = s.field("poster") ?: item.poster.ifEmpty { thumb }
        if (hd.isEmpty()) {
            // Nothing playable on the page: the listing's picture stands, if it had one.
            hd = item.poster.ifEmpty { item.thumb }.ifEmpty { poster }.ifEmpty { thumb }
            if (hd.isEmpty()) throw ApiException("Couldn't find the ${if (isVideo) "video" else "picture"} on its ${spec.name} page")
            isVideo = false
        }
        val sd = (if (isVideo) s.field("videoSd") else s.field("imageSd")).orEmpty().ifEmpty { hd }
        // The page's own Referer/Origin go with its media too, unless mediaHeaders say otherwise.
        val get = { k: String -> stepVars[k] }
        val inherited = req.call.headers.filterKeys { it.equals("Referer", true) || it.equals("Origin", true) }
            .mapNotNull { (k, v) -> Templates.fill(v, get)?.let { k to it } }.toMap()
        val headers = inherited + item.headers + with(s) { req.mediaHeaders.fill() } +
            MEDIA_FIELDS.flatMap { s.headersOf(it).entries }.associate { it.key to it.value }
        val out = item.copy(
            kind = if (isVideo) MediaKind.VIDEO else MediaKind.IMAGE,
            hdUrl = hd,
            sdUrl = sd,
            thumb = thumb,
            poster = poster,
            title = s.field("title") ?: item.title,
            creator = s.field("creator") ?: item.creator,
            creatorName = s.field("creatorName") ?: item.creatorName,
            width = s.field("width")?.toDoubleOrNull()?.toInt() ?: item.width,
            height = s.field("height")?.toDoubleOrNull()?.toInt() ?: item.height,
            durationSec = s.field("duration")?.toFloatOrNull() ?: item.durationSec,
            hasAudio = s.field("audio")?.let { it.equals("true", true) || it == "1" } ?: if (item.kind == MediaKind.VIDEO) item.hasAudio else isVideo,
            headers = headers,
            detailUrl = "",
            detailVia = "",
        )
        val now = System.currentTimeMillis()
        val until = minOf(
            if (detail.cacheTtlMs == Long.MAX_VALUE) Long.MAX_VALUE else now + detail.cacheTtlMs,
            signedUntil(hd)?.let { it - 60_000 } ?: Long.MAX_VALUE,
        )
        if (until > now) synchronized(resolved) { resolved[item.key] = until to out }
        return out
    }

    // ---- browse page and Menu → Browse ---------------------------------------------------

    private fun staticGroups() = spec.staticGroups.map { g ->
        val gid = g.optString("id")
        groupOf(gid, labelFor(gid, g.optString("name").ifEmpty { gid }), g.optString("meta")).copy(image = g.optString("image"))
    }

    private fun labelFor(groupId: String, name: String) = spec.groupLabel.replace("{id}", groupId).replace("{name}", name)

    private fun toGroup(s: FieldScope): Followable? {
        val gid = s.field("id")?.takeIf { it.isNotBlank() } ?: return null
        val name = s.field("name") ?: s.field("title") ?: gid
        return groupOf(gid, labelFor(gid, name), s.field("meta").orEmpty()).copy(image = s.field("image").orEmpty())
    }

    override suspend fun listGroups(cursor: String?): CursorPage<Followable> = when {
        spec.groupsList != null -> fetch(spec.groupsList, emptyMap(), cursor) { s, _ -> toGroup(s) }
        else -> CursorPage(if (cursor == null) staticGroups() else emptyList(), null)
    }

    override suspend fun findGroups(query: String, cursor: String?): CursorPage<Followable> = when {
        spec.groupsSearch != null -> fetch(spec.groupsSearch, mapOf("query" to query), cursor) { s, _ -> toGroup(s) }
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
        val p = fetch(threads, mapOf("group" to gid), cursors[page]) { s, _ ->
            val tid = s.field("id")?.takeIf { it.isNotBlank() } ?: return@fetch null
            val title = s.field("title") ?: s.field("name") ?: tid
            BrowseNode.gallery(title.take(80), FeedSource.Creator(tid, id), s.field("meta").orEmpty(), s.field("image").orEmpty(),
                follow = if (id.creatorsFollowable) creatorOf(tid, title) else null)
        }
        if (p.next != null) cursors[page + 1] = p.next
        val all = if (page == 1 && spec.group != null) {
            val g = groupOf(gid, labelFor(gid, gid))
            listOf(BrowseNode.gallery("▶  Everything in ${g.name}", g.source, follow = g)) + p.items
        } else p.items
        return BrowseLevel(all, if (p.next != null) page + 1 else null)
    }

    // ---- the request engine --------------------------------------------------------------

    /** A response, parsed: [root] is a Jsoup Document or a JSON value. */
    private class Loaded(val page: FetchedPage, val root: Any?, val vars: Map<String, String>)

    private fun baseVars(): Map<String, String> = mapOf(
        "baseUrl" to spec.baseUrl.trimEnd('/'),
        "now" to (System.currentTimeMillis() / 1000).toString(),
        "nowms" to System.currentTimeMillis().toString(),
    ) + (logins?.token(spec.id)?.takeIf { isLoggedIn }?.let { mapOf("token" to it) } ?: emptyMap())

    private suspend fun load(call: ExtensionSpec.Call, vars: Map<String, String>, format: ExtensionSpec.Type?, urlOverride: String? = null): Loaded {
        val get = { k: String -> vars[k] }
        val text = urlOverride ?: Templates.fill(call.url, get, encode = true, keepMissing = true)!!
        val url = base.resolve(text)?.takeIf { it.scheme == "https" || it.scheme == "http" }
            ?: throw ApiException("Bad address for ${spec.name}: $text")
        val headers = (spec.headers + call.headers).mapValues { Templates.fill(it.value, get, keepMissing = true)!! } + loginHeaders()
        val page = authed {
            if (call.render != null) {
                val cookies = client.cookieJar.loadForRequest(url).joinToString("; ") { "${it.name}=${it.value}" }.ifEmpty { null }
                net.render(url, headers, cookies, call.render)
            } else net.send(url, call.method, body(call, get, headers), headers)
        }
        val root = withContext(Dispatchers.Default) { parse(page, format) }
        val loaded = Loaded(page, root, vars + page.vars())
        spec.login?.loggedOutWhen?.let { if (Exprs.value(root, it) != null) loggedOut() }
        return loaded
    }

    private fun parse(page: FetchedPage, format: ExtensionSpec.Type?): Any? {
        val t = page.text.trimStart()
        val isJson = when (format) {
            ExtensionSpec.Type.JSON -> true
            ExtensionSpec.Type.HTML -> false
            null -> "json" in page.contentType || t.startsWith("{") || t.startsWith("[")
        }
        if (isJson) {
            if (t.startsWith("<")) throw ApiException("${spec.name} sent a web page instead of data (it may want a login, age check or captcha).")
            return Exprs.parseJson(t) ?: throw ApiException("${spec.name} sent data the app couldn't read")
        }
        return Jsoup.parse(page.text, page.url.toString())
    }

    private fun body(call: ExtensionSpec.Call, get: (String) -> String?, headers: Map<String, String>): RequestBody? {
        val b = call.body ?: return null
        val contentType = headers.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value
        return when {
            b is JSONObject && call.bodyType == "form" -> FormBody.Builder().apply {
                b.keys().forEach { k -> add(k, Templates.fill(b.optString(k), get, keepMissing = true)!!) }
            }.build()
            b is JSONObject || b is JSONArray -> fillJson(b, get).toString().toRequestBody((contentType ?: "application/json").toMediaType())
            else -> Templates.fill(b.toString(), get, keepMissing = true)!!.toRequestBody(
                (contentType ?: when (call.bodyType) {
                    "json" -> "application/json"
                    "form" -> "application/x-www-form-urlencoded"
                    else -> "text/plain; charset=utf-8"
                }).toMediaType()
            )
        }
    }

    private fun fillJson(v: Any?, get: (String) -> String?): Any? = when (v) {
        is JSONObject -> JSONObject().also { o -> v.keys().forEach { k -> o.put(k, fillJson(v.get(k), get)) } }
        is JSONArray -> JSONArray().also { a -> (0 until v.length()).forEach { a.put(fillJson(v.get(it), get)) } }
        is String -> Templates.typed(v, get) ?: JSONObject.NULL
        else -> v
    }

    private val stepCache = HashMap<String, Pair<Long, Map<String, String>>>()

    /** Runs [steps] in order; each one's extracted values join the variables. */
    private suspend fun runSteps(steps: List<ExtensionSpec.Step>, vars: Map<String, String>): Map<String, String> {
        var cur = vars
        for (step in steps) {
            val get = { k: String -> cur[k] }
            val key = step.call.method + " " + Templates.fill(step.call.url, get, encode = true, keepMissing = true) + " " +
                (step.call.body?.let { Templates.fill(it.toString(), get, keepMissing = true) } ?: "")
            val cached = synchronized(stepCache) { stepCache[key]?.takeIf { System.currentTimeMillis() - it.first < STEP_TTL_MS }?.second }
            val extracted = cached ?: run {
                val loaded = load(step.call, cur, null)
                val s = FieldScope(loaded.root, loaded.vars, step.extract)
                step.extract.keys.associateWith { name ->
                    s.field(name) ?: throw ApiException("${spec.name}: couldn't find \"$name\" (step ${steps.indexOf(step) + 1})")
                }.also { synchronized(stepCache) { stepCache[key] = System.currentTimeMillis() to it } }
            }
            cur = cur + extracted
        }
        return cur
    }

    /**
     * Runs [req] for one page and maps each result with [map] (index ≥ 0 for "each" children).
     * [cursor] is this engine's own: a page number, offset, cursor value or next-page URL.
     */
    private suspend fun <T> fetch(
        req: ExtensionSpec.Request, extra: Map<String, String>, cursor: String?, map: (FieldScope, Int) -> T?,
    ): CursorPage<T> {
        val paging = req.paging
        val vars = HashMap(baseVars() + extra)
        var pageNo = 1
        var offset = 0
        when (paging) {
            is ExtensionSpec.Paging.Pages -> { pageNo = cursor?.toIntOrNull() ?: paging.start; vars["page"] = pageNo.toString() }
            is ExtensionSpec.Paging.Offset -> {
                offset = cursor?.toIntOrNull() ?: paging.start
                pageNo = (offset - paging.start) / paging.step + 1
                vars["offset"] = offset.toString(); vars["page"] = pageNo.toString()
            }
            is ExtensionSpec.Paging.Cursor -> vars["cursor"] = cursor.orEmpty()
            else -> vars["page"] = "1"
        }
        val withSteps = runSteps(req.steps, vars)
        val loaded = load(req.call, withSteps, req.format, urlOverride = if (paging is ExtensionSpec.Paging.NextUrl) cursor else null)
        val out = ArrayList<T>()
        withContext(Dispatchers.Default) {
            val nodes = req.items.flatMap { Exprs.list(loaded.root, it) }
            nodes.forEach { node ->
                val scope = FieldScope(node, loaded.vars, req.fields)
                if (req.each == null) map(scope, -1)?.let(out::add)
                else Exprs.list(node, req.each).forEachIndexed { i, child ->
                    map(FieldScope(child, loaded.vars, req.fields, parent = scope), i)?.let(out::add)
                }
            }
        }
        val rootScope = FieldScope(loaded.root, loaded.vars, emptyMap())
        fun readNext(expr: String) = (if (Templates.has(expr)) Templates.fill(expr, rootScope::resolve) else rootScope.read(expr))?.takeIf { it.isNotBlank() }
        var next: String? = when (paging) {
            is ExtensionSpec.Paging.Pages -> if (out.isNotEmpty() && pageNo - paging.start + 1 < paging.maxPages) (pageNo + 1).toString() else null
            is ExtensionSpec.Paging.Offset -> if (out.isNotEmpty() && pageNo < paging.maxPages) (offset + paging.step).toString() else null
            is ExtensionSpec.Paging.Cursor -> readNext(paging.next)
            is ExtensionSpec.Paging.NextUrl -> {
                val n = paging.next?.let(::readNext) ?: (loaded.root as? Document)?.let(::autoNext)
                n?.let { loaded.page.url.resolve(it)?.toString() }
            }
            ExtensionSpec.Paging.None -> null
        }
        if (next == cursor || next == loaded.page.url.toString()) next = null // a site repeating its last page
        return CursorPage(out, next)
    }

    /** rel="next" links, then links saying "Next", "›", "»"... */
    private fun autoNext(doc: Document): String? {
        val here = doc.location()
        val candidates = sequence {
            yieldAll(doc.select("link[rel~=(?i)\\bnext\\b], a[rel~=(?i)\\bnext\\b]"))
            yieldAll(doc.select("a[href]").filter { it.text().trim().lowercase() in NEXT_TEXTS })
        }
        return candidates.firstNotNullOfOrNull { e -> e.absUrl("href").takeIf { it.isNotEmpty() && it != here } }
    }

    /** A refusal (401/403) from a site with a login means it wants one. */
    private inline fun <R> authed(block: () -> R): R = try {
        block()
    } catch (e: ApiException) {
        if (hasLogin && (e.status == 401 || e.status == 403)) loggedOut(e.status) else throw e
    }

    companion object {
        private val MEDIA_FIELDS = listOf("video", "videoSd", "image", "imageSd", "thumb", "poster")
        private val NEXT_TEXTS = setOf("next", "next page", "next ›", "next »", "next >", "›", "»", "older posts", "older", "load more")
        private const val STEP_TTL_MS = 10 * 60_000L
        private val EXPIRY_PARAMS = listOf("expires", "expire", "expiry", "exp", "e", "validto", "valid_to", "deadline", "ttl_until")

        /** When a signed media URL stops working (a Unix time in ?expires=, ?e=...), in ms; null if it doesn't say. */
        fun signedUntil(url: String): Long? {
            val u = url.toHttpUrlOrNull() ?: return null
            for (name in u.queryParameterNames) {
                if (name.lowercase() !in EXPIRY_PARAMS) continue
                val n = u.queryParameter(name)?.toLongOrNull() ?: continue
                when (n.toString().length) {
                    10 -> return n * 1000
                    13 -> return n
                }
            }
            return null
        }

        /** Fills {name} placeholders in a request URL, URL-encoding each value. */
        fun fill(template: String, vars: Map<String, String>): String =
            Templates.fill(template, { vars[it] }, encode = true, keepMissing = true)!!

        /** One field, read by [read] (expressions and template names alike). */
        fun eval(field: ExtensionSpec.Field, read: (String) -> String?): String? {
            for (alt in field.alts) {
                val e = alt.expr
                val v = when {
                    e.startsWith("=") -> e.substring(1)
                    Templates.has(e) -> Templates.fill(e, read)
                    else -> read(e)
                } ?: continue
                val r = alt.regex ?: return v
                val m = r.find(v) ?: continue
                return m.groupValues.getOrNull(1) ?: m.value
            }
            return null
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

    fun text(root: Any?, path: String): String? = Exprs.toText(get(root, path))
}

/** CSS selector fields on an element; see [Exprs]. */
object HtmlFields {
    fun text(el: Element, expr: String): String? = Exprs.text(el, expr)
}

/** Installed extensions (files on the device) and the catalog (the repo's extensions/ folder). */
class ExtensionStore(context: Context, private val http: OkHttpClient) {
    val logins = ExtensionLogins(context)
    /** Browser view for extensions that "render" pages; set by the app before [loadInstalled]. */
    var renderer: PageRenderer? = null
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
        val provider = ExtensionProvider(spec, pid, http, logins, renderer)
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
