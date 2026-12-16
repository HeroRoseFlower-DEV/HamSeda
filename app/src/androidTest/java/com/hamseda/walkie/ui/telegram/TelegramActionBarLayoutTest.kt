package com.hamseda.walkie.ui.telegram

import android.content.Context
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.telegram.ui.ActionBar.ActionBarLayout
import org.telegram.ui.ActionBar.BaseFragment

/**
 * Runtime regression tests for HamSeda's restricted Telegram-style fragment
 * stack. These tests exercise the actual Android View host, not a mock stack.
 */
@RunWith(AndroidJUnit4::class)
class TelegramActionBarLayoutTest {

    @Test
    fun pushBackAndDestroyMaintainFragmentStack() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val layout = ActionBarLayout(context)
            val root = TrackingFragment()
            val detail = TrackingFragment()

            layout.presentFragment(root, false, true)
            layout.presentFragment(detail, false, true)

            assertEquals(2, layout.fragmentStackSize)
            assertSame(detail, layout.currentFragment)
            assertTrue(layout.onBackPressed())
            assertEquals(1, layout.fragmentStackSize)
            assertSame(root, layout.currentFragment)
            assertTrue("popped fragment must receive destroy", detail.destroyed)
            assertFalse("root fragment cannot be popped", layout.onBackPressed())

            layout.clearFragments()
            assertTrue("cleared root must receive destroy", root.destroyed)
            assertEquals(0, layout.fragmentStackSize)
        }
    }

    @Test
    fun fragmentCanConsumeBackBeforeStackPop() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val layout = ActionBarLayout(context)
            val root = TrackingFragment()
            val detail = TrackingFragment(consumeFirstBack = true)

            layout.presentFragment(root, false, true)
            layout.presentFragment(detail, false, true)

            assertTrue("first Back is consumed by the active fragment", layout.onBackPressed())
            assertEquals(2, layout.fragmentStackSize)
            assertTrue("second Back pops the detail fragment", layout.onBackPressed())
            assertEquals(1, layout.fragmentStackSize)
            assertSame(root, layout.currentFragment)

            layout.clearFragments()
        }
    }

    private class TrackingFragment(
        private val consumeFirstBack: Boolean = false,
    ) : BaseFragment() {
        var destroyed = false
            private set
        private var backPressCount = 0

        override fun createView(context: Context): View = View(context)

        override fun onBackPressed(): Boolean {
            backPressCount += 1
            return consumeFirstBack && backPressCount == 1
        }

        override fun onFragmentDestroy() {
            destroyed = true
        }
    }
}
