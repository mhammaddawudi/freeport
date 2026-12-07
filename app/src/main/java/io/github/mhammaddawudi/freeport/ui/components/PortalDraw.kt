package io.github.mhammaddawudi.freeport.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Everything one frame of the portal needs; all animation values are 0..1. */
internal data class PortalFrame(
    val spin: Float,
    val ripple: Float,
    val pulse: Float,
    val glow: Float,
    val busyGlow: Float,
    val grow: Float,
    val progress: Float,
    val core: Color,
    val rim: Color,
    val aurora: List<Color>,
    val discTop: Color,
    val discBottom: Color,
    val track: Color,
    val dark: Boolean,
    /** The light waves leaving a connected portal; off on low-end phones. */
    val waves: Boolean = true,
)

/**
 * Flat and plain: a thin track that fills while a session comes up, around
 * a disc with the power mark. Connected, the ring and the disc turn solid
 * green with the mark cut out of it, so the state reads from across a room.
 * No gradients, halos or motion beyond the progress itself.
 */
internal fun DrawScope.drawPortal(f: PortalFrame) {
    val centre = center
    val ring = size.minDimension / 2f * 0.58f * f.grow
    val stroke = 3.dp.toPx()
    val green = f.aurora.first()
    val box = Offset(centre.x - ring, centre.y - ring)
    val span = Size(ring * 2, ring * 2)

    drawCircle(f.track.copy(alpha = if (f.dark) 0.14f else 0.16f), ring, centre, style = Stroke(stroke))
    if (f.busyGlow > 0.01f) {
        drawArc(
            color = f.core,
            startAngle = -90f,
            sweepAngle = 360f * f.progress,
            useCenter = false,
            topLeft = box,
            size = span,
            style = Stroke(stroke, cap = StrokeCap.Round),
            alpha = f.busyGlow,
        )
    }
    if (f.glow > 0.01f) {
        drawArc(
            color = green,
            startAngle = -90f,
            sweepAngle = 360f * f.glow,
            useCenter = false,
            topLeft = box,
            size = span,
            style = Stroke(stroke, cap = StrokeCap.Round),
        )
    }

    val disc = ring - stroke * 3f
    drawCircle(f.discTop, disc, centre)
    drawCircle(green, disc, centre, alpha = f.glow)
    drawCircle(f.track.copy(alpha = 0.10f * (1f - f.glow)), disc, centre, style = Stroke(1.dp.toPx()))

    val idleMark = if (f.busyGlow > 0.01f) f.core else f.track
    drawPowerMark(lerp(idleMark, f.discBottom, f.glow), ring * 0.32f, 6.dp.toPx(), centre)
}

private fun DrawScope.drawPowerMark(color: Color, radius: Float, stroke: Float, centre: Offset) {
    drawArc(
        color = color,
        startAngle = 300f,
        sweepAngle = 300f,
        useCenter = false,
        topLeft = Offset(centre.x - radius, centre.y - radius + radius * 0.12f),
        size = Size(radius * 2, radius * 2),
        style = Stroke(stroke, cap = StrokeCap.Round),
    )
    drawLine(
        color = color,
        start = Offset(centre.x, centre.y - radius * 1.15f),
        end = Offset(centre.x, centre.y + radius * 0.05f),
        strokeWidth = stroke,
        cap = StrokeCap.Round,
    )
}
