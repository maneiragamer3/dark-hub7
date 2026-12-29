package com.operax.browser.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Google Chrome Mobile Dark Palette
private val OPeRaXDarkPalette = darkColorScheme(
    primary = Color(0xFF8AB4F8),
    secondary = Color(0xFF8B5CF6),
    background = Color(0xFF202124),
    surface = Color(0xFF202124),
    surfaceVariant = Color(0xFF303134),
    onPrimary = Color(0xFF202124),
    onSecondary = Color.White,
    onBackground = Color(0xFFE8EAED),
    onSurface = Color(0xFFE8EAED),
    onSurfaceVariant = Color(0xFF9AA0A6),
    outline = Color(0xFF3C4043)
)

// Google Chrome Mobile Light Palette
private val OPeRaXLightPalette = lightColorScheme(
    primary = Color(0xFF1A73E8),
    secondary = Color(0xFF7C3AED),
    background = Color(0xFFFFFFFF),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFF1F3F4),
    onPrimary = Color.White,
    onSecondary = Color.White,
    onBackground = Color(0xFF202124),
    onSurface = Color(0xFF202124),
    onSurfaceVariant = Color(0xFF5F6368),
    outline = Color(0xFFDADCE0)
)

@Composable
fun OPeRaXTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) OPeRaXDarkPalette else OPeRaXLightPalette,
        content = content
    )
}
