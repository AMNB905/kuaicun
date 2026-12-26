package com.am.kuaicun.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Brand = Color(0xFF4C6FFF)

private val LightColors = lightColorScheme(
    primary = Brand,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE3EAFF),
    onPrimaryContainer = Color(0xFF102A8C),
    secondaryContainer = Color(0xFFE8ECF6),
    onSecondaryContainer = Color(0xFF1B2333),
    background = Color(0xFFF5F6FA),
    surface = Color.White,
    surfaceVariant = Color(0xFFF0F2F8),
    onSurface = Color(0xFF151A24),
    onSurfaceVariant = Color(0xFF5B6475),
    outline = Color(0xFFC9D0DD),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF9DB1FF),
    onPrimary = Color(0xFF0F1F5C),
    primaryContainer = Color(0xFF2A3A7A),
    onPrimaryContainer = Color(0xFFDCE3FF),
    secondaryContainer = Color(0xFF232A3A),
    onSecondaryContainer = Color(0xFFDDE2EE),
    background = Color(0xFF0F1218),
    surface = Color(0xFF171B23),
    surfaceVariant = Color(0xFF1E2430),
    onSurface = Color(0xFFE8ECF4),
    onSurfaceVariant = Color(0xFFA6B0C3),
    outline = Color(0xFF3A4354),
)

@Composable
fun KuaicunTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        content = content,
    )
}