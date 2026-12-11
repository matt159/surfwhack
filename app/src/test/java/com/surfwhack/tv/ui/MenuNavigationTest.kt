package com.surfwhack.tv.ui

import android.os.Looper
import android.view.KeyEvent
import android.widget.LinearLayout
import android.widget.TextView
import com.surfwhack.tv.R
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Drives the side menu the way the remote does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MenuNavigationTest {

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun press(a: MainActivity, code: Int) {
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        idle()
    }

    private fun menuRow(a: MainActivity, prefix: String): TextView {
        val menu = a.supportFragmentManager.findFragmentById(R.id.overlay) as MenuFragment
        val items = menu.requireView().findViewById<LinearLayout>(R.id.items)
        return (0 until items.childCount).map { items.getChildAt(it) }
            .filterIsInstance<TextView>().first { it.isClickable && it.text.startsWith(prefix) }
    }

    private fun exploreFromMenu(a: MainActivity) {
        press(a, KeyEvent.KEYCODE_DPAD_LEFT) // root viewer: ◀ opens the menu
        assertTrue("menu didn't open", a.supportFragmentManager.findFragmentById(R.id.overlay) is MenuFragment)
        val row = menuRow(a, "🏠")
        row.requestFocus()
        press(a, KeyEvent.KEYCODE_DPAD_CENTER)
        assertFalse("activity finished after Explore", a.isFinishing)
        assertTrue("content isn't a feed", a.supportFragmentManager.findFragmentById(R.id.content).let { it is ViewerFragment || it is GridFragment })
    }

    @Test
    fun exploreFromRootScreen() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        idle()
        exploreFromMenu(a)
        exploreFromMenu(a)
    }

    @Test
    fun exploreFromBrowseScreen() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        idle()
        a.openBrowse(); idle()
        // Browse → back to a menu via Favourites, then Explore
        a.openFeed(com.surfwhack.tv.data.FeedSource.Favourites); idle()
        a.openMenu(); idle()
        menuRow(a, "🏠").performClick(); idle()
        assertFalse(a.isFinishing)
    }
}
