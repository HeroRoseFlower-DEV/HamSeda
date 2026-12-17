package com.hamseda.walkie

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.weight
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.fetchSemanticsNode
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.testTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainNavigationBarInsetsTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun navigationContentIsMeasuredAboveTheSystemInset() {
        val safeInset = 48.dp
        composeRule.setContent {
            val insetPx = with(LocalDensity.current) { safeInset.roundToPx() }
            MaterialTheme {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("test-root"),
                ) {
                    Column(Modifier.fillMaxSize()) {
                        Spacer(Modifier.weight(1f))
                        MainNavigationBarContainer(
                            modifier = Modifier.testTag("test-safe-navigation-area"),
                            windowInsets = WindowInsets(0, 0, 0, insetPx),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(80.dp)
                                    .testTag("test-navigation-content"),
                            )
                        }
                    }
                }
            }
        }

        composeRule.waitForIdle()
        val rootBottom = composeRule.onNodeWithTag("test-root")
            .fetchSemanticsNode().boundsInRoot.bottom
        val safeAreaBottom = composeRule.onNodeWithTag("test-safe-navigation-area")
            .fetchSemanticsNode().boundsInRoot.bottom
        val contentBottom = composeRule.onNodeWithTag("test-navigation-content")
            .fetchSemanticsNode().boundsInRoot.bottom
        val insetPx = with(composeRule.density) { safeInset.toPx() }

        assertTrue(
            "The painted safe-area container must extend to the screen edge",
            safeAreaBottom >= rootBottom - 1f,
        )
        assertTrue(
            "Interactive navigation content must stop above the Android navigation inset",
            contentBottom <= rootBottom - insetPx + 1f,
        )
    }
}
