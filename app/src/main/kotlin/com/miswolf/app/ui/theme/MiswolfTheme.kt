package com.miswolf.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

@Immutable
data class MiswolfColors(
    val canvas: Color = Color(0xFFFFFFFF),
    val surface: Color = Color(0xFFF5F6F8),
    val surfaceHover: Color = Color(0xFFECEEF2),
    val ink: Color = Color(0xFF1C2B33),
    val inkSecondary: Color = Color(0xFF5A6570),
    val inkMuted: Color = Color(0xFF646F7A),
    val hairline: Color = Color(0xFFEEF0F3),
    val border: Color = Color(0xFFE2E6EA),
    val primary: Color = Color(0xFF1C2B33),
    val onPrimary: Color = Color(0xFFFFFFFF),
    val brand: Color = Color(0xFF0467DF),
    val brandHover: Color = Color(0xFF0356B8),
    val stageBg: Color = Color(0xFF101820),
    val guideBarFill: Color = Color(0xFF2B3E52),
    val guideBarStroke: Color = Color(0xFF6E8FAE),
    val karaokeHit: Color = Color(0xFFFBBF24),
    val voiceHitLine: Color = Color(0xFFFFFFFF),
    val voiceMissLine: Color = Color(0xFFF87171),
    val nuanceMarker: Color = Color(0xFF93C5FD),
    val alert: Color = Color(0xFFB42318),
    val alertBg: Color = Color(0xFFFEF3F2),
)

@Immutable
data class MiswolfTypography(
    val metric: TextStyle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 40.sp,
        fontWeight = FontWeight.Bold,
        lineHeight = 44.sp,
        letterSpacing = (-0.03).em,
        fontFeatureSettings = "tnum",
    ),
    val display: TextStyle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 30.sp,
        fontWeight = FontWeight.Bold,
        lineHeight = 36.sp,
        letterSpacing = (-0.025).em,
    ),
    val lyric: TextStyle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 20.sp,
        fontWeight = FontWeight.Bold,
        lineHeight = 28.sp,
        letterSpacing = (-0.01).em,
    ),
    val title: TextStyle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 19.sp,
        fontWeight = FontWeight.Bold,
        lineHeight = 24.sp,
        letterSpacing = (-0.015).em,
    ),
    val heading: TextStyle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 17.sp,
        fontWeight = FontWeight.Bold,
        lineHeight = 23.sp,
    ),
    val body: TextStyle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 16.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 24.sp,
    ),
    val sub: TextStyle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 13.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 19.sp,
    ),
    val nav: TextStyle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        lineHeight = 14.sp,
    ),
)

@Immutable
data class MiswolfSpacing(
    val xs: Dp = 4.dp,
    val sm: Dp = 8.dp,
    val md: Dp = 12.dp,
    val lg: Dp = 16.dp,
    val xl: Dp = 24.dp,
    val xxl: Dp = 32.dp,
    val screenMargin: Dp = 22.dp,
    val sectionGap: Dp = 28.dp,
    val topBreathingMain: Dp = 12.dp,
    val topBreathingSub: Dp = 8.dp,
)

@Immutable
data class MiswolfRadius(
    val card: Dp = 16.dp,
    val control: Dp = 12.dp,
    val pill: Dp = 999.dp,
)

@Immutable
data class MiswolfHeights(
    val primaryMin: Dp = 56.dp,
    val standardMin: Dp = 48.dp,
    val recTrigger: Dp = 72.dp,
    val touchTargetMin: Dp = 48.dp,
    val waveformHeight: Dp = 96.dp,
    val bottomBarHeight: Dp = 64.dp,
    val canvasMinHeight: Dp = 240.dp,
    val coverThumb: Dp = 56.dp,
)

@Immutable
data class MiswolfIconSize(
    val sm: Dp = 20.dp,
    val md: Dp = 22.dp,
    val lg: Dp = 24.dp,
)

@Immutable
data class MiswolfStroke(
    val hairline: Dp = 1.dp,
    val standard: Dp = 1.5.dp,
    val voiceLine: Dp = 2.5.dp,
    val voiceHalo: Dp = 4.5.dp,
    val guideBarMinWidth: Dp = 6.dp,
    val markerTriangle: Dp = 6.dp,
)

@Immutable
data class MiswolfStartup(
    val stageWidth: Dp = 156.dp,
    val stageHeight: Dp = 56.dp,
    val barWidth: Dp = 40.dp,
    val barHeight: Dp = 14.dp,
    val barHorizontalPadding: Dp = 4.dp,
    val barStepGapX: Dp = 14.dp,
    val barStepRiseY: Dp = 13.dp,
    val barTopOffset: Dp = 8.dp,
    val barBorderWidth: Dp = 2.dp,
    val playheadWidth: Dp = 2.dp,
    val playheadInsetY: Dp = 2.dp,
    val wordmarkGap: Dp = 18.dp,
)

val LocalMiswolfColors = staticCompositionLocalOf { MiswolfColors() }
val LocalMiswolfTypography = staticCompositionLocalOf { MiswolfTypography() }
val LocalMiswolfSpacing = staticCompositionLocalOf { MiswolfSpacing() }
val LocalMiswolfRadius = staticCompositionLocalOf { MiswolfRadius() }
val LocalMiswolfHeights = staticCompositionLocalOf { MiswolfHeights() }
val LocalMiswolfIconSize = staticCompositionLocalOf { MiswolfIconSize() }
val LocalMiswolfStroke = staticCompositionLocalOf { MiswolfStroke() }
val LocalMiswolfStartup = staticCompositionLocalOf { MiswolfStartup() }

object MiswolfTokens {
    val colors: MiswolfColors
        @Composable
        @ReadOnlyComposable
        get() = LocalMiswolfColors.current

    val typography: MiswolfTypography
        @Composable
        @ReadOnlyComposable
        get() = LocalMiswolfTypography.current

    val spacing: MiswolfSpacing
        @Composable
        @ReadOnlyComposable
        get() = LocalMiswolfSpacing.current

    val radius: MiswolfRadius
        @Composable
        @ReadOnlyComposable
        get() = LocalMiswolfRadius.current

    val heights: MiswolfHeights
        @Composable
        @ReadOnlyComposable
        get() = LocalMiswolfHeights.current

    val iconSize: MiswolfIconSize
        @Composable
        @ReadOnlyComposable
        get() = LocalMiswolfIconSize.current

    val stroke: MiswolfStroke
        @Composable
        @ReadOnlyComposable
        get() = LocalMiswolfStroke.current

    val startup: MiswolfStartup
        @Composable
        @ReadOnlyComposable
        get() = LocalMiswolfStartup.current
}

private fun MiswolfColors.toMaterialColorScheme() = lightColorScheme(
    primary = primary,
    onPrimary = onPrimary,
    secondary = brand,
    onSecondary = onPrimary,
    background = canvas,
    onBackground = ink,
    surface = surface,
    onSurface = ink,
    surfaceVariant = surfaceHover,
    onSurfaceVariant = inkSecondary,
    outline = border,
    outlineVariant = hairline,
    error = alert,
    onError = onPrimary,
    errorContainer = alertBg,
    onErrorContainer = alert,
)

private fun MiswolfTypography.toMaterialTypography() = Typography(
    displayLarge = metric,
    displayMedium = display,
    headlineSmall = title,
    titleLarge = lyric,
    titleMedium = heading,
    bodyLarge = body,
    bodyMedium = sub,
    labelSmall = nav,
)

@Composable
fun MiswolfTheme(
    content: @Composable () -> Unit,
) {
    val colors = MiswolfColors()
    val typography = MiswolfTypography()
    val spacing = MiswolfSpacing()
    val radius = MiswolfRadius()
    val heights = MiswolfHeights()
    val iconSize = MiswolfIconSize()
    val stroke = MiswolfStroke()
    val startup = MiswolfStartup()

    CompositionLocalProvider(
        LocalMiswolfColors provides colors,
        LocalMiswolfTypography provides typography,
        LocalMiswolfSpacing provides spacing,
        LocalMiswolfRadius provides radius,
        LocalMiswolfHeights provides heights,
        LocalMiswolfIconSize provides iconSize,
        LocalMiswolfStroke provides stroke,
        LocalMiswolfStartup provides startup,
    ) {
        MaterialTheme(
            colorScheme = colors.toMaterialColorScheme(),
            typography = typography.toMaterialTypography(),
            content = content,
        )
    }
}
