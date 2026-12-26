package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class ThemeMode(val label: String) {
    LIGHT("Light"), DARK("Dark"), SYSTEM("System");

    fun dark(systemDark: Boolean) = if (this == SYSTEM) systemDark else this == DARK

    @Composable
    fun isDark() = dark(systemDark = this == SYSTEM && isSystemInDarkTheme())
}

data class Appearance(val workspace: ThemeMode = ThemeMode.LIGHT, val terminal: ThemeMode = ThemeMode.DARK)

val LocalAppearance = compositionLocalOf { Appearance() }
val LocalChangeAppearance = compositionLocalOf<((Appearance) -> Unit)?> { null }
val LocalAppearanceError = compositionLocalOf { false }

internal val darkSurface @Composable get() = MaterialTheme.colorScheme.surface.luminance() < .5f

internal object WorkspaceStyle {
    val canvas @Composable get() = MaterialTheme.colorScheme.background
    val ink @Composable get() = MaterialTheme.colorScheme.onSurface
    val muted @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
    val line @Composable get() = MaterialTheme.colorScheme.outlineVariant
    val accent @Composable get() = MaterialTheme.colorScheme.primary
    val soft @Composable get() = MaterialTheme.colorScheme.primaryContainer
    val green @Composable get() = if (darkSurface) Color(0xFF70D3A6) else Color(0xFF23724D)
    val sidebar @Composable get() = if (darkSurface) MaterialTheme.colorScheme.surfaceVariant else Color(0xFFF0F2F8)
    val typography =
        Typography(
            headlineLarge =
                TextStyle(
                    fontSize = 36.sp,
                    lineHeight = 43.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-1.2).sp,
                ),
            headlineMedium =
                TextStyle(
                    fontSize = 30.sp,
                    lineHeight = 38.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.8).sp,
                ),
            headlineSmall =
                TextStyle(
                    fontSize = 25.sp,
                    lineHeight = 32.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.5).sp,
                ),
            titleLarge =
                TextStyle(fontSize = 19.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold),
            titleMedium =
                TextStyle(fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
            titleSmall =
                TextStyle(fontSize = 13.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
            bodyLarge =
                TextStyle(fontSize = 14.sp, lineHeight = 22.sp, fontFamily = FontFamily.SansSerif),
            bodyMedium =
                TextStyle(fontSize = 13.sp, lineHeight = 20.sp, fontFamily = FontFamily.SansSerif),
            bodySmall =
                TextStyle(fontSize = 11.sp, lineHeight = 17.sp, fontFamily = FontFamily.SansSerif),
            labelLarge =
                TextStyle(fontSize = 12.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
            labelMedium =
                TextStyle(fontSize = 11.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
            labelSmall =
                TextStyle(fontSize = 10.sp, lineHeight = 15.sp, fontWeight = FontWeight.Medium),
        )
}

/**
 * The faint, wide shadow of the design (`--shadow`): surfaces lift off the canvas without the dark
 * edge of a standard elevation.
 */
internal fun Modifier.softShadow(shape: Shape, lift: Int = 8): Modifier =
    shadow(lift.dp, shape, clip = false, ambientColor = Color(0x14242532), spotColor = Color(0x1F242532))

internal val lightWorkspaceColors = lightColorScheme(
    primary = Color(0xFF0068DC),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFEAF2FF),
    onPrimaryContainer = Color(0xFF15478D),
    background = Color(0xFFF7F8FB),
    surface = Color.White,
    onSurface = Color(0xFF20212A),
    onBackground = Color(0xFF20212A),
    onSurfaceVariant = Color(0xFF656773),
    surfaceVariant = Color(0xFFF0F2F7),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF8F9FC),
    surfaceContainer = Color(0xFFF0F2F7),
    outline = Color(0xFF838692),
    outlineVariant = Color(0xFFE5E6EC),
)

private val darkWorkspaceColors = darkColorScheme(
    primary = Color(0xFF92BBFF), onPrimary = Color(0xFF10284B),
    primaryContainer = Color(0xFF294771), onPrimaryContainer = Color(0xFFE2EDFF),
    background = Color(0xFF151B25), onBackground = Color(0xFFF3F6FC),
    surface = Color(0xFF1E2634), onSurface = Color(0xFFF3F6FC),
    surfaceVariant = Color(0xFF273244), onSurfaceVariant = Color(0xFFB5C4DA),
    surfaceContainerLowest = Color(0xFF121722), surfaceContainerLow = Color(0xFF1A222F),
    surfaceContainer = Color(0xFF232D3D), surfaceContainerHigh = Color(0xFF2A3649),
    surfaceContainerHighest = Color(0xFF34425A), surfaceTint = Color(0xFF92BBFF),
    outline = Color(0xFF8496AD), outlineVariant = Color(0xFF394860),
    secondaryContainer = Color(0xFF334764), onSecondaryContainer = Color(0xFFE2EDFF),
)

@Composable
fun WorkspaceTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme =
            if (LocalAppearance.current.workspace.isDark()) darkWorkspaceColors else lightWorkspaceColors,
        typography = WorkspaceStyle.typography,
        shapes =
            Shapes(
                extraSmall = RoundedCornerShape(6.dp),
                small = RoundedCornerShape(9.dp),
                medium = RoundedCornerShape(12.dp),
                large = RoundedCornerShape(18.dp),
                extraLarge = RoundedCornerShape(20.dp),
            ),
        content = content,
    )
}

@Composable
internal fun AppButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(9.dp),
    colors: ButtonColors = ButtonDefaults.buttonColors(),
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 9.dp),
    content: @Composable RowScope.() -> Unit,
) {
    Button(
        onClick,
        modifier,
        enabled,
        shape = shape,
        colors = colors,
        contentPadding = contentPadding,
        content = content,
    )
}

@Composable
internal fun AppOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(9.dp),
    colors: ButtonColors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
    contentPadding: PaddingValues = PaddingValues(horizontal = 14.dp, vertical = 9.dp),
    content: @Composable RowScope.() -> Unit,
) {
    OutlinedButton(
        onClick,
        modifier,
        enabled,
        shape = shape,
        colors = colors,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        contentPadding = contentPadding,
        content = content,
    )
}
