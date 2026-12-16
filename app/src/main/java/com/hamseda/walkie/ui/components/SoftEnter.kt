package com.hamseda.walkie.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.core.tween
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * A short entrance that helps the user follow newly presented content.
 * Uses a small translation and fade only; no scale or blur layers.
 */
@Composable
fun SoftEnter(
    modifier: Modifier = Modifier,
    delayMillis: Int = 0,
    content: @Composable () -> Unit,
) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { visible = true }
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(
            animationSpec = tween(durationMillis = 220, delayMillis = delayMillis),
        ) + slideInVertically(
            animationSpec = tween(durationMillis = 220, delayMillis = delayMillis),
            initialOffsetY = { fullHeight -> fullHeight / 16 },
        ),
    ) {
        content()
    }
}
