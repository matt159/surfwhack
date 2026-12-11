package com.surfwhack.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RobotsTxtTest {
    private fun rules(text: String) = RobotsTxt.parse(text.trimIndent(), HtmlClient.ROBOTS_AGENT)

    @Test
    fun ourGroupBeatsTheStarGroup() {
        val r = rules("""
            User-agent: *
            Disallow: /private

            User-agent: SurfWhack
            Disallow: /nope
        """)
        assertTrue(r.isAllowed("/private/x"))
        assertFalse(r.isAllowed("/nope/x"))
    }

    @Test
    fun starGroupAppliesWhenNotNamed() {
        val r = rules("""
            User-agent: SomeOtherBot
            Disallow: /

            User-agent: *
            Disallow: /admin
        """)
        assertTrue(r.isAllowed("/"))
        assertFalse(r.isAllowed("/admin/page"))
    }

    @Test
    fun longestMatchWinsAndAllowWinsTies() {
        val r = rules("""
            User-agent: *
            Disallow: /a
            Allow: /a/b
            Allow: /p
            Disallow: /p
        """)
        assertFalse(r.isAllowed("/a/x"))
        assertTrue(r.isAllowed("/a/b/c"))
        assertTrue(r.isAllowed("/p/1"))
    }

    @Test
    fun wildcardsAndEndAnchor() {
        val r = rules("""
            User-agent: *
            Disallow: /*.php$
            Disallow: /*?sort=
        """)
        assertFalse(r.isAllowed("/x.php"))
        assertTrue(r.isAllowed("/x.php?y=1"))
        assertFalse(r.isAllowed("/list?sort=new"))
        assertTrue(r.isAllowed("/list?page=2"))
    }

    @Test
    fun sharedGroupEmptyDisallowAndComments() {
        val shared = rules("""
            User-agent: foo
            User-agent: surfwhack   # us
            Disallow: /
        """)
        assertFalse(shared.isAllowed("/anything"))
        assertTrue(shared.isAllowed("/robots.txt"))
        val open = rules("""
            User-agent: *
            Disallow:
        """)
        assertTrue(open.isAllowed("/anything"))
    }

    @Test
    fun crawlDelayAndSpecialCases() {
        assertEquals(3.0, rules("User-agent: *\nCrawl-delay: 3")!!.crawlDelaySeconds!!, 0.0)
        assertNull(rules("User-agent: *\nDisallow: /x").crawlDelaySeconds)
        assertTrue(RobotsTxt.ALLOW_ALL.isAllowed("/x"))
        assertFalse(RobotsTxt.DISALLOW_ALL.isAllowed("/x"))
        assertTrue(RobotsTxt.DISALLOW_ALL.isAllowed("/robots.txt"))
        assertTrue(rules("").isAllowed("/x"))
    }
}
