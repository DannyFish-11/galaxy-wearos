package com.galaxy.wear.ui.theme

import androidx.compose.runtime.Composable
import androidx.wear.compose.material.Colors
import androidx.wear.compose.material.MaterialTheme

private val GalaxyDarkColors = Colors(
    primary = WhitePrimary,
    primaryVariant = GrayMid,
    secondary = WhiteSecondary,      // #8E8E93
    secondaryVariant = WhiteSecondary,
    background = SpaceBlack,
    surface = SurfaceGlass,
    error = ErrorRed,
    onPrimary = SpaceBlack,
    onSecondary = WhitePrimary,
    onBackground = WhitePrimary,
    onSurface = WhitePrimary,
    onError = SpaceBlack,
)

@Composable
fun GalaxyWearTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colors = GalaxyDarkColors,
        typography = GalaxyTypography,
        content = content
    )
}
