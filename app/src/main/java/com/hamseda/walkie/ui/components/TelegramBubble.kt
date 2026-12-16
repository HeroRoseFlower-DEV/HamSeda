package com.hamseda.walkie.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hamseda.walkie.data.msg.MessageState
import com.hamseda.walkie.ui.theme.TelegramColors
import com.hamseda.walkie.ui.telegram.TelegramMessageBubbleDrawable
import kotlin.math.roundToInt

/**
 * HamSeda's Compose message layout backed by an adapted copy of Telegram
 * Android's original MessageDrawable TYPE_TEXT path generator. The text,
 * inline time, delivery ticks and message state remain native HamSeda UI;
 * only the bubble shape is drawn by the source-derived Android Drawable.
 *
 * Geometry tokens (dp):
 * - corner radius 17 (SharedConfig.bubbleRadius), 6 for corners adjacent to a
 *   grouped message (nearRad)
 * - 8dp tail zone on the outer edge; tail tip ~2.6dp from the outer edge,
 *   curved hook ~10dp tall (MessageDrawable.generatePath, TYPE_TEXT)
 * - text 16sp; in-bubble time 12sp; content padding 11dp on the leading edge
 *   for outgoing, 17dp for incoming (ChatMessageCell.layoutTextXY), 7dp top
 *   / 6dp bottom
 * - time + ticks sit inline at the end of the text flow (Telegram wraps the
 *   last line around them); replicated with InlineTextContent
 * - the tail is drawn only on the last message of a same-sender run
 */
@Composable
fun TelegramBubble(
    body: String,
    isFromMe: Boolean,
    time: String,
    state: Int,
    isFirstInGroup: Boolean,
    isLastInGroup: Boolean,
    dark: Boolean,
    modifier: Modifier = Modifier,
) {
    val bg = when {
        isFromMe && dark -> TelegramColors.OutBubbleDark
        isFromMe -> TelegramColors.OutBubbleLight
        dark -> TelegramColors.InBubbleDark
        else -> TelegramColors.InBubbleLight
    }
    val textColor = if (dark) TelegramColors.MessageTextDark else TelegramColors.MessageTextLight
    val timeColor = when {
        isFromMe && dark -> TelegramColors.OutTimeTextDark
        isFromMe -> TelegramColors.OutTimeTextLight
        dark -> TelegramColors.InTimeTextDark
        else -> TelegramColors.InTimeTextLight
    }
    val tickSent = if (dark) TelegramColors.TickSentDark else TelegramColors.TickSentLight
    val tickRead = if (dark) TelegramColors.TickReadDark else TelegramColors.TickReadLight
    // chat_inBubbleShadow / chat_outBubbleShadow, drawn at low alpha.
    val shadow = when {
        isFromMe && dark -> Color(0x32000000)
        isFromMe -> Color(0xFF0E7C7B)
        dark -> Color(0x32000000)
        else -> Color(0xFF16233D)
    }

    // MessageDrawable draws outgoing tails at the physical right and incoming
    // tails at the physical left. Do not derive direction from RTL layout.
    val drawTail = isLastInGroup
    val topNear = !isFirstInGroup
    val bottomNear = !isLastInGroup
    val density = LocalDensity.current.density
    val bubbleDrawable = remember(
        isFromMe, topNear, bottomNear, drawTail, bg, shadow, density,
    ) {
        TelegramMessageBubbleDrawable(
            isOut = isFromMe,
            isTopNear = topNear,
            isBottomNear = bottomNear,
            drawTail = drawTail,
            backgroundColor = bg.toArgb(),
            shadowColor = shadow.toArgb(),
            density = density,
        )
    }

    // Inline time + ticks at the end of the text flow, like Telegram.
    val annotated = buildAnnotatedString {
        append(body)
        append("  ")
        appendInlineContent("meta", time)
    }
    val hasCheckmarks = isFromMe && (
        state == MessageState.SENT ||
            state == MessageState.DELIVERED ||
            state == MessageState.READ
        )
    val metaWidth = if (hasCheckmarks) 64.sp else 38.sp
    val inlineContent = mapOf(
        "meta" to InlineTextContent(
            Placeholder(metaWidth, 15.sp, PlaceholderVerticalAlign.Bottom),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = time,
                    style = TextStyle(fontSize = 12.sp, color = timeColor),
                    maxLines = 1,
                )
                // Exact states only: QUEUED/FAILED show a text label instead
                // (see ChatScreen), and FAILED=4 must never render ticks.
                if (hasCheckmarks) {
                    Spacer(Modifier.width(4.dp))
                    TelegramCheckmarks(state = state, tickSent = tickSent, tickRead = tickRead)
                }
            }
        },
    )

    // Telegram caps bubble width (~78% of the available chat pane). Use
    // the measured parent width instead of screenWidthDp so split-screen,
    // foldable and resizable windows cannot produce over-wide bubbles.
    BoxWithConstraints(modifier = modifier) {
        val maxBubbleWidth = maxWidth * 0.78f
        Box(modifier = Modifier.widthIn(max = maxBubbleWidth)) {
            Canvas(
                modifier = Modifier.matchParentSize().drawWithCache {
                    onDrawBehind {
                        drawIntoCanvas { composeCanvas ->
                            bubbleDrawable.setBounds(
                                0,
                                0,
                                size.width.roundToInt(),
                                size.height.roundToInt(),
                            )
                            bubbleDrawable.draw(composeCanvas.nativeCanvas)
                        }
                    }
                },
            ) {}
        Text(
            text = annotated,
            inlineContent = inlineContent,
            style = TextStyle(fontSize = 16.sp, color = textColor),
            modifier = Modifier.absolutePadding(
                // Measured from ChatMessageCell.layoutTextXY in absolute
                // coordinates, like the bubble geometry itself: 11dp outgoing,
                // 17dp incoming on the left; 11dp on the right.
                left = if (isFromMe) 11.dp else 17.dp,
                top = 7.dp,
                right = 11.dp,
                bottom = 6.dp,
            ),
        )
        }
    }
}

/** Vector check marks: single (sent) / double (delivered, read). */
@Composable
private fun TelegramCheckmarks(
    state: Int,
    tickSent: Color,
    tickRead: Color,
    modifier: Modifier = Modifier,
) {
    // Exact match: FAILED (4) sorts above READ and must not render ticks.
    val color = if (state == MessageState.READ) tickRead else tickSent
    val double = state == MessageState.DELIVERED || state == MessageState.READ
    Canvas(modifier = modifier.size(if (double) 20.dp else 12.dp, 12.dp)) {
        val stroke = 1.8f.dp.toPx()
        fun check(offsetX: Float) {
            val p = Path().apply {
                moveTo(offsetX + 1.dp.toPx(), 6.dp.toPx())
                lineTo(offsetX + 4.5f.dp.toPx(), 9.5f.dp.toPx())
                lineTo(offsetX + 11.dp.toPx(), 2.5f.dp.toPx())
            }
            drawPath(p, color, style = Stroke(width = stroke))
        }
        if (double) {
            check(0f)
            check(7.dp.toPx())
        } else {
            check(0f)
        }
    }
}
