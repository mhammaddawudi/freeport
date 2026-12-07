package io.github.mhammaddawudi.freeport.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * The colours that change with the theme.
 *
 * Light is not the dark palette inverted: the accents are re-picked so they
 * keep their contrast against a near-white ground, where the neon versions
 * would wash out. Nothing in the light palette is black — the darkest value
 * is the ink used for text.
 */
@Immutable
data class WarpPalette(
    val void: Color,
    val abyss: Color,
    val surface: Color,
    val surfaceRaised: Color,
    val hairline: Color,
    val hairlineStrong: Color,
    val ink: Color,
    val inkMuted: Color,
    val inkFaint: Color,
    val cyan: Color,
    val selected: Color,
    val control: Color,
    val aqua: Color,
    val mint: Color,
    val violet: Color,
    val indigo: Color,
    val amber: Color,
    val coral: Color,
    val rose: Color,
    /** Magenta: the colour of a session coming up. */
    val flare: Color,
    /** What raised surfaces cast; a black shadow on a light ground reads as dirt. */
    val shadow: Color,
    /** The top of the update card's gradient, a shade off the raised surface. */
    val sheetTop: Color,
    val isDark: Boolean,
)

/**
 * Charcoal and cream, the logo's own two colours, with champagne gold for
 * what is chosen. Quiet on purpose: no neon, nothing glowing. The states
 * keep their meaning — stone at rest, champagne while a session comes up,
 * sage once it carries traffic — in tones muted enough to sit together.
 */
val DarkPalette = WarpPalette(
    void = Color(0xFF0E0D0C),
    abyss = Color(0xFF131210),
    surface = Color(0xFF1A1917),
    surfaceRaised = Color(0xFF23211E),
    hairline = Color(0x1FF3EDE2),
    hairlineStrong = Color(0x40F3EDE2),
    ink = Color(0xFFF3EDE2),
    inkMuted = Color(0xFFB3AA9C),
    inkFaint = Color(0xFF6F685E),

    mint = Color(0xFF4FCB86),
    cyan = Color(0xFFEDE6DA),
    selected = Color(0xFFD8B97A),
    control = Color(0xFFF0E9DD),
    aqua = Color(0xFFC9B48A),

    violet = Color(0xFFD9C7A6),
    indigo = Color(0xFFA89276),

    amber = Color(0xFFE2B866),
    coral = Color(0xFFE09A82),
    rose = Color(0xFFE0675E),
    flare = Color(0xFFE9C987),
    shadow = Color(0xFF000000),
    sheetTop = Color(0xFF2A2824),
    isDark = true,
)

/** Day: warm cream paper with charcoal ink and bronze where dark has champagne. */
val LightPalette = WarpPalette(
    void = Color(0xFFF4EFE6),
    abyss = Color(0xFFEDE6DA),
    surface = Color(0xFFFAF7F1),
    surfaceRaised = Color(0xFFFFFDF9),
    hairline = Color(0x1A1F1A12),
    hairlineStrong = Color(0x3D1F1A12),
    ink = Color(0xFF1C1A17),
    inkMuted = Color(0xFF5E574C),
    inkFaint = Color(0xFF9A9183),

    mint = Color(0xFF1E9457),
    cyan = Color(0xFF24211C),
    selected = Color(0xFF8C6A2E),
    control = Color(0xFF1F1D19),
    aqua = Color(0xFF8C6A2E),

    violet = Color(0xFF6E5530),
    indigo = Color(0xFF5A4A36),

    amber = Color(0xFFA8740F),
    coral = Color(0xFFB4553E),
    rose = Color(0xFFB83A33),
    flare = Color(0xFF9C7425),
    shadow = Color(0xFF5A4F3E),
    sheetTop = Color(0xFFFFFFFF),
    isDark = false,
)

val LocalWarpPalette = staticCompositionLocalOf { DarkPalette }

/**
 * Call sites read colours from here.
 *
 * Every colour resolves through the palette in force, which is why these are
 * composable getters rather than plain constants.
 */
object WarpColors {

    val Void: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.void
    val Abyss: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.abyss
    val Surface: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.surface
    val SurfaceRaised: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.surfaceRaised
    val Hairline: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.hairline
    val HairlineStrong: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.hairlineStrong
    val Ink: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.ink
    val InkMuted: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.inkMuted
    val InkFaint: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.inkFaint
    val Cyan: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.cyan
    val Selected: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.selected
    val Control: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.control
    val Aqua: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.aqua
    val Mint: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.mint
    val Violet: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.violet
    val Indigo: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.indigo
    val Amber: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.amber
    val Coral: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.coral
    val Rose: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.rose
    val Flare: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.flare
    val Shadow: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.shadow
    val SheetTop: Color @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.sheetTop
    val IsDark: Boolean @Composable @ReadOnlyComposable get() = LocalWarpPalette.current.isDark
}

/** The brand's accent run, left to right: cream, champagne, sage. */
object Aurora {
    @Composable
    @ReadOnlyComposable
    fun colors(): List<Color> {
        val p = LocalWarpPalette.current
        return listOf(p.violet, p.aqua, p.mint)
    }
}
