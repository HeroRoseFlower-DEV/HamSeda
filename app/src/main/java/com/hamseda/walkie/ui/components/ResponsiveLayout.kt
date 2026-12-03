package com.hamseda.walkie.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Content gutters for narrow phones, regular phones, and large windows.
 *
 * Compose dimensions are density-independent already; this policy responds to
 * the actual available window width and leaves a little more room for content
 * when the user has enabled a larger system font scale.
 */
internal fun contentHorizontalPaddingDp(widthDp: Int, fontScale: Float): Int {
    val base = when {
        widthDp < 360 -> 12
        widthDp < 400 -> 16
        widthDp < 600 -> 20
        else -> 28
    }
    val fontAdjustment = when {
        fontScale >= 1.6f -> 8
        fontScale >= 1.3f -> 4
        else -> 0
    }
    return (base - fontAdjustment).coerceAtLeast(12)
}

/** Width-aware horizontal page padding shared by the app's primary screens. */
@Composable
fun responsiveContentPadding(): Dp {
    val widthDp = LocalConfiguration.current.screenWidthDp
    val fontScale = LocalDensity.current.fontScale
    return contentHorizontalPaddingDp(widthDp, fontScale).dp
}
