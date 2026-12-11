package com.surfwhack.tv.data

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.surfwhack.tv.App
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A made-up site, as a real provider would be written. */
object TestSite {
    val ID: ProviderId = ProviderId.find("TESTSITE")
        ?: ProviderId.register("TESTSITE", "Test site", "t9:", groupLabel = { "#$it" }, creatorLabel = { "~$it" })
}

class FakeProvider : ExternalProvider(TestSite.ID) {
    val exploreCursors = ArrayList<String?>()
    override val groupNoun = "tag"

    private fun item(n: String, kind: MediaKind = MediaKind.VIDEO, provider: ProviderId = TestSite.ID, raw: Boolean = false) = MediaItem(
        id = if (raw) n else mediaId(n), creator = "maker", title = "item $n", niches = listOf("cats"), kind = kind,
        hdUrl = "https://example.invalid/$n.mp4", sdUrl = "https://example.invalid/$n.mp4", thumb = "", poster = "",
        width = 1, height = 1, hasAudio = false, durationSec = 1f, provider = provider,
    )

    override suspend fun explore(sort: SortMode, cursor: String?): CursorPage<MediaItem> {
        exploreCursors += cursor
        return when (cursor) {
            null -> CursorPage(listOf(item("1"), item("2", MediaKind.IMAGE), item("1"), item("bad", raw = true)), "c2")
            "c2" -> CursorPage(listOf(item("3"), item("2", MediaKind.IMAGE), item("x", provider = ProviderId.REDDIT)), null)
            else -> error("unexpected cursor $cursor")
        }
    }

    override suspend fun group(groupId: String, sort: SortMode, cursor: String?) =
        CursorPage(listOf(item("g-$groupId")), null)

    override suspend fun listGroups(cursor: String?) =
        if (cursor == null) CursorPage(listOf(groupOf("cats"), groupOf("dogs")), "p2") else CursorPage(listOf(groupOf("birds")), null)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ExternalProviderTest {
    private val app: App = ApplicationProvider.getApplicationContext()
    private val prefs get() = app.prefs
    private val fake = FakeProvider()
    private val providers = Providers(listOf(RedgifsProvider(app.redgifs), fake))
    private val lock = ProviderLock(app.prefs)
    private val feeds = FeedStore(providers, lock, app.prefs, app.history, CoroutineScope(SupervisorJob() + Dispatchers.Main))

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun registryRules() {
        assertSame(ProviderId.REDDIT, ProviderId.valueOf("REDDIT"))
        assertSame(TestSite.ID, ProviderId.split("t9:abc").first)
        assertEquals("abc", ProviderId.split("t9:abc").second)
        assertSame(ProviderId.REDGIFS, ProviderId.split("plainredgifsid").first)
        assertEquals("#cats", TestSite.ID.groupLabel("cats"))
        fun rejects(block: () -> Unit) = assertTrue(runCatching(block).exceptionOrNull() is IllegalArgumentException)
        rejects { ProviderId.register("TESTSITE", "Again", "zz:") }   // name taken
        rejects { ProviderId.register("CLASH", "Clash", "rd:") }      // prefix taken
        rejects { ProviderId.register("lower", "Bad", "lw:") }        // name must be capitals
        rejects { ProviderId.register("NOCOLON", "Bad", "nc") }       // prefix must end with ':'
        rejects { ProviderId.valueOf("NO_SUCH_SITE") }
    }

    @Test
    fun exploreFeedPagesDeduplicatesAndDropsBadItems() {
        prefs.provider = TestSite.ID
        val feed = feeds.get(FeedSource.Explore)
        idle()
        assertEquals(listOf(null, "c2"), fake.exploreCursors)
        assertEquals(listOf("t9:1", "t9:2", "t9:3"), feed.items.map { it.id })
        assertTrue(feed.endReached)
        assertEquals("Explore · Test site", feed.title)
    }

    @Test
    fun mediaFilterApplies() {
        prefs.provider = TestSite.ID
        prefs.mediaFilter = MediaFilter.VIDEOS
        val feed = feeds.get(FeedSource.Explore)
        idle()
        assertEquals(listOf("t9:1", "t9:3"), feed.items.map { it.id })
    }

    @Test
    fun groupFeedAndFollowingOnly() {
        prefs.provider = TestSite.ID
        val cats = FeedSource.Niche("cats", "#cats", TestSite.ID)
        val feed = feeds.get(cats)
        idle()
        assertEquals(listOf("t9:g-cats"), feed.items.map { it.id })

        prefs.followingOnly = true
        prefs.toggleFollow(Followable(Followable.Type.NICHE, "dogs", "#dogs", provider = TestSite.ID))
        val explore = feeds.get(FeedSource.Explore)
        idle()
        assertEquals(listOf("t9:g-dogs"), explore.items.map { it.id })
    }

    @Test
    fun browsePagesFollowCursors() = kotlinx.coroutines.runBlocking {
        val p1 = fake.groups(1)
        assertEquals(listOf("cats", "dogs"), p1.items.map { it.id })
        assertEquals(2, p1.nextPage)
        val p2 = fake.groups(2)
        assertEquals(listOf("birds"), p2.items.map { it.id })
        assertNull(p2.nextPage)
    }

    @Test
    fun favouritesKeepTheProviderAndHideWhenTurnedOff() {
        prefs.provider = TestSite.ID
        val feed = feeds.get(FeedSource.Explore)
        idle()
        prefs.toggleFavourite(feed.items.first())
        // Read back from disk, as after a restart.
        val stored = Prefs(app).favourites.single()
        assertSame(TestSite.ID, stored.provider)
        assertEquals("t9:1", stored.id)

        val favs = feeds.get(FeedSource.Favourites)
        idle()
        assertEquals(listOf("t9:1"), favs.items.map { it.id })

        prefs.disabledProviders = setOf(TestSite.ID.name)
        assertSame(ProviderId.REDGIFS, prefs.provider) // a turned-off source falls back to Redgifs
        assertFalse(lock.canSee(TestSite.ID))
        assertEquals(listOf(ProviderId.REDGIFS), providers.enabled(prefs).map { it.id })
        feeds.reset(FeedSource.Favourites)
        idle()
        assertTrue(favs.items.isEmpty())
    }

    @Test
    fun defaultBrowseListsGroupsAsGalleries() = kotlinx.coroutines.runBlocking {
        assertTrue(fake.hasBrowse)
        val top = fake.browse("", 1)
        assertEquals(listOf("#cats", "#dogs"), top.nodes.map { it.title })
        assertEquals(FeedSource.Niche("cats", "#cats", TestSite.ID), top.nodes.first().feed)
        assertEquals("cats", top.nodes.first().follow?.id)
        assertEquals(listOf("#birds"), fake.browse("", top.nextPage!!).nodes.map { it.title })
        assertTrue(fake.browse("somewhere", 1).nodes.isEmpty())
    }

    @Test
    fun redgifsCantBeTurnedOff() {
        prefs.disabledProviders = setOf(ProviderId.REDGIFS.name, ProviderId.FOURCHAN.name)
        assertTrue(prefs.isProviderEnabled(ProviderId.REDGIFS))
        assertFalse(prefs.isProviderEnabled(ProviderId.FOURCHAN))
    }
}
