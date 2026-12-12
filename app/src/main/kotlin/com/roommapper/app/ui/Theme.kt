package com.roommapper.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Scheme = darkColorScheme(
    primary = Color(0xFF7CB7FF), onPrimary = Color(0xFF00315C),
    secondary = Color(0xFFFFB86B), background = Color(0xFF101418), surface = Color(0xFF181D23),
    onBackground = Color(0xFFE3E8EE), onSurface = Color(0xFFE3E8EE), surfaceVariant = Color(0xFF232A32),
)

@Composable fun RoomMapperTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = Scheme, content = content)
