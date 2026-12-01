package com.parachord.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * A playlist page's menus on a phone (#898): a bottom sheet with a heading and
 * rows, in the always-dark style of the app's other menus. The sync line's
 * menus and the Auto-update menu both use it, so they open the same way.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MenuSheet(
    heading: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ModalBg,
        scrimColor = Color.Black.copy(alpha = 0.4f),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(vertical = 10.dp)
                    .size(width = 32.dp, height = 4.dp)
                    .background(color = Color.White.copy(alpha = 0.2f), shape = RoundedCornerShape(2.dp)),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .background(Brush.verticalGradient(listOf(ModalBg, ModalBgDarker)))
                .padding(bottom = 32.dp),
        ) {
            Text(
                text = heading,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = ModalTextActive,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
            content()
        }
    }
}

/** One row of a [MenuSheet]: a label, optionally something at its end (a switch). A disabled row only informs. */
@Composable
fun MenuSheetRow(
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    separatorBefore: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
) {
    if (separatorBefore) HorizontalDivider(color = ModalDivider)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (enabled) Modifier.hapticClickable(onClick = onClick) else Modifier)
            .padding(horizontal = 20.dp, vertical = if (trailing != null) 6.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 14.sp,
            color = if (enabled) ModalTextPrimary else ModalTextSecondary,
            modifier = Modifier.weight(1f),
        )
        trailing?.invoke()
    }
}
