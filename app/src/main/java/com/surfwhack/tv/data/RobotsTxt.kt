package com.surfwhack.tv.data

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
