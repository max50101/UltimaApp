package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Native tokens translated from docs/design/prototype.html; no sample content or web runtime. */
internal object WorkspaceStyle {
    val canvas = Color(0xFFF7F8FB)
    val ink = Color(0xFF20212A)
    val muted = Color(0xFF656773)
    val line = Color(0xFFE5E6EC)
    val accent = Color(0xFF0068DC)
    val soft = Color(0xFFEAF2FF)
    val green = Color(0xFF23724D)
    val column = Color(0xFFF0F2F7)
    val sidebar = Color(0xFFF0F2F8)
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

@Composable
fun WorkspaceTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme =
            lightColorScheme(
                primary = WorkspaceStyle.accent,
                onPrimary = Color.White,
                primaryContainer = WorkspaceStyle.soft,
                onPrimaryContainer = Color(0xFF15478D),
                background = WorkspaceStyle.canvas,
                surface = Color.White,
                onSurface = WorkspaceStyle.ink,
                onBackground = WorkspaceStyle.ink,
                onSurfaceVariant = WorkspaceStyle.muted,
                surfaceVariant = WorkspaceStyle.column,
                surfaceContainerLowest = Color.White,
                surfaceContainerLow = Color(0xFFF8F9FC),
                surfaceContainer = WorkspaceStyle.column,
                outline = Color(0xFF838692),
                outlineVariant = WorkspaceStyle.line,
            ),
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
