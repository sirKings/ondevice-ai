package dev.ondevice.ai.sample

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LabColors =
    lightColorScheme(
        primary = Color(0xFF285DB4),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFE0EAFF),
        onPrimaryContainer = Color(0xFF143B78),
        secondary = Color(0xFF506579),
        onSecondary = Color.White,
        secondaryContainer = Color(0xFFE4EBF1),
        onSecondaryContainer = Color(0xFF21394E),
        tertiary = Color(0xFF386B5B),
        tertiaryContainer = Color(0xFFDBEFE4),
        onTertiaryContainer = Color(0xFF234E40),
        background = Color(0xFFFAF8F4),
        onBackground = Color(0xFF1C2B3B),
        surface = Color(0xFFFAF8F4),
        onSurface = Color(0xFF1C2B3B),
        surfaceVariant = Color(0xFFE9EDF2),
        onSurfaceVariant = Color(0xFF516171),
        surfaceContainer = Color(0xFFF1F2F2),
        surfaceContainerLow = Color(0xFFF6F5F1),
        surfaceContainerHigh = Color(0xFFE9ECED),
        outline = Color(0xFF788694),
        outlineVariant = Color(0xFFD7DDE3),
        error = Color(0xFFA83737),
        errorContainer = Color(0xFFFFE9E5),
        onErrorContainer = Color(0xFF6C2828),
    )

@Composable
fun SampleTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = LabColors, typography = Typography(), content = content)
}
