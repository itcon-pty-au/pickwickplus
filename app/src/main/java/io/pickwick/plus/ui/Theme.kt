package io.pickwick.plus.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.isSpecified

/**
 * Dark teal-blue accent (user decision 2026-08-28), matching the launcher
 * icon's background (#0F5E6E in colors.xml). Material wants `primary` legible
 * *on* the dark background, so the logo colour itself appears only as the
 * container fill; `primary` is the same hue lifted until it reads as text.
 */
val PickwickPlusDarkColors = darkColorScheme(
    primary = Color(0xFF4FB3C6),
    onPrimary = Color(0xFF00323B),
    primaryContainer = Color(0xFF0F5E6E),
    onPrimaryContainer = Color(0xFFB8E4EC),
    secondary = Color(0xFFA8C9D0),
    onSecondary = Color(0xFF1C3238),
    secondaryContainer = Color(0xFF33494F),
    onSecondaryContainer = Color(0xFFCFE7EC),
    tertiary = Color(0xFFA5C8E4)
)

/** Phone type at 3 meters is unreadable; everything gains ~12% on TV. Kept a
 *  uniform scale (not a hand-tuned TV Typography) so the phone/TV layouts
 *  stay the same shapes, just legible. */
private const val TV_TYPE_SCALE = 1.12f

private fun TextStyle.scaled(factor: Float): TextStyle = copy(
    fontSize = if (fontSize.isSpecified) fontSize * factor else fontSize,
    lineHeight = if (lineHeight.isSpecified) lineHeight * factor else lineHeight
)

private fun tvTypography(): Typography {
    val base = Typography()
    return Typography(
        displayLarge = base.displayLarge.scaled(TV_TYPE_SCALE),
        displayMedium = base.displayMedium.scaled(TV_TYPE_SCALE),
        displaySmall = base.displaySmall.scaled(TV_TYPE_SCALE),
        headlineLarge = base.headlineLarge.scaled(TV_TYPE_SCALE),
        headlineMedium = base.headlineMedium.scaled(TV_TYPE_SCALE),
        headlineSmall = base.headlineSmall.scaled(TV_TYPE_SCALE),
        titleLarge = base.titleLarge.scaled(TV_TYPE_SCALE),
        titleMedium = base.titleMedium.scaled(TV_TYPE_SCALE),
        titleSmall = base.titleSmall.scaled(TV_TYPE_SCALE),
        bodyLarge = base.bodyLarge.scaled(TV_TYPE_SCALE),
        bodyMedium = base.bodyMedium.scaled(TV_TYPE_SCALE),
        bodySmall = base.bodySmall.scaled(TV_TYPE_SCALE),
        labelLarge = base.labelLarge.scaled(TV_TYPE_SCALE),
        labelMedium = base.labelMedium.scaled(TV_TYPE_SCALE),
        labelSmall = base.labelSmall.scaled(TV_TYPE_SCALE)
    )
}

/**
 * The one theme both activities apply: the dark scheme everywhere, plus the
 * TV type scale when running on a television. Byte-for-byte the old
 * `MaterialTheme(colorScheme = PickwickPlusDarkColors)` on phones.
 */
@Composable
fun PickwickPlusTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val isTv = remember { isTelevision(context) }
    MaterialTheme(
        colorScheme = PickwickPlusDarkColors,
        typography = if (isTv) remember { tvTypography() } else MaterialTheme.typography,
        content = content
    )
}
