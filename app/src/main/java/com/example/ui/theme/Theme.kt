package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.example.core.model.ThemePreference

private val ObsidianScheme = darkColorScheme(
    primary = CrimsonAccent,
    onPrimary = TextPureWhite,
    primaryContainer = CrimsonDeep,
    onPrimaryContainer = TextPureWhite,
    secondary = CrimsonSoft,
    onSecondary = ObsidianBlack,
    secondaryContainer = GraphiteElevated,
    onSecondaryContainer = TextPureWhite,
    tertiary = TextSilver,
    background = ObsidianBlack,
    onBackground = TextPureWhite,
    surface = CharcoalBase,
    onSurface = TextPureWhite,
    surfaceVariant = GraphiteCard,
    onSurfaceVariant = TextSilver,
    surfaceContainerLow = CharcoalBase,
    surfaceContainer = GraphiteCard,
    surfaceContainerHigh = GraphiteElevated,
    outline = HairlineBorderStrong,
    outlineVariant = HairlineBorder,
    error = ErrorRed,
    onError = TextPureWhite
)

private val CharcoalScheme = ObsidianScheme.copy(
    background = CharcoalThemeBg,
    surface = CharcoalThemeSurface,
    surfaceContainerLow = CharcoalThemeSurface,
    surfaceContainer = GraphiteElevated
)

private val CrimsonNoirScheme = ObsidianScheme.copy(
    background = CrimsonNoirBg,
    surface = CrimsonNoirSurface,
    surfaceContainerLow = CrimsonNoirSurface
)

val BgmShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(30.dp)
)

@Composable
fun BgmInjectTheme(
    themePreference: ThemePreference = ThemePreference.OBSIDIAN,
    content: @Composable () -> Unit
) {
    val colorScheme = when (themePreference) {
        ThemePreference.OBSIDIAN -> ObsidianScheme
        ThemePreference.CHARCOAL -> CharcoalScheme
        ThemePreference.CRIMSON_NOIR -> CrimsonNoirScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = BgmTypography,
        shapes = BgmShapes,
        content = content
    )
}
