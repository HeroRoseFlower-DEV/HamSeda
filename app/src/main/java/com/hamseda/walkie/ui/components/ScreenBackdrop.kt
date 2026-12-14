package com.hamseda.walkie.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * One cached canvas for the shared screen background.
 *
 * The warm gradient and the three decorative shapes are drawn in a single
 * node, avoiding separate full-screen Box/border layout nodes on every page.
 * It remains static: there are no bitmaps, blur passes, or idle animation loops.
 */
@Composable
fun ScreenBackdrop(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val backgroundBrush = remember(scheme.background, scheme.primary) {
        Brush.verticalGradient(
            colors = listOf(
                scheme.background,
                scheme.primary.copy(alpha = 0.035f),
                scheme.background,
            ),
        )
    }
    val outerRing = scheme.primary.copy(alpha = 0.10f)
    val innerRing = scheme.primary.copy(alpha = 0.075f)
    val lowerAccent = scheme.secondary.copy(alpha = 0.035f)
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl

    Box(modifier = modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            drawRect(brush = backgroundBrush)

            // Match the original Box align + offset geometry in both RTL and LTR.
            val outerCenterX = if (isRtl) 42.dp.toPx() else size.width - 42.dp.toPx()
            val innerCenterX = if (isRtl) 41.dp.toPx() else size.width - 41.dp.toPx()
            val lowerCenterX = if (isRtl) size.width - 17.dp.toPx() else 17.dp.toPx()

            drawCircle(
                color = outerRing,
                radius = 126.dp.toPx(),
                center = Offset(outerCenterX, 40.dp.toPx()),
                style = Stroke(width = 1.dp.toPx()),
            )
            drawCircle(
                color = innerRing,
                radius = 88.dp.toPx(),
                center = Offset(innerCenterX, 41.dp.toPx()),
                style = Stroke(width = 1.dp.toPx()),
            )
            drawCircle(
                color = lowerAccent,
                radius = 109.dp.toPx(),
                center = Offset(lowerCenterX, size.height - 27.dp.toPx()),
            )
        }
        content()
    }
}
