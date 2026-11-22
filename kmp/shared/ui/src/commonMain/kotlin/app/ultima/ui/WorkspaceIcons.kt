package app.ultima.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import app.ultima.presentation.WorkspaceDestination

/** Small code-native stroke icons; adjacent text supplies accessible names. */
@Composable
internal fun WorkspaceIcon(
    destination: WorkspaceDestination,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier.size(19.dp).clearAndSetSemantics {}) {
        scale(size.width / 24f, size.height / 24f, pivot = Offset.Zero) {
            val stroke = Stroke(width = 1.7f, cap = StrokeCap.Round)
            fun line(x: Float, y: Float, x2: Float, y2: Float) {
                drawLine(color, Offset(x, y), Offset(x2, y2), 1.7f, cap = StrokeCap.Round)
            }
            fun box(x: Float, y: Float, w: Float, h: Float) {
                drawRoundRect(color, Offset(x, y), Size(w, h), CornerRadius(2f), style = stroke)
            }
            when (destination) {
                WorkspaceDestination.TODAY -> {
                    drawPath(
                        Path().apply {
                            moveTo(3f, 11f)
                            lineTo(12f, 3f)
                            lineTo(21f, 11f)
                            moveTo(5f, 10f)
                            lineTo(5f, 21f)
                            lineTo(19f, 21f)
                            lineTo(19f, 10f)
                        },
                        color,
                        style = stroke,
                    )
                    box(10f, 14f, 4f, 7f)
                }
                WorkspaceDestination.TASKS -> {
                    box(3f, 4f, 7f, 16f)
                    box(14f, 4f, 7f, 11f)
                }
                WorkspaceDestination.TIME -> {
                    drawCircle(color, 9f, Offset(12f, 12f), style = stroke)
                    line(12f, 6f, 12f, 12f)
                    line(12f, 12f, 16f, 14f)
                }
                WorkspaceDestination.REMINDERS -> {
                    drawPath(
                        Path().apply {
                            moveTo(5f, 17f)
                            lineTo(7f, 14f)
                            lineTo(7f, 9f)
                            cubicTo(7f, 2f, 17f, 2f, 17f, 9f)
                            lineTo(17f, 14f)
                            lineTo(19f, 17f)
                            close()
                        },
                        color,
                        style = stroke,
                    )
                    line(10f, 21f, 14f, 21f)
                }
                WorkspaceDestination.FOCUS -> {
                    drawPath(
                        Path().apply {
                            moveTo(12f, 2f)
                            lineTo(21f, 6f)
                            lineTo(20f, 14f)
                            quadraticTo(18f, 20f, 12f, 23f)
                            quadraticTo(6f, 20f, 4f, 14f)
                            lineTo(3f, 6f)
                            close()
                        },
                        color,
                        style = stroke,
                    )
                    line(8f, 12f, 11f, 15f)
                    line(11f, 15f, 17f, 9f)
                }
                WorkspaceDestination.INBOX -> {
                    box(3f, 4f, 18f, 16f)
                    line(3f, 13f, 8f, 13f)
                    line(8f, 13f, 10f, 16f)
                    line(10f, 16f, 14f, 16f)
                    line(14f, 16f, 16f, 13f)
                    line(16f, 13f, 21f, 13f)
                }
                WorkspaceDestination.TERMINALS -> {
                    box(3f, 4f, 18f, 16f)
                    line(7f, 9f, 10f, 12f)
                    line(10f, 12f, 7f, 15f)
                    line(12f, 15f, 16f, 15f)
                }
                WorkspaceDestination.SERVER -> {
                    box(2f, 3f, 14f, 12f)
                    box(16f, 9f, 6f, 12f)
                    line(8f, 15f, 8f, 20f)
                    line(5f, 20f, 12f, 20f)
                }
                WorkspaceDestination.SETTINGS -> {
                    drawCircle(color, 6f, Offset(12f, 12f), style = stroke)
                    drawCircle(color, 2f, Offset(12f, 12f), style = stroke)
                    for (i in 0..7) {
                        val a = i * kotlin.math.PI / 4
                        line(
                            (12 + 8 * kotlin.math.cos(a)).toFloat(),
                            (12 + 8 * kotlin.math.sin(a)).toFloat(),
                            (12 + 11 * kotlin.math.cos(a)).toFloat(),
                            (12 + 11 * kotlin.math.sin(a)).toFloat(),
                        )
                    }
                }
            }
        }
    }
}
