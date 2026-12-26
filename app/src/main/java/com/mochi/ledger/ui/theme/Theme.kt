package com.mochi.ledger.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val BgApp = Color(0xFFF7F8F5)
val CardBg = Color(0xFFFFFFFF)
val MintPrimary = Color(0xFF3BA99C)
val MintDeep = Color(0xFF2B8C80)
val MintSoft = Color(0xFFE7F6F3)
val MintBright = Color(0xFF63D2C6)
val AmberWarn = Color(0xFFE89B25)
val AmberSoft = Color(0xFFFDF3E1)
val AmberDeep = Color(0xFFB37410)
val DangerOver = Color(0xFFE05252)
val DangerSoft = Color(0xFFFCEBEC)
val PinkSoft = Color(0xFFFDEEEF)
val PinkDeep = Color(0xFFC94B5E)
val IncomeGreen = Color(0xFF2E9E7B)
val InkPrimary = Color(0xFF2D333B)
val InkSecondary = Color(0xFF7A828E)
val InkFaint = Color(0xFFA6ACB5)
val CardBorder = Color(0xFFECE9E1)

private val MochiColorScheme = lightColorScheme(
    primary = MintPrimary,
    onPrimary = Color.White,
    primaryContainer = MintSoft,
    onPrimaryContainer = MintDeep,
    secondary = MintDeep,
    onSecondary = Color.White,
    secondaryContainer = MintSoft,
    onSecondaryContainer = MintDeep,
    background = BgApp,
    onBackground = InkPrimary,
    surface = CardBg,
    onSurface = InkPrimary,
    surfaceVariant = Color(0xFFF3F4EF),
    onSurfaceVariant = InkSecondary,
    outline = CardBorder,
    error = DangerOver,
    onError = Color.White
)

private val MochiTypography = Typography(
    headlineMedium = TextStyle(fontSize = 28.sp, fontWeight = FontWeight.ExtraBold, color = InkPrimary),
    titleLarge = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, color = InkPrimary),
    titleMedium = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Bold, color = InkPrimary),
    bodyLarge = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Normal, color = InkPrimary),
    bodyMedium = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Normal, color = InkPrimary),
    bodySmall = TextStyle(fontSize = 11.5.sp, fontWeight = FontWeight.Normal, color = InkSecondary)
)

@Composable
fun MochiTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = MochiColorScheme,
        typography = MochiTypography,
        shapes = Shapes(
            small = RoundedCornerShape(10.dp),
            medium = RoundedCornerShape(14.dp),
            large = RoundedCornerShape(22.dp)
        ),
        content = content
    )
}
