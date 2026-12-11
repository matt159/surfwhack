package com.surfwhack.tv.data

/**
 * Menu → Browse: a site laid out as levels of tiles, e.g. forum → categories → threads →
 * the thread's gallery. A provider describes each level with [Provider.browse].
 *
 * A tile either opens another level ([path]) or opens a gallery of media ([feed]). With
 * neither it's a section heading. [follow], if set, lets ☰ / ⏯ follow it.
 */
class BrowseNode(
    val title: String,
    val subtitle: String = "",
    /** Picture for the tile; tiles without one show their title large. */
    val image: String = "",
    /** The level this tile opens, passed back to [Provider.browse]. */
    val path: String? = null,
    /** The gallery this tile opens. */
    val feed: FeedSource? = null,
    val follow: Followable? = null,
) {
    val isHeading get() = path == null && feed == null

    companion object {
        fun heading(title: String) = BrowseNode(title)
        fun folder(title: String, path: String, subtitle: String = "", image: String = "", follow: Followable? = null) =
            BrowseNode(title, subtitle, image, path = path, follow = follow)
        fun gallery(title: String, feed: FeedSource, subtitle: String = "", image: String = "", follow: Followable? = null) =
            BrowseNode(title, subtitle, image, feed = feed, follow = follow)
    }
}

/** One page of a browse level. [nextPage]: more tiles to load as you scroll (null = all shown). */
class BrowseLevel(val nodes: List<BrowseNode>, val nextPage: Int? = null)
