package com.parachord.android.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.parachord.android.playback.carAudioFormatDrawableRes

/**
 * Tintable graphical quality / spatial badge shared across Settings and Phone
 * Now Playing, backed by the same `ic_car_fmt_quality_*` VectorDrawables used
 * by Android Auto / AAOS `ContentFormatView`.
 */
@Composable
fun AudioFormatBadge(
    iconName: String,
    tint: Color,
    modifier: Modifier = Modifier,
    badgeHeight: Dp = 18.dp,
    contentDescription: String? = null,
) {
    val resId = carAudioFormatDrawableRes(iconName) ?: return
    Image(
        painter = painterResource(resId),
        contentDescription = contentDescription,
        colorFilter = ColorFilter.tint(tint),
        contentScale = ContentScale.Fit,
        modifier = modifier.height(badgeHeight),
    )
}

/**
 * Consistent `<Label> [Badge]` pair used across Settings (`Ultra HD [UHD]`,
 * `High [HD]`, `Standard [SD]`, `Data saver [LD]`) and Phone Now Playing
 * (`Dolby Atmos [ATMOS]`, `Spatial [SPATIAL]`, `Ultra HD [UHD]`, ...).
 */
@Composable
fun QualityLabelWithBadge(
    label: String,
    iconName: String,
    tint: Color,
    modifier: Modifier = Modifier,
    badgeTint: Color = tint,
    textStyle: TextStyle = LocalTextStyle.current,
    badgeHeight: Dp = 18.dp,
    spacing: Dp = 6.dp,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing),
    ) {
        Text(
            text = label,
            style = textStyle,
            color = tint,
        )
        AudioFormatBadge(
            iconName = iconName,
            tint = badgeTint,
            badgeHeight = badgeHeight,
            contentDescription = null,
        )
    }
}
