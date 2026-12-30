package com.galaxy.wear.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.galaxy.wear.ui.theme.SpaceBlack
import com.galaxy.wear.ui.theme.SurfaceGlass
import com.galaxy.wear.ui.theme.WhitePrimary
import com.galaxy.wear.ui.triggerHaptic

/** 平的胶囊按钮:白底黑字是这一页要做的那件事,[quiet] 是旁边的次要选择。 */
@Composable
fun Pill(text: String, quiet: Boolean = false, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val context = LocalContext.current
    Text(
        text,
        style = MaterialTheme.typography.caption1,
        color = if (quiet) WhitePrimary else SpaceBlack,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .clip(CircleShape)
            .background(if (quiet) SurfaceGlass else WhitePrimary)
            .clickable { triggerHaptic(context); onClick() }
            .padding(horizontal = if (quiet) 14.dp else 22.dp, vertical = if (quiet) 7.dp else 10.dp),
    )
}

/** 平的圆按钮:[main] 白底黑图标,其余深灰底白图标。 */
@Composable
fun RoundButton(icon: ImageVector, name: String, size: Dp, main: Boolean = false, onClick: () -> Unit) {
    val context = LocalContext.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(if (main) WhitePrimary else SurfaceGlass)
            .clickable { triggerHaptic(context); onClick() },
    ) {
        Icon(icon, contentDescription = name, tint = if (main) SpaceBlack else WhitePrimary, modifier = Modifier.size(size * 0.48f))
    }
}
