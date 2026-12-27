package org.aircastify.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** The icon's colours: teal to navy, with the warm sail kept for the one main action. */
object Brand {
    val Navy = Color(0xFF081A2B)
    val Raised = Color(0xFF10293D)
    val High = Color(0xFF1C3C53)
    val Teal = Color(0xFF5ADBCF)
    val Text = Color(0xFFEDF7F6)
    val Quiet = Color(0xFFA9C1CB)
    val Sail = Brush.linearGradient(listOf(Color(0xFFFFE08A), Color(0xFFFF9A56), Color(0xFFF66F66)))
    val Sea = Brush.verticalGradient(0f to Color(0xFF17968F), .45f to Color(0xFF0C4F68), 1f to Navy)
}

private val colors = darkColorScheme(
    primary = Brand.Teal, onPrimary = Brand.Navy,
    primaryContainer = Brand.High, onPrimaryContainer = Brand.Text,
    secondary = Brand.Teal, onSecondary = Brand.Navy,
    secondaryContainer = Brand.High, onSecondaryContainer = Brand.Teal,
    background = Brand.Navy, onBackground = Brand.Text,
    surface = Brand.Navy, onSurface = Brand.Text,
    surfaceVariant = Brand.High, onSurfaceVariant = Brand.Quiet,
    surfaceContainerLow = Brand.Raised, surfaceContainer = Brand.High, surfaceContainerHigh = Brand.Raised, surfaceContainerHighest = Brand.High,
    outline = Brand.Quiet, outlineVariant = Brand.High,
)

private val digits = TextStyle(fontFeatureSettings = "tnum") // digits of one width, so times don't wobble

private val type = Typography(
    displayMedium = TextStyle(fontSize = 52.sp, lineHeight = 58.sp, fontWeight = FontWeight.Bold).merge(digits),
    headlineMedium = TextStyle(fontSize = 30.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold, letterSpacing = (-.3).sp),
    headlineSmall = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold), // dialog titles
    titleLarge = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold),
    titleMedium = TextStyle(fontSize = 17.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 23.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    labelLarge = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium).merge(digits),
)

@Composable
fun AirCastifyTheme(content: @Composable () -> Unit) = MaterialTheme(colors, typography = type, content = content)
