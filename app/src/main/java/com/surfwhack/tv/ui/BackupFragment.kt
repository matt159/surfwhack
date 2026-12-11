package com.surfwhack.tv.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.surfwhack.tv.R
import com.surfwhack.tv.data.BackupServer
import com.surfwhack.tv.data.BlockRule
import com.surfwhack.tv.data.Followable
import com.surfwhack.tv.data.MediaItem
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch

/**
 * Backup & restore screen. While it's open, a small web page is served on the home
 * network; open the address shown on a phone/computer to download or restore a backup.
 */
class BackupFragment : Fragment(), KeyHandler {

    /** Kept after detaching, so a handler that closes this screen can still navigate. */
    private lateinit var main: MainActivity

    override fun onAttach(context: android.content.Context) {
        super.onAttach(context)
        main = context as MainActivity
    }
    private val app get() = main.app
    private var server: BackupServer? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        val pad = (resources.displayMetrics.density * 48).toInt()
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(ctx.getColorCompat(R.color.bg))
            setPadding(pad, pad, pad, pad)
            isFocusable = true
            fun text(size: Float, color: Int, id: Int = View.NO_ID) = TextView(ctx).apply {
                textSize = size; setTextColor(ctx.getColorCompat(color)); gravity = Gravity.CENTER
                this.id = id
                setPadding(0, pad / 6, 0, pad / 6)
            }.also { addView(it) }
            text(30f, R.color.text).apply { text = "Backup & restore"; setTypeface(typeface, android.graphics.Typeface.BOLD) }
            text(18f, R.color.text_dim).text =
                "On a phone or computer connected to the same Wi-Fi, open this address in a browser:"
            text(34f, R.color.accent, R.id.backupUrl)
            text(18f, R.color.text_dim, R.id.backupStatus)
            text(15f, R.color.text_dim).text =
                "The page lets you download a backup file (favourites, follows, hidden list) or upload one to restore.\n" +
                    "Restoring merges with what's here — nothing is deleted. The page only works while this screen is open.\n\n" +
                    "Press back when you're done."
        }
    }

    override fun onStart() {
        super.onStart()
        val s = BackupServer(makeBackup = ::backupJsonBlocking, restore = ::restoreBlocking)
        runCatching { s.start() }.onFailure {
            view?.findViewById<TextView>(R.id.backupUrl)?.text = "Couldn't start: ${it.message}"
            return
        }
        server = s
        val urls = s.urls()
        view?.findViewById<TextView>(R.id.backupUrl)?.text =
            if (urls.isEmpty()) "No network connection found" else urls.joinToString("\n")
        view?.findViewById<TextView>(R.id.backupStatus)?.text = ""
        view?.requestFocus()
    }

    override fun onStop() {
        super.onStop()
        server?.stop()
        server = null
    }

    /** Runs [block] on the main thread and waits for it (the server calls in on its own threads). */
    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        val latch = CountDownLatch(1)
        mainHandler.post { result = runCatching(block); latch.countDown() }
        latch.await()
        return result!!.getOrThrow()
    }

    private fun backupJsonBlocking(): String = onMain {
        val prefs = app.prefs
        JSONObject().apply {
            put("app", "surfwhack"); put("version", 1)
            put("favourites", JSONArray().apply { prefs.favourites.forEach { put(it.toJson()) } })
            put("followed", JSONArray().apply { prefs.followed.forEach { put(it.toJson()) } })
            put("blocked", JSONArray().apply { prefs.blocked.forEach { put(it.toJson()) } })
        }.toString(1)
    }

    private fun restoreBlocking(json: String): String {
        val o = JSONObject(json)
        require(o.optString("app") == "surfwhack") { "That isn't a SurfWhack backup file." }
        fun <T> list(key: String, parse: (JSONObject) -> T): List<T> {
            val arr = o.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { runCatching { parse(it) }.getOrNull() } }
        }
        val favs = list("favourites", MediaItem::fromJson)
        val follows = list("followed", Followable::fromJson)
        val blocks = list("blocked", BlockRule::fromJson)
        return onMain {
            val prefs = app.prefs
            val newFavs = prefs.addFavourites(favs)
            var newFollows = 0
            follows.forEach { if (!prefs.isFollowed(it)) { prefs.toggleFollow(it); newFollows++ } }
            val before = prefs.blocked.size
            blocks.forEach { prefs.addBlock(it) }
            val newBlocks = prefs.blocked.size - before
            val summary = "Restored: $newFavs new favourites, $newFollows new follows, $newBlocks new hidden items."
            view?.findViewById<TextView>(R.id.backupStatus)?.text = "✔ $summary"
            main.toast("✔ Backup restored")
            main.settingsChanged()
            summary
        }
    }

    override fun onKey(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            if (event.action == KeyEvent.ACTION_UP) main.goBack()
            return true
        }
        return false
    }
}
