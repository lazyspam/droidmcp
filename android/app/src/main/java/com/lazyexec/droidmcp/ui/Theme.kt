package com.lazyexec.droidmcp.ui

import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily

/** Semantic status colours, used the same way everywhere (consistency builds trust). */
object StatusColors {
    val live = Color(0xFF34C759)
    val busy = Color(0xFF0A84FF)
    val warn = Color(0xFFFF9F0A)
    val error = Color(0xFFFF453A)
    val off = Color(0xFF8E8E93)
}

val Mono = FontFamily.Monospace

private val fallbackDark = darkColorScheme(
    primary = Color(0xFF7DD3A8), onPrimary = Color(0xFF00382A),
    primaryContainer = Color(0xFF0F5240), onPrimaryContainer = Color(0xFFA5F2CC),
    secondary = Color(0xFFB3CCBF), background = Color(0xFF0F1512), surface = Color(0xFF0F1512),
    surfaceVariant = Color(0xFF3F4944), onSurfaceVariant = Color(0xFFBFC9C2),
    surfaceContainerLowest = Color(0xFF0A0F0D), surfaceContainerLow = Color(0xFF171D1A),
    surfaceContainer = Color(0xFF1B211E), surfaceContainerHigh = Color(0xFF252B28),
    surfaceContainerHighest = Color(0xFF303633),
    outline = Color(0xFF89938D), outlineVariant = Color(0xFF3F4944),
)

/** DroidMCP is always dark, whatever the phone's own setting. */
@Composable
fun DroidTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    // Material You: follow the user's wallpaper colours when available, so the app feels like part of their phone.
    val colors = if (Build.VERSION.SDK_INT >= 31) dynamicDarkColorScheme(ctx) else fallbackDark
    MaterialTheme(colorScheme = colors, content = content)
}
