package app.ultima.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Content styling shared by utility screens; the task board and application chrome keep their
 * theme.
 */
@Composable
internal fun ScreenSurface(content: @Composable () -> Unit) {
    WorkspaceTheme {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { content() }
    }
}

/** The page head of the design: a small line above the title and, when given, actions on the right. */
@Composable
internal fun ScreenHeading(
    title: String,
    subtitle: String,
    eyebrow: String = "YOUR WORKSPACE",
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                eyebrow,
                style = MaterialTheme.typography.labelSmall,
                color = WorkspaceStyle.muted,
            )
            Text(
                title,
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (actions != null) actions()
    }
}

@Composable
internal fun ScreenSection(
    title: String? = null,
    action: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        Modifier.fillMaxWidth().softShadow(MaterialTheme.shapes.large),
        color = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (title != null)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        title,
                        modifier = Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (action != null) action()
                }
            content()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ScreenMetrics(values: List<Pair<String, String>>) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        values.forEach { (label, value) ->
            Surface(
                Modifier.weight(1f).widthIn(min = 180.dp).softShadow(MaterialTheme.shapes.medium),
                color = MaterialTheme.colorScheme.surface,
                shape = MaterialTheme.shapes.medium,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        value,
                        style = MaterialTheme.typography.headlineLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ScreenFormColumns(first: @Composable () -> Unit, second: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 620.dp) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Box(Modifier.weight(1f)) { first() }
                Box(Modifier.weight(1f)) { second() }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                first()
                second()
            }
        }
    }
}

@Composable
internal fun ScreenDashboardColumns(first: @Composable () -> Unit, second: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 840.dp)
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                Column(Modifier.weight(1.65f), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    first()
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    second()
                }
            }
        else
            Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
                first()
                second()
            }
    }
}

/** Explanatory text under a control or a heading: quieter than the content it explains. */
@Composable
internal fun ScreenNote(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium, color = WorkspaceStyle.muted)
}

/** The amber box of the design (`.callout`): a limit the user should know before relying on it. */
@Composable
internal fun ScreenCallout(text: String) {
    Surface(
        Modifier.fillMaxWidth(),
        color = if (darkSurface) Color(0xFF382F20) else Color(0xFFFFF9EC),
        shape = RoundedCornerShape(9.dp),
        border = BorderStroke(1.dp, if (darkSurface) Color(0xFF66512D) else Color(0xFFEBD8AB)),
    ) {
        Text(
            text,
            Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            style = MaterialTheme.typography.labelLarge,
            color = if (darkSurface) Color(0xFFFFDA98) else Color(0xFF795B21),
        )
    }
}

/** The small rounded label of the design (`.badge`): a state in one or two words. */
@Composable
internal fun ScreenBadge(text: String, tone: BadgeTone = BadgeTone.GRAY) {
    val ink = if (darkSurface) when (tone) {
        BadgeTone.GRAY -> WorkspaceStyle.muted
        BadgeTone.GREEN -> WorkspaceStyle.green
        BadgeTone.BLUE -> WorkspaceStyle.accent
        BadgeTone.AMBER -> Color(0xFFFFCE8D)
    } else tone.text
    Surface(color = if (darkSurface) ink.copy(alpha = .12f) else tone.background, shape = RoundedCornerShape(6.dp)) {
        Text(
            text,
            Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall,
            color = ink,
            maxLines = 1,
        )
    }
}

internal enum class BadgeTone(val text: Color, val background: Color) {
    BLUE(Color(0xFF315E9E), Color(0xFFEAF2FF)),
    GREEN(Color(0xFF23724D), Color(0xFFEAF6EF)),
    AMBER(Color(0xFF835C19), Color(0xFFFBF1DC)),
    GRAY(Color(0xFF656773), Color(0xFFF0F0F5)),
}
