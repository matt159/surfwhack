package com.surfwhack.tv.data

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * A site's robots.txt, read as RFC 9309 says, for deciding whether the app may fetch a page.
 *
 * - The group naming our product token ([HtmlClient.ROBOTS_AGENT]) applies; failing that,
 *   the "*" group; several matching groups are merged.
 * - The longest matching Allow/Disallow pattern wins; on a tie, Allow wins.
 * - Patterns support "*" (anything) and a trailing "$" (end of URL).
 * - Crawl-delay (not in the RFC, but widely used) is honoured as a minimum gap.
 */
class RobotsTxt private constructor(
    private val rules: List<Rule>,
    /** Seconds between requests the site asked for, or null. */
    val crawlDelaySeconds: Double?,
    /** Everything forbidden (robots.txt unreachable because of a server error). */
    private val disallowAll: Boolean = false,
) {
    private class Rule(val allow: Boolean, val pattern: String) {
        val regex: Regex = toRegex(pattern)
    }

    /** May the app fetch [pathAndQuery] (e.g. "/a/b?page=2")? */
    fun isAllowed(pathAndQuery: String): Boolean {
        if (pathAndQuery == "/robots.txt") return true
        if (disallowAll) return false
        val path = pathAndQuery.ifEmpty { "/" }
        var best: Rule? = null
        for (r in rules) {
            if (!r.regex.containsMatchIn(path)) continue
            val b = best
            if (b == null || r.pattern.length > b.pattern.length || (r.pattern.length == b.pattern.length && r.allow && !b.allow)) best = r
        }
        return best?.allow ?: true
    }

    companion object {
        /** No robots.txt (404 etc.): everything is allowed. */
        val ALLOW_ALL = RobotsTxt(emptyList(), null)

        /** robots.txt couldn't be read because of a server error: assume nothing is allowed. */
        val DISALLOW_ALL = RobotsTxt(emptyList(), null, disallowAll = true)

        fun parse(text: String, agent: String): RobotsTxt {
            class Group(val agents: MutableList<String> = ArrayList(), val rules: MutableList<Rule> = ArrayList(), var delay: Double? = null)

            val groups = ArrayList<Group>()
            var current: Group? = null
            var lastWasAgent = false
            for (raw in text.lineSequence()) {
                val line = raw.substringBefore('#').trim()
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val key = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                when (key) {
                    "user-agent" -> {
                        // Consecutive user-agent lines share one group.
                        if (current == null || !lastWasAgent) current = Group().also { groups += it }
                        current.agents += value.lowercase()
                        lastWasAgent = true
                    }
                    "allow", "disallow" -> {
                        lastWasAgent = false
                        val g = current ?: continue // rules before any user-agent are ignored
                        if (value.isEmpty()) continue // "Disallow:" with nothing = no rule
                        g.rules += Rule(key == "allow", if (value.startsWith("/") || value.startsWith("*")) value else "/$value")
                    }
                    "crawl-delay" -> {
                        lastWasAgent = false
                        current?.delay = value.toDoubleOrNull()?.takeIf { it >= 0 }
                    }
                    else -> lastWasAgent = false // sitemap etc.
                }
            }
            val token = agent.lowercase()
            val mine = groups.filter { g -> g.agents.any { it == token } }
            val chosen = mine.ifEmpty { groups.filter { g -> g.agents.any { it == "*" } } }
            return RobotsTxt(chosen.flatMap { it.rules }, chosen.mapNotNull { it.delay }.maxOrNull())
        }

        private fun toRegex(pattern: String): Regex {
            val anchored = pattern.endsWith("$")
            val body = if (anchored) pattern.dropLast(1) else pattern
            val sb = StringBuilder("^")
            for (c in body) {
                if (c == '*') sb.append(".*") else sb.append(Regex.escape(c.toString()))
            }
            if (anchored) sb.append("$")
            return Regex(sb.toString())
        }
    }
}

/**
 * Downloads and caches robots.txt per site (scheme + host + port), for [HtmlClient] and for
 * [JsonClient]s that are asked to obey it. A 4xx robots.txt means no restrictions; a server
 * error or no connection means nothing may be fetched for now (retried after 10 minutes).
 */
class RobotsGate(private val http: OkHttpClient, private val siteName: String) {
    private val lock = Mutex()
    private val cache = HashMap<String, Pair<Long, RobotsTxt>>()

    private fun origin(url: HttpUrl) = "${url.scheme}://${url.host}:${url.port}"

    /** Whether [url]'s robots.txt is cached (so asking won't make a request). */
    suspend fun isCached(url: HttpUrl) = lock.withLock {
        cache[origin(url)]?.let { System.currentTimeMillis() < it.first } == true
    }

    suspend fun rulesFor(url: HttpUrl): RobotsTxt = lock.withLock {
        val key = origin(url)
        cache[key]?.takeIf { System.currentTimeMillis() < it.first }?.let { return@withLock it.second }
        val robotsUrl = url.newBuilder().encodedPath("/robots.txt").query(null).fragment(null).build()
        val (rules, keepMs) = try {
            withContext(Dispatchers.IO) {
                http.newCall(Request.Builder().url(robotsUrl).build()).execute().use { r ->
                    when {
                        r.isSuccessful -> RobotsTxt.parse(readRobots(r), HtmlClient.ROBOTS_AGENT) to DAY_MS
                        r.code in 400..499 -> RobotsTxt.ALLOW_ALL to DAY_MS
                        else -> {
                            Log.w(JsonClient.TAG, "$siteName robots.txt: HTTP ${r.code}; not fetching until it can be read")
                            RobotsTxt.DISALLOW_ALL to RETRY_MS
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(JsonClient.TAG, "$siteName robots.txt unreachable: ${e.message}")
            RobotsTxt.DISALLOW_ALL to RETRY_MS
        }
        cache[key] = (System.currentTimeMillis() + keepMs) to rules
        rules
    }

    /** Throws [ApiException] if robots.txt forbids [url]. */
    suspend fun check(url: HttpUrl): RobotsTxt {
        val rules = rulesFor(url)
        val pathAndQuery = url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
        if (!rules.isAllowed(pathAndQuery)) {
            Log.w(JsonClient.TAG, "$siteName: robots.txt disallows $pathAndQuery")
            throw ApiException("$siteName doesn't allow apps to read that page (robots.txt).")
        }
        return rules
    }

    private fun readRobots(r: Response): String {
        val source = r.body?.source() ?: return ""
        source.request(512L * 1024) // RFC 9309: at least 500 KiB is read; the rest is ignored
        return source.buffer.readUtf8(minOf(source.buffer.size, 512L * 1024))
    }

    private companion object {
        const val DAY_MS = 24 * 3_600_000L
        const val RETRY_MS = 10 * 60_000L
    }
}
