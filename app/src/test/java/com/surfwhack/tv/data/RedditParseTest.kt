package com.surfwhack.tv.data

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Turns a Reddit listing (shaped like www.reddit.com/r/x/hot.json?raw_json=1) into media. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RedditParseTest {
    private val listing = """
    {"kind":"Listing","data":{"after":"t3_next","children":[
      {"kind":"t3","data":{"id":"sticky","stickied":true,"author":"mod","subreddit":"s","title":"rules","domain":"self.s","url":"https://www.reddit.com/r/s/","is_video":false}},
      {"kind":"t3","data":{"id":"vid1","author":"alice","subreddit":"gifs","title":"A video","domain":"v.redd.it","url":"https://v.redd.it/abc","is_video":true,
        "secure_media":{"reddit_video":{"hls_url":"https://v.redd.it/abc/HLSPlaylist.m3u8?a=1","fallback_url":"https://v.redd.it/abc/DASH_720.mp4?source=fallback","width":1280,"height":720,"has_audio":true,"duration":12}},
        "preview":{"images":[{"source":{"url":"https://preview.redd.it/big.jpg","width":1280,"height":720},"resolutions":[{"url":"https://preview.redd.it/108.jpg","width":108,"height":60},{"url":"https://preview.redd.it/320.jpg","width":320,"height":180}]}]}}},
      {"kind":"t3","data":{"id":"img1","author":"bob","subreddit":"pics","title":"An image","domain":"i.redd.it","url":"https://i.redd.it/x.jpg","post_hint":"image","is_video":false,
        "preview":{"images":[{"source":{"url":"https://preview.redd.it/x.jpg","width":800,"height":1200},"resolutions":[]}]}}},
      {"kind":"t3","data":{"id":"gal1","author":"cat","subreddit":"pics","title":"Gallery","domain":"reddit.com","url":"https://www.reddit.com/gallery/gal1","is_gallery":true,"is_video":false,
        "gallery_data":{"items":[{"media_id":"m1"},{"media_id":"m2"}]},
        "media_metadata":{"m1":{"status":"valid","e":"Image","s":{"u":"https://preview.redd.it/m1.jpg","x":1000,"y":1500},"p":[{"u":"https://preview.redd.it/m1s.jpg","x":108,"y":162}]},
                          "m2":{"status":"valid","e":"AnimatedImage","s":{"gif":"https://i.redd.it/m2.gif","mp4":"https://preview.redd.it/m2.gif?format=mp4","x":500,"y":500}}}}},
      {"kind":"t3","data":{"id":"rg1","author":"dan","subreddit":"nsfwsub","title":"Redgifs link","domain":"redgifs.com","url":"https://www.redgifs.com/watch/murkyanotherlionfish","is_video":false,
        "secure_media":{"type":"redgifs.com","oembed":{"thumbnail_url":"https://media.redgifs.com/MurkyAnotherLionfish-poster.jpg"}}}},
      {"kind":"t3","data":{"id":"xp1","author":"erin","subreddit":"other","title":"Crosspost","domain":"v.redd.it","url":"https://v.redd.it/orig","is_video":true,
        "crosspost_parent_list":[{"id":"orig","domain":"v.redd.it","url":"https://v.redd.it/orig","is_video":true,
          "secure_media":{"reddit_video":{"hls_url":"https://v.redd.it/orig/HLSPlaylist.m3u8","fallback_url":"https://v.redd.it/orig/DASH_480.mp4","width":640,"height":480,"has_audio":false,"duration":5}}}]}},
      {"kind":"t3","data":{"id":"ig1","author":"fay","subreddit":"gifs","title":"Imgur","domain":"i.imgur.com","url":"https://i.imgur.com/AbCd.gifv","is_video":false}},
      {"kind":"t3","data":{"id":"txt","author":"gus","subreddit":"s","title":"Just text","domain":"self.s","url":"https://www.reddit.com/r/s/comments/txt/","is_self":true,"is_video":false}}
    ]}}
    """.trimIndent()

    @Test
    fun parsesMediaPosts() = runBlocking {
        val http = OkHttpClient()
        val api = RedditApi(http, RedgifsApi(http))
        val page = api.posts(JSONObject(listing))
        assertEquals("t3_next", page.after)
        val byId = page.items.associateBy { it.id }
        assertEquals(listOf("rd:vid1", "rd:img1", "rd:gal1", "rd:gal1:1", "rd:rg1", "rd:xp1", "rd:ig1"), page.items.map { it.id })

        byId.getValue("rd:vid1").let {
            assertEquals(MediaKind.VIDEO, it.kind)
            assertEquals("https://v.redd.it/abc/HLSPlaylist.m3u8?a=1", it.hdUrl)
            assertEquals("https://preview.redd.it/320.jpg", it.thumb)
            assertEquals("u/alice", it.creatorDisplay)
            assertEquals(listOf("gifs"), it.niches)
            assertEquals(ProviderId.REDDIT, it.provider)
        }
        assertEquals(MediaKind.IMAGE, byId.getValue("rd:img1").kind)
        assertEquals(MediaKind.IMAGE, byId.getValue("rd:gal1").kind)
        assertEquals("https://preview.redd.it/m2.gif?format=mp4", byId.getValue("rd:gal1:1").hdUrl)
        byId.getValue("rd:rg1").let {
            assertEquals("https://media.redgifs.com/MurkyAnotherLionfish.mp4", it.hdUrl)
            assertEquals("https://media.redgifs.com/MurkyAnotherLionfish-mobile.mp4", it.sdUrl)
        }
        byId.getValue("rd:xp1").let {
            assertEquals("https://v.redd.it/orig/HLSPlaylist.m3u8", it.hdUrl)
            assertEquals("other", it.niches.single())
        }
        assertEquals("https://i.imgur.com/AbCd.mp4", byId.getValue("rd:ig1").hdUrl)
    }
}
