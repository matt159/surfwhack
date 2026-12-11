package com.surfwhack.tv.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.surfwhack.tv.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The PIN pad must fit a TV screen (1080p and 720p are both 960×540dp) inside its overscan-safe area. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PasscodeLayoutTest {
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun checkFits() {
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        idle()
        a.switchProvider(com.surfwhack.tv.data.ProviderId.FOURCHAN); idle()
        val f = a.supportFragmentManager.findFragmentById(R.id.lock) as PasscodeFragment
        val root = f.requireView()
        val dm = a.resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, w, h)
        val keys = root.findViewById<ViewGroup>(R.id.pcKeys)
        assertEquals(12, keys.childCount)
        // 5% overscan on each edge
        val safeTop = (h * 0.05f).toInt()
        val safeBottom = h - safeTop
        val safeLeft = (w * 0.05f).toInt()
        val safeRight = w - safeLeft
        for (i in 0 until keys.childCount) {
            val k = keys.getChildAt(i)
            var x = k.left; var y = k.top
            var p = k.parent as View
            while (p !== root) { x += p.left; y += p.top; p = p.parent as View }
            assertTrue("key $i too small", k.height > 0 && k.width > 0)
            assertTrue("key $i (${(k as android.widget.TextView).text}) off the bottom: ${y + k.height} > $safeBottom of $h", y + k.height <= safeBottom)
            assertTrue("key $i off the top", y >= safeTop)
            assertTrue("key $i off the side", x >= safeLeft && x + k.width <= safeRight)
        }
    }

    @Test
    @Config(qualifiers = "w960dp-h540dp-land-xhdpi")
    fun fitsA1080pTv() = checkFits()

    @Test
    @Config(qualifiers = "w960dp-h540dp-land-tvdpi")
    fun fitsA720pTv() = checkFits()

    @Test
    @Config(qualifiers = "w640dp-h360dp-land-xhdpi")
    fun fitsASmallScreen() = checkFits()
}
