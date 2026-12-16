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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hamseda.walkie.data.msg.MessageState
import com.hamseda.walkie.ui.theme.TelegramColors

/**
 * Faithful Telegram message bubble, reimplemented from the official Android
 * source's geometry (org.telegram.ui.ActionBar.MessageDrawable and
 * Cells/ChatMessageCell) — measurements only, no copied code.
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

    // Telegram never flips message sides with layout direction: outgoing is
    // always on the right (tail bottom-right), incoming always on the left
    // (tail bottom-left). The canonical path draws the tail on the right, so
    // mirror only for incoming — this must NOT derive from LocalLayoutDirection
    // (the old `isRtl == isFromMe` put outgoing tails on the left in Persian).
    val mirror = !isFromMe
    val drawTail = isLastInGroup
    val topNear = !isFirstInGroup
    val bottomNear = !isLastInGroup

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
                    // Bubble geometry changes only when its measured size or
                    // grouping changes. Cache the Path rather than allocating
                    // it on every redraw while the message list scrolls.
                    val path = telegramBubblePath(
                        size = size,
                        density = this,
                        topNear = topNear,
                        bottomNear = bottomNear,
                        drawTail = drawTail,
                    )
                    onDrawBehind {
                        if (mirror) {
                            scale(
                                scaleX = -1f,
                                scaleY = 1f,
                                pivot = Offset(size.width / 2f, 0f),
                            ) {
                                drawBubbleWithShadow(path, bg, shadow)
                            }
                        } else {
                            drawBubbleWithShadow(path, bg, shadow)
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

private fun DrawScope.drawBubbleWithShadow(path: Path, bg: Color, shadow: Color) {
    translate(left = 0f, top = 1.dp.toPx()) {
        drawPath(path, shadow.copy(alpha = 0.11f))
    }
    drawPath(path, bg)
}

/**
 * Builds the Telegram bubble path (body + tail as one path) in a canonical
 * orientation with the tail zone on the right; the caller mirrors for RTL.
 * Follows MessageDrawable.generatePath() for TYPE_TEXT (measurements only):
 * 2dp inset, 17dp main radius, 6dp near radius, 8dp tail zone, and the path
 * winds from the tail tip — bottom edge starts at the tip (2.6dp from the
 * outer edge) so close() forms the tail's inner edge. The tail hook itself
 * is an 83° arc (smallRad=6dp): rect(bodyRight, h-pad-21dp,
 * bodyRight+13dp, h-pad-1dp), start 180°, sweep -83° — a tight 9dp hook,
 * not a bezier blob.
 */
private fun telegramBubblePath(
    size: androidx.compose.ui.geometry.Size,
    density: androidx.compose.ui.unit.Density,
    topNear: Boolean,
    bottomNear: Boolean,
    drawTail: Boolean,
): Path = with(density) {
    val w = size.width
    val h = size.height
    val pad = 2.dp.toPx()
    val rad = TelegramColors.BubbleRadius.toPx()
    val near = TelegramColors.BubbleNearRadius.toPx()
    val tailZone = TelegramColors.BubbleTailZone.toPx()

    val bodyRight = w - tailZone
    val topR = if (topNear) near else rad
    val botR = if (bottomNear) near else rad

    Path().apply {
        if (drawTail) {
            // Tail tip at the bottom edge, 2.6dp from the outer edge.
            val tipX = w - 2.6f.dp.toPx()
            val tipY = h - pad
            moveTo(tipX, tipY)
            // Bottom edge.
            lineTo(pad + botR, h - pad)
            arcTo(Rect(pad, h - pad - 2 * botR, pad + 2 * botR, h - pad), 90f, 90f, false)
            // Left edge up.
            lineTo(pad, pad + topR)
            arcTo(Rect(pad, pad, pad + 2 * topR, pad + 2 * topR), 180f, 90f, false)
            // Top edge.
            lineTo(bodyRight - topR, pad)
            arcTo(Rect(bodyRight - 2 * topR, pad, bodyRight, pad + 2 * topR), 270f, 90f, false)
            // Right edge down to the tail hook (smallRad 6dp + 3dp).
            lineTo(bodyRight, h - pad - 9.dp.toPx())
            // Tail hook arc; close() draws the inner edge back to the tip.
            arcTo(
                Rect(
                    bodyRight, h - pad - 21.dp.toPx(),
                    bodyRight + 13.dp.toPx(), h - pad - 1.dp.toPx(),
                ),
                180f, -83f, false,
            )
            close()
        } else {
            moveTo(bodyRight - botR, h - pad)
            // Bottom edge.
            lineTo(pad + botR, h - pad)
            arcTo(Rect(pad, h - pad - 2 * botR, pad + 2 * botR, h - pad), 90f, 90f, false)
            // Left edge up.
            lineTo(pad, pad + topR)
            arcTo(Rect(pad, pad, pad + 2 * topR, pad + 2 * topR), 180f, 90f, false)
            // Top edge.
            lineTo(bodyRight - topR, pad)
            arcTo(Rect(bodyRight - 2 * topR, pad, bodyRight, pad + 2 * topR), 270f, 90f, false)
            // Bottom-right corner arc.
            lineTo(bodyRight, h - pad - botR)
            arcTo(
                Rect(bodyRight - 2 * botR, h - pad - 2 * botR, bodyRight, h - pad),
                0f, 90f, false,
            )
            close()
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
