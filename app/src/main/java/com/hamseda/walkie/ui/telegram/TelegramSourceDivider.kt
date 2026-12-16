/*
 * HamSeda Compose bridge for the adapted Telegram DividerCell.
 * The underlying drawing and measurement implementation is attributed in
 * TelegramDividerCell.java and covered by the repository's GPL-3.0-only terms.
 */
package com.hamseda.walkie.ui.telegram

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.viewinterop.AndroidView

@Composable
fun TelegramSourceDivider(
    color: Color,
    modifier: Modifier = Modifier,
) {
    val dividerColor = color.toArgb()
    AndroidView(
        factory = { context ->
            TelegramDividerCell(context, dividerColor)
        },
        modifier = modifier,
        onReset = { view ->
            view.setDividerColor(dividerColor)
        },
        update = { view ->
            view.setDividerColor(dividerColor)
        },
    )
}
