package com.zepdriver.pinet.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val Light = lightColorScheme(
    primary = Color(0xFFA5103F),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFD9DE),
    onPrimaryContainer = Color(0xFF400012),
    secondary = Color(0xFF2E6B3C),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFB1F1B8),
    onSecondaryContainer = Color(0xFF002109),
    tertiaryContainer = Color(0xFFFFDEA6),
    onTertiaryContainer = Color(0xFF271900),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFFFB2BE),
    onPrimary = Color(0xFF660025),
    primaryContainer = Color(0xFF8A0733),
    onPrimaryContainer = Color(0xFFFFD9DE),
    secondary = Color(0xFF96D59E),
    onSecondary = Color(0xFF003915),
    secondaryContainer = Color(0xFF135225),
    onSecondaryContainer = Color(0xFFB1F1B8),
    tertiaryContainer = Color(0xFF5D4200),
    onTertiaryContainer = Color(0xFFFFDEA6),
)

/** Follows the system's light/dark setting, and its wallpaper colours on Android 12+. */
@Composable
fun PiNetTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(LocalContext.current) else dynamicLightColorScheme(LocalContext.current)
        dark -> Dark
        else -> Light
    }
    MaterialTheme(colorScheme = colors, content = content)
}
