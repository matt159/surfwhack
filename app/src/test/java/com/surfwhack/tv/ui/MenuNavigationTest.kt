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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SourcePinTest {
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun pinSwitchesToFourChan() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        idle()
        a.switchProvider(com.surfwhack.tv.data.ProviderId.FOURCHAN); idle()
        assertTrue("PIN pad not shown", a.supportFragmentManager.findFragmentById(R.id.lock) is PasscodeFragment)
        for (c in listOf(KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_8)) {
            a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, c)); a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, c)); idle()
        }
        assertTrue(a.supportFragmentManager.findFragmentById(R.id.lock) == null)
        assertTrue(a.app.prefs.provider == com.surfwhack.tv.data.ProviderId.FOURCHAN)
        assertFalse(a.isFinishing)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SourceSwitcherTest {
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun switcherSkipsTurnedOffSources() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        idle()
        assertTrue(a.nextProvider() == com.surfwhack.tv.data.ProviderId.FOURCHAN)
        a.app.prefs.disabledProviders = setOf(com.surfwhack.tv.data.ProviderId.FOURCHAN.name)
        assertTrue(a.nextProvider() == com.surfwhack.tv.data.ProviderId.REDDIT)
        // Switching to a turned-off source does nothing.
        a.switchProvider(com.surfwhack.tv.data.ProviderId.FOURCHAN); idle()
        assertTrue(a.supportFragmentManager.findFragmentById(R.id.lock) == null)
        assertTrue(a.app.prefs.provider == com.surfwhack.tv.data.ProviderId.REDGIFS)
    }

    @Test
    fun manageSourcesAsksForPinFirst() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        idle()
        a.openSourceManager(); idle()
        assertTrue(a.supportFragmentManager.findFragmentById(R.id.lock) is PasscodeFragment)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BrowseMenuTest {
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun browseRowOpensTheNavigator() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        idle()
        a.openMenu(); idle()
        val menu = a.supportFragmentManager.findFragmentById(R.id.overlay) as MenuFragment
        val items = menu.requireView().findViewById<LinearLayout>(R.id.items)
        val row = (0 until items.childCount).map { items.getChildAt(it) }
            .filterIsInstance<TextView>().first { it.isClickable && it.text.startsWith("🧭") }
        row.performClick(); idle()
        assertTrue(a.supportFragmentManager.findFragmentById(R.id.content) is NavFragment)
        assertFalse(a.isFinishing)
        // Back returns to where we were.
        a.goBack(); idle()
        assertFalse(a.supportFragmentManager.findFragmentById(R.id.content) is NavFragment)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SourcesListTest {
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun rows(f: SourcesFragment): List<TextView> {
        val out = ArrayList<TextView>()
        fun walk(v: android.view.View) {
            if (v is TextView && v.isClickable) out += v
            if (v is android.view.ViewGroup) (0 until v.childCount).forEach { walk(v.getChildAt(it)) }
        }
        walk(f.requireView())
        return out
    }

    @Test
    fun sourceRowShowsTheListAndPickingOneSwitches() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        idle()
        a.openMenu(); idle()
        val menu = a.supportFragmentManager.findFragmentById(R.id.overlay) as MenuFragment
        val items = menu.requireView().findViewById<LinearLayout>(R.id.items)
        (0 until items.childCount).map { items.getChildAt(it) }.filterIsInstance<TextView>()
            .first { it.isClickable && it.text.startsWith("🌐") }.performClick(); idle()
        // A list, not a toggle: still on Redgifs
        val list = a.supportFragmentManager.findFragmentById(R.id.content) as SourcesFragment
        assertTrue(a.app.prefs.provider == com.surfwhack.tv.data.ProviderId.REDGIFS)
        val labels = rows(list).map { it.text.toString() }
        assertTrue(labels.toString(), labels.any { it.contains("Redgifs") && it.startsWith("✓") })
        assertTrue(labels.toString(), labels.any { it.contains("4chan") && it.startsWith("🔒") })
        assertTrue(labels.toString(), labels.any { it.contains("Reddit") })

        // Picking 4chan asks for the PIN, then shows 4chan's Explore page
        rows(list).first { it.text.contains("4chan") }.performClick(); idle()
        assertTrue(a.supportFragmentManager.findFragmentById(R.id.lock) is PasscodeFragment)
        for (c in listOf(KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_8)) {
            a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, c)); a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, c)); idle()
        }
        assertTrue(a.app.prefs.provider == com.surfwhack.tv.data.ProviderId.FOURCHAN)
        assertTrue(a.supportFragmentManager.findFragmentById(R.id.content).let { it is ViewerFragment || it is GridFragment })
        assertFalse(a.isFinishing)
    }
}
