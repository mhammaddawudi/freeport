package io.github.mhammaddawudi.freeport.ui.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

/**
 * Liquid glass over whatever is already drawn behind (a haze blur or a
 * translucent fill): a soft sheen from the top corner, a rim that catches the
 * light along the top and fades round the sides, and a faint glow where the
 * glass bends at the bottom edge.
 */
fun Modifier.liquidGlass(shape: Shape, dark: Boolean): Modifier = drawWithCache {
    val outline = shape.createOutline(size, layoutDirection, this)
    val rimWidth = 1.2.dp.toPx()
    val light = if (dark) 0.10f else 0.42f
    val sheen = Brush.linearGradient(
        0f to Color.White.copy(alpha = light),
        0.45f to Color.White.copy(alpha = light * 0.18f),
        1f to Color.Transparent,
        start = Offset.Zero,
        end = Offset(size.width * 0.55f, size.height * 1.4f),
    )
    val rim = Brush.verticalGradient(
        0f to Color.White.copy(alpha = if (dark) 0.42f else 0.9f),
        0.35f to Color.White.copy(alpha = if (dark) 0.08f else 0.30f),
        0.75f to Color.White.copy(alpha = if (dark) 0.04f else 0.18f),
        1f to Color.White.copy(alpha = if (dark) 0.22f else 0.55f),
    )
    val shade = Brush.verticalGradient(
        0.6f to Color.Transparent,
        1f to Color.Black.copy(alpha = if (dark) 0.18f else 0.05f),
    )
    onDrawWithContent {
        drawOutline(outline, sheen)
        drawOutline(outline, shade)
        drawContent()
        drawOutline(outline, rim, style = Stroke(rimWidth))
    }
}
