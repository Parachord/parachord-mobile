package com.parachord.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.parachord.android.ui.theme.releaseTypeColor
import com.parachord.shared.ui.ReleaseBadgeSpec

/**
 * A release's type badge off the art (desktop's `.release-badge`, the shared
 * [ReleaseBadgeSpec]; iOS's `PCReleaseBadge`): the type in capitals in its
 * colour, on a tint of it.
 */
@Composable
fun ReleaseTypeBadge(type: String, modifier: Modifier = Modifier) {
    val color = releaseTypeColor(type)
    Text(
        text = ReleaseBadgeSpec.label(type),
        fontSize = ReleaseBadgeSpec.TEXT_SIZE.sp,
        fontWeight = FontWeight(ReleaseBadgeSpec.TEXT_WEIGHT),
        letterSpacing = ReleaseBadgeSpec.LETTER_SPACING_EM.em,
        maxLines = 1,
        color = color,
        modifier = modifier
            .clip(RoundedCornerShape(ReleaseBadgeSpec.RADIUS.dp))
            .background(color.copy(alpha = ReleaseBadgeSpec.TINT_ALPHA))
            .padding(horizontal = ReleaseBadgeSpec.PADDING_H.dp, vertical = ReleaseBadgeSpec.PADDING_V.dp),
    )
}
