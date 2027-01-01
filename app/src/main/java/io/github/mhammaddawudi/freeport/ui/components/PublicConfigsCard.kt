package io.github.mhammaddawudi.freeport.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.mhammaddawudi.freeport.R
import io.github.mhammaddawudi.freeport.core.ConnectionState
import io.github.mhammaddawudi.freeport.ui.theme.WarpColors
import kotlinx.coroutines.delay

/** A search this long is one the person has started to doubt. */
private const val DOUBT_MS = 12_000L

/** Whether [state] is one a person would look for another way out of; one still searching counts once [waitedLong]. */
internal fun needsAnotherWay(state: ConnectionState, waitedLong: Boolean): Boolean = when (state) {
    is ConnectionState.Failed, is ConnectionState.Reconnecting -> true
    is ConnectionState.Preparing, is ConnectionState.Scanning, is ConnectionState.Connecting -> waitedLong
    else -> false
}

private fun isSearching(state: ConnectionState): Boolean =
    state is ConnectionState.Preparing || state is ConnectionState.Scanning || state is ConnectionState.Connecting

/**
 * Leads from the home screen to the free public V2Ray configs, which many
 * people never found behind their tab. It steps aside while connected, and
 * offers itself as the way out when connecting drags on or fails.
 */
@Composable
fun PublicConfigsCard(state: ConnectionState, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val searching = isSearching(state)
    var waitedLong by remember { mutableStateOf(false) }
    LaunchedEffect(searching) {
        waitedLong = false
        if (searching) {
            delay(DOUBT_MS)
            waitedLong = true
        }
    }
    val urgent = needsAnotherWay(state, waitedLong)
    AnimatedVisibility(
        visible = state !is ConnectionState.Connected,
        enter = fadeIn(tween(260)) + expandVertically(tween(260)),
        exit = fadeOut(tween(160)) + shrinkVertically(tween(160)),
        modifier = modifier,
    ) {
        val shape = RoundedCornerShape(20.dp)
        val accent = WarpColors.Mint
        Row(
            modifier = Modifier
                .padding(bottom = 12.dp)
                .fillMaxWidth()
                .clip(shape)
                .background(accent.copy(alpha = if (urgent) 0.16f else 0.08f))
                .border(1.dp, accent.copy(alpha = if (urgent) 0.7f else 0.3f), shape)
                .clickable(role = Role.Button, onClick = onOpen)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(38.dp).clip(RoundedCornerShape(12.dp)).background(accent.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Glyph(GlyphKind.V2Ray, accent, Modifier.size(20.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(if (urgent) R.string.home_v2ray_stuck_title else R.string.home_v2ray_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = WarpColors.Ink,
                )
                Text(
                    stringResource(if (urgent) R.string.home_v2ray_stuck_desc else R.string.home_v2ray_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = WarpColors.InkMuted,
                )
            }
            Spacer(Modifier.width(10.dp))
            Text(
                stringResource(R.string.home_v2ray_open),
                style = MaterialTheme.typography.labelLarge,
                color = accent,
                maxLines = 1,
            )
        }
    }
}
