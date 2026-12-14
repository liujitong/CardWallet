package xyz.mlxkj.cradwallet.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColorScheme = darkColorScheme(
    primary = IndigoPrimaryDark,
    onPrimary = Color(0xFF14206B),
    primaryContainer = Color(0xFF2D3B99),
    onPrimaryContainer = Color(0xFFE0E3FF),
    secondary = BlueSecondaryDark,
    onSecondary = Color(0xFF243148),
    secondaryContainer = Color(0xFF39455D),
    onSecondaryContainer = Color(0xFFD7E3FF),
    tertiary = CyanTertiaryDark,
    onTertiary = Color(0xFF00363B),
    tertiaryContainer = Color(0xFF004F56),
    onTertiaryContainer = Color(0xFF92F1FC),
    surface = AppDarkSurface,
    onSurface = Color(0xFFE5E7F0),
    surfaceVariant = AppDarkSurfaceVariant,
    onSurfaceVariant = Color(0xFFC7C9D5),
    background = AppDarkBackground,
    onBackground = Color(0xFFE5E7F0),
    outline = Color(0xFF9093A2),
    outlineVariant = Color(0xFF424653)
)

private val LightColorScheme = lightColorScheme(
    primary = IndigoPrimary,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE0E3FF),
    onPrimaryContainer = Color(0xFF101B67),
    secondary = BlueSecondary,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD9E3FF),
    onSecondaryContainer = Color(0xFF101C31),
    tertiary = CyanTertiary,
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFF9CF0FA),
    onTertiaryContainer = Color(0xFF001F23),
    surface = AppLightSurface,
    onSurface = Color(0xFF191B23),
    surfaceVariant = AppLightSurfaceVariant,
    onSurfaceVariant = Color(0xFF454651),
    background = AppLightBackground,
    onBackground = Color(0xFF191B23),
    outline = Color(0xFF757681),
    outlineVariant = Color(0xFFC5C6D0)
)

/**
 * 固定品牌色板，**刻意不跟随系统取色**（M3 的 dynamic color）。
 *
 * 跟随系统取色会让「负债 = 红 / 资产 = 绿」这类语义色与卡片渐变的对比度一起失控：
 * 用户换一张壁纸，卡片上的掩码卡号就可能从清晰变成看不清。主题只区分浅色/深色。
 */
@Composable
fun CradWalletTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        content = content
    )
}
