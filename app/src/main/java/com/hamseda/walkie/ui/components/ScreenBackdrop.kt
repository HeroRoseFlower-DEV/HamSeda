package com.hamseda.walkie.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.unit.dp

/**
 * Shared visual canvas for the non-chat screens. A soft gradient and static
 * vector details create depth without bitmaps, blur, or idle animation loops.
 */
@Composable
fun ScreenBackdrop(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val background = scheme.background
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(background, scheme.primary.copy(alpha = 0.035f), background),
                ),
            ),
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .offset(x = 84.dp, y = (-86).dp)
                .size(252.dp)
                .border(1.dp, scheme.primary.copy(alpha = 0.10f), CircleShape),
        )
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .offset(x = 47.dp, y = (-47).dp)
                .size(176.dp)
                .border(1.dp, scheme.primary.copy(alpha = 0.075f), CircleShape),
        )
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .offset(x = (-92).dp, y = 82.dp)
                .size(218.dp)
                .background(scheme.secondary.copy(alpha = 0.035f), CircleShape),
        )
        content()
    }
}
