package ai.duq.node

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object DuqColors {
    val Bg = Color(0xFF09090B)
    val Surface = Color(0xFF121215)
    val Elevated = Color(0xFF1A1A1F)
    val Border = Color(0x14FFFFFF)
    val BorderStrong = Color(0x24FFFFFF)
    val Yellow = Color(0xFFFACC15)
    val YellowSoft = Color(0x1FFACC15)
    val OnYellow = Color(0xFF09090B)
    val Text = Color(0xFFF4F4F5)
    val Muted = Color(0xFF8E8E98)
    val Ok = Color(0xFF34D399)
    val OkSoft = Color(0x2434D399)
    val Danger = Color(0xFFF87171)
    val DangerSoft = Color(0x24F87171)
}

private val DarkScheme = darkColorScheme(
    primary = DuqColors.Yellow,
    onPrimary = DuqColors.OnYellow,
    background = DuqColors.Bg,
    onBackground = DuqColors.Text,
    surface = DuqColors.Surface,
    onSurface = DuqColors.Text,
    surfaceVariant = DuqColors.Elevated,
    onSurfaceVariant = DuqColors.Muted,
    error = DuqColors.Danger,
)

@Composable
fun DuqTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = DarkScheme, content = content)
}
