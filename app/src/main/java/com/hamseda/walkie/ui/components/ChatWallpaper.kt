package com.hamseda.walkie.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Lightweight, clean-room Telegram-inspired wallpaper.
 *
 * The pattern geometry is cached for the measured size and theme. The draw
 * phase paints only two combined paths, avoiding per-frame random generation,
 * Path allocation and dozens of individual draw operations on older phones.
 */
@Composable
fun ChatWallpaper(dark: Boolean, modifier: Modifier = Modifier) {
    val ink = (if (dark) Color.White else Color(0xFF0E7C7B))
        .copy(alpha = if (dark) 0.055f else 0.06f)

    Canvas(
        modifier = modifier.drawWithCache {
            val strokeWidth = 1.6f.dp.toPx()
            val cell = 104.dp.toPx()
            val outlinePath = Path()
            val dotPath = Path()
            val rng = Random(0x2A4D2048L)

            var row = 0
            var cy = cell * 0.5f
            while (cy < size.height + cell) {
                var cx = cell * 0.5f + (if (row % 2 == 1) cell * 0.5f else 0f)
                while (cx < size.width + cell) {
                    val x = cx + (rng.nextFloat() - 0.5f) * cell * 0.45f
                    val y = cy + (rng.nextFloat() - 0.5f) * cell * 0.45f
                    val s = 7.dp.toPx() + rng.nextFloat() * 6.dp.toPx()
                    when (rng.nextInt(6)) {
                        0 -> outlinePath.addOval(Rect(x - s, y - s, x + s, y + s))
                        1 -> {
                            val angle = Math.toRadians((rng.nextFloat() * 90f).toDouble())
                            val dx = cos(angle).toFloat() * s
                            val dy = sin(angle).toFloat() * s
                            outlinePath.moveTo(x - dx, y - dy)
                            outlinePath.lineTo(x + dx, y + dy)
                            outlinePath.moveTo(x + dy, y - dx)
                            outlinePath.lineTo(x - dy, y + dx)
                        }
                        2 -> {
                            val radius = s * 0.3f
                            dotPath.addOval(Rect(x - radius, y - radius, x + radius, y + radius))
                        }
                        3 -> outlinePath.addArc(
                            Rect(x - s, y - s, x + s, y + s),
                            rng.nextFloat() * 360f,
                            200f,
                        )
                        4 -> {
                            outlinePath.moveTo(x, y - s)
                            outlinePath.lineTo(x + s * 0.7f, y)
                            outlinePath.lineTo(x, y + s)
                            outlinePath.lineTo(x - s * 0.7f, y)
                            outlinePath.close()
                        }
                        else -> {
                            outlinePath.moveTo(x - s, y)
                            outlinePath.quadraticTo(x - s * 0.5f, y - s * 0.85f, x, y)
                            outlinePath.quadraticTo(x + s * 0.5f, y + s * 0.85f, x + s, y)
                        }
                    }
                    cx += cell
                }
                cy += cell
                row++
            }

            onDrawBehind {
                drawPath(outlinePath, ink, style = Stroke(width = strokeWidth))
                drawPath(dotPath, ink)
            }
        },
    ) {}
}
