package io.github.mhammaddawudi.freeport.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mhammaddawudi.freeport.ui.theme.WarpColors

/**
 * The chosen option on one row; tapped, the others open beneath it, one per
 * row. The same shape as the exit-country picker, for lists too long to fit
 * side by side.
 */
@Composable
fun <T> DropdownPicker(
    options: List<T>,
    selected: T,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    val shape = RoundedCornerShape(12.dp)
    val turn by animateFloatAsState(if (open) -90f else 90f, label = "dropdownChevron")
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clip(shape)
                .border(1.dp, if (open) accent.copy(alpha = 0.6f) else WarpColors.Hairline, shape)
                .clickable(role = Role.DropdownList) { open = !open }
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OptionText(label(selected), WarpColors.Ink, Modifier.weight(1f))
            Glyph(GlyphKind.Chevron, WarpColors.InkMuted, Modifier.size(16.dp).rotate(turn), strokeWidth = 1.8.dp)
        }
        AnimatedVisibility(
            visible = open,
            enter = fadeIn(tween(180)) + expandVertically(tween(180)),
            exit = fadeOut(tween(140)) + shrinkVertically(tween(140)),
        ) {
            Column(
                Modifier
                    .padding(top = 6.dp)
                    .fillMaxWidth()
                    .heightIn(max = 264.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .border(1.dp, WarpColors.Hairline, RoundedCornerShape(14.dp))
                    .verticalScroll(rememberScrollState())
                    .padding(4.dp),
            ) {
                options.forEach { option ->
                    val chosen = option == selected
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 42.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (chosen) accent.copy(alpha = 0.12f) else Color.Transparent)
                            .selectable(selected = chosen, role = Role.RadioButton) {
                                open = false
                                onSelect(option)
                            }
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OptionText(label(option), if (chosen) WarpColors.Ink else WarpColors.InkMuted, Modifier.weight(1f))
                        if (chosen) Glyph(GlyphKind.Check, accent, Modifier.size(16.dp), strokeWidth = 2.dp)
                    }
                }
            }
        }
    }
}

@Composable
private fun OptionText(text: String, color: Color, modifier: Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}
