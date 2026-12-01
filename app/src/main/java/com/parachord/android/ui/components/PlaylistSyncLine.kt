package com.parachord.android.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.parachord.android.R
import com.parachord.android.ui.theme.current
import com.parachord.shared.playlist.PlaylistSyncLine
import com.parachord.shared.playlist.SyncLineMenu
import com.parachord.shared.playlist.SyncLineMenuItem
import com.parachord.shared.playlist.SyncLineModel
import com.parachord.shared.playlist.SyncLineParty
import com.parachord.shared.ui.DesignTokens
import com.parachord.shared.ui.icons.AppIcon

/** Desktop's tile: 20 px icons, so four services and their arrows fit. */
private val TILE = 20.dp

/**
 * The playlist page's sync line (#898, desktop's `PlaylistSyncLine`): where a
 * playlist comes from and where it goes, one row of service icons joined by
 * arrows (→ one-way; ⇄ between every pair under N-way sync), a line under it,
 * and a menu for each icon and for the row (the chevron). On a phone each menu
 * is a bottom sheet with the same heading and items. Everything it shows comes
 * from the shared [PlaylistSyncLine]; this only draws it and hands each chosen
 * item to [onSelect].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlaylistSyncLineRow(
    model: SyncLineModel,
    nameOf: (String) -> String,
    onSelect: (SyncLineMenuItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    var openMenu by remember { mutableStateOf<SyncLineMenu?>(null) }
    val dim = if (model.paused) 0.5f else 1f
    val tertiary = DesignTokens.textTertiary.current()

    // An arrow in a tile-high box, so it centres on the icons beside it.
    @Composable
    fun arrow() = Box(modifier = Modifier.size(width = 14.dp, height = TILE), contentAlignment = Alignment.Center) {
        ParachordIcon(
            if (model.twoWay) AppIcon.ArrowLeftRight else AppIcon.ArrowRight,
            contentDescription = null,
            size = 14.dp,
            tint = tertiary,
        )
    }

    @Composable
    fun tile(party: SyncLineParty) {
        val description = PlaylistSyncLine.partyDescription(party, nameOf)
        Box(
            modifier = Modifier
                .alpha(dim)
                .semantics {
                    contentDescription = "${nameOf(party.id)}: $description"
                    role = Role.Button
                }
                .hapticClickable { openMenu = PlaylistSyncLine.partyMenu(party, nameOf) },
        ) {
            ResolverIconSquare(resolver = party.id, size = TILE)
            if (party.problem != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 3.dp, y = (-3).dp)
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(2.dp)
                        .clip(CircleShape)
                        .background(DesignTokens.warning.current()),
                )
            }
        }
    }

    @Composable
    // The launcher icon's two vector layers. Not widget_art_logo: that's a
    // layer-list, which painterResource refuses (it threw on every page that
    // showed this icon).
    fun here() = Box(
        modifier = Modifier
            .alpha(dim)
            .size(TILE)
            .clip(RoundedCornerShape(4.dp))
            .semantics { contentDescription = PlaylistSyncLine.HERE_LABEL },
    ) {
        Image(painter = painterResource(R.drawable.ic_launcher_background), contentDescription = null, modifier = Modifier.matchParentSize())
        Image(painter = painterResource(R.drawable.ic_launcher_foreground), contentDescription = null, modifier = Modifier.matchParentSize())
    }

    // Centred under the page's title and source line: the bordered row hugs its
    // icons and chevron, and the summary is centred under it.
    Column(modifier = modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            modifier = Modifier
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(6.dp))
                .padding(4.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // The tiles wrap among themselves; the chevron keeps its place on the first line.
            FlowRow(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .heightIn(min = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val source = model.source
                val mirrors = model.mirrors
                if (source != null) tile(source) else here()
                if (model.twoWay) {
                    mirrors.forEach { arrow(); tile(it) }
                } else {
                    arrow()
                    if (mirrors.isNotEmpty()) mirrors.forEach { tile(it) } else here()
                }
            }
            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .semantics {
                        contentDescription = PlaylistSyncLine.ROW_MENU_LABEL
                        role = Role.Button
                    }
                    .hapticClickable { openMenu = PlaylistSyncLine.rowMenu(model, nameOf) },
                contentAlignment = Alignment.Center,
            ) {
                ParachordIcon(AppIcon.ChevronDown, contentDescription = null, size = 16.dp, tint = DesignTokens.textSecondary.current())
            }
        }
        val summary = PlaylistSyncLine.summary(model, nameOf)
        if (summary.isNotEmpty()) {
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = DesignTokens.textSecondary.current(),
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }

    openMenu?.let { menu ->
        SyncLineMenuSheet(
            menu = menu,
            onDismiss = { openMenu = null },
            onSelect = { item ->
                openMenu = null
                onSelect(item)
            },
        )
    }
}

@Composable
private fun SyncLineMenuSheet(
    menu: SyncLineMenu,
    onDismiss: () -> Unit,
    onSelect: (SyncLineMenuItem) -> Unit,
) {
    MenuSheet(heading = menu.heading, onDismiss = onDismiss) {
        menu.items.forEach { item ->
            MenuSheetRow(
                label = item.label,
                onClick = { onSelect(item) },
                enabled = item.enabled,
                separatorBefore = item.separatorBefore,
            )
        }
    }
}
