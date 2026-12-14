package com.hamseda.walkie.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * A short, low-amplitude entrance used when a screen or its key sections appear.
 * It deliberately avoids blur, large compositing layers, and perpetual motion
 * so route changes remain smooth on entry-level Android devices.
 */
@Composable
fun SoftEnter(
    modifier: Modifier = Modifier,
    delayMillis: Int = 0,
    content: @Composable () -> Unit,
) {
    val entrance = tween<Float>(durationMillis = 220, delayMillis = delayMillis)
    AnimatedVisibility(
        visible = true,
        modifier = modifier,
        enter = fadeIn(animationSpec = entrance) +
            slideInVertically(
                animationSpec = tween(durationMillis = 220, delayMillis = delayMillis),
                initialOffsetY = { fullHeight -> fullHeight / 20 },
            ) +
            scaleIn(
                initialScale = 0.985f,
                animationSpec = entrance,
            ),
    ) {
        content()
    }
}
