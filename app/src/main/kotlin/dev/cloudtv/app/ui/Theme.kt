@file:OptIn(ExperimentalTextApi::class)

package dev.cloudtv.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.cloudtv.app.R

/** The seven bars of a television test card. They are the only strong colours in the app. */
val TestCardBars = listOf(
    Color(0xFFECEAE4), Color(0xFFF5C518), Color(0xFF1FB6C9), Color(0xFF2FAF5B),
    Color(0xFFD14FB4), Color(0xFFE5473C), Color(0xFF3557E0),
)

private val Light = lightColorScheme(
    primary = Color(0xFF14191D),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD5DCE1),
    onPrimaryContainer = Color(0xFF14191D),
    secondary = Color(0xFF46515A),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD5DCE1),
    onSecondaryContainer = Color(0xFF14191D),
    background = Color(0xFFEEF1F3),
    onBackground = Color(0xFF14191D),
    surface = Color(0xFFEEF1F3),
    onSurface = Color(0xFF14191D),
    onSurfaceVariant = Color(0xFF4A555D),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8FAFB),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFE2E7EA),
    surfaceContainerHighest = Color(0xFFD9DFE3),
    outline = Color(0xFF74808A),
    outlineVariant = Color(0xFFC7CFD5),
    inverseSurface = Color(0xFF262D33),
    inverseOnSurface = Color(0xFFE9EDEF),
    inversePrimary = Color(0xFFE9EDEF),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFE9EDEF),
    onPrimary = Color(0xFF12161A),
    primaryContainer = Color(0xFF303940),
    onPrimaryContainer = Color(0xFFE9EDEF),
    secondary = Color(0xFFB5C0C7),
    onSecondary = Color(0xFF12161A),
    secondaryContainer = Color(0xFF303940),
    onSecondaryContainer = Color(0xFFE9EDEF),
    background = Color(0xFF12161A),
    onBackground = Color(0xFFE9EDEF),
    surface = Color(0xFF12161A),
    onSurface = Color(0xFFE9EDEF),
    onSurfaceVariant = Color(0xFFAAB5BC),
    surfaceContainerLowest = Color(0xFF0C0F12),
    surfaceContainerLow = Color(0xFF171C20),
    surfaceContainer = Color(0xFF1C2227),
    surfaceContainerHigh = Color(0xFF262D33),
    surfaceContainerHighest = Color(0xFF303940),
    outline = Color(0xFF7F8B93),
    outlineVariant = Color(0xFF3A444C),
    inverseSurface = Color(0xFFE9EDEF),
    inverseOnSurface = Color(0xFF14191D),
    inversePrimary = Color(0xFF14191D),
    error = Color(0xFFF2B8B5),
    onError = Color(0xFF601410),
)

/** One family, wide for titles and normal for reading, from a single variable font. */
private fun archivo(weight: FontWeight, width: Float = 100f) =
    Font(R.font.archivo, weight, variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight), FontVariation.width(width)))

private val Reading = FontFamily(archivo(FontWeight.Normal), archivo(FontWeight.Medium), archivo(FontWeight.SemiBold))
private val Titles = FontFamily(archivo(FontWeight.SemiBold, 112f), archivo(FontWeight.Bold, 112f))

private val Type = Typography().run {
    fun TextStyle.title(weight: FontWeight = FontWeight.SemiBold) = copy(fontFamily = Titles, fontWeight = weight, lineBreak = LineBreak.Heading)
    fun TextStyle.reading(weight: FontWeight = FontWeight.Normal) = copy(fontFamily = Reading, fontWeight = weight, lineBreak = LineBreak.Paragraph)
    Typography(
        displayLarge = displayLarge.title(), displayMedium = displayMedium.title(), displaySmall = displaySmall.title(),
        headlineLarge = headlineLarge.title(), headlineSmall = headlineSmall.title(),
        headlineMedium = headlineMedium.title().copy(letterSpacing = (-0.3).sp),
        titleLarge = titleLarge.title(), titleMedium = titleMedium.reading(FontWeight.SemiBold), titleSmall = titleSmall.reading(FontWeight.SemiBold),
        bodyLarge = bodyLarge.reading().copy(letterSpacing = 0.sp), bodyMedium = bodyMedium.reading().copy(letterSpacing = 0.1.sp),
        bodySmall = bodySmall.reading().copy(letterSpacing = 0.2.sp),
        labelLarge = labelLarge.reading(FontWeight.SemiBold), labelMedium = labelMedium.reading(FontWeight.Medium),
        labelSmall = labelSmall.reading(FontWeight.Medium),
    )
}

@Composable
fun AppTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = if (dark) Dark else Light,
    shapes = Shapes(
        extraSmall = RoundedCornerShape(6.dp),
        small = RoundedCornerShape(10.dp),
        medium = RoundedCornerShape(16.dp),
        large = RoundedCornerShape(24.dp),
        extraLarge = RoundedCornerShape(32.dp),
    ),
    typography = Type,
    content = content,
)
