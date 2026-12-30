package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val GarageColorScheme = darkColorScheme(
    primary = HazardOrange,
    onPrimary = DarkInk,
    secondary = HazardAmber,
    onSecondary = DarkInk,
    tertiary = RustRed,
    background = ArenaBackground,
    onBackground = CreamText,
    surface = ArenaSurface,
    onSurface = CreamText,
    surfaceVariant = ArenaSurfaceVariant,
    onSurfaceVariant = MutedSand,
)

@Composable
fun MyApplicationTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = GarageColorScheme,
        typography = Typography,
        content = content,
    )
}
