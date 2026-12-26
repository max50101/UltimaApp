package app.ultima.desktop

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal sealed interface AnswerBlock {
    data class Paragraph(val text: String) : AnswerBlock
    data class Checklist(val entries: List<Task>) : AnswerBlock {
        data class Task(val text: String, val checked: Boolean, val indent: Int)
    }
    data class Table(val rows: List<List<String>>, val alignment: List<TextAlign>) : AnswerBlock
}

private val taskMarker = Regex("""^([ \t]*)[-*+][ \t]+\[([ xX])][ \t]+(\S.*)$""")
private val separator = Regex(":?-+:?")

// The caller has already isolated fenced code. Escaped pipes and inline code belong to the cell.
private fun cells(raw: String): List<String>? {
    val line = raw.trim()
    if ('|' !in line) return null
    val values = mutableListOf<String>()
    val cell = StringBuilder()
    var i = 0
    var ended = false
    var pipe = false
    while (i < line.length) {
        val ch = line[i++]
        ended = false
        when {
            ch == '\\' && line.getOrNull(i) == '|' -> cell.append(line[i++])
            ch == '\\' && line.getOrNull(i) == '\\' -> cell.append(line[i++])
            ch == '`' -> {
                val end = line.indexOf('`', i)
                if (end < 0) cell.append(ch) else {
                    cell.append(line, i - 1, end + 1)
                    i = end + 1
                }
            }
            ch == '|' -> {
                pipe = true
                if (i != 1) values.add(cell.toString().trim())
                cell.clear()
                ended = true
            }
            else -> cell.append(ch)
        }
    }
    if (!ended) values.add(cell.toString().trim())
    return values.takeIf { pipe && it.isNotEmpty() }
}

internal fun answerBlocks(source: String): List<AnswerBlock> {
    if ('|' !in source && '[' !in source) return listOf(AnswerBlock.Paragraph(source))
    val lines = source.lines()
    val blocks = mutableListOf<AnswerBlock>()
    var remainingCells = 2048
    var start = 0
    var remainingTasks = 512
    fun paragraph(end: Int) {
        var from = start
        fun prose(until: Int) {
            if (from < until) blocks.add(AnswerBlock.Paragraph(lines.subList(from, until).joinToString("\n")))
        }
        var tasks = mutableListOf<AnswerBlock.Checklist.Task>()
        for (cursor in start until end) {
            if (remainingTasks == 0) break
            val match = taskMarker.matchEntire(lines[cursor])
            if (match == null) {
                if (tasks.isNotEmpty()) {
                    blocks.add(AnswerBlock.Checklist(tasks))
                    tasks = mutableListOf()
                }
                continue
            }
            if (tasks.isEmpty()) prose(cursor)
            val (indent, mark, text) = match.destructured
            tasks.add(AnswerBlock.Checklist.Task(text, mark != " ", indent.replace("\t", "    ").length))
            remainingTasks--
            from = cursor + 1
        }
        if (tasks.isNotEmpty()) blocks.add(AnswerBlock.Checklist(tasks))
        prose(end)
    }
    var i = 0
    while (i + 1 < lines.size) {
        val rule = lines[i + 1]
        if ('-' !in rule || '|' !in rule) { i++; continue }
        val markers = cells(rule)
        val header = cells(lines[i])
        if (markers == null || header == null || header.size != markers.size || header.size > 32 ||
            markers.any { !separator.matches(it) }) {
            i++
            continue
        }
        val rows = mutableListOf(header)
        var end = i + 2
        while (end < lines.size) {
            val row = cells(lines[end]) ?: break
            // Preserve a partial streamed row or malformed input verbatim until it is complete.
            if (row.size != header.size) break
            rows.add(row)
            end++
        }
        // Bound the Compose node count even for very large generated documents.
        if (rows.size * header.size <= remainingCells) {
            remainingCells -= rows.size * header.size
            paragraph(i)
            val alignment = markers.mapIndexed { column, marker ->
                when {
                    marker.startsWith(':') && marker.endsWith(':') -> TextAlign.Center
                    marker.endsWith(':') -> TextAlign.End
                    marker.startsWith(':') -> TextAlign.Start
                    column > 0 && rows.size > 1 && rows.subList(1, rows.size).all { it[column].length <= 3 } -> TextAlign.Center
                    else -> TextAlign.Start
                }
            }
            blocks.add(AnswerBlock.Table(rows, alignment))
            start = end
        }
        i = end
    }
    paragraph(lines.size)
    return blocks
}

@Composable
internal fun ChatTable(table: AnswerBlock.Table, link: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    val scroll = rememberScrollState()
    val weights = remember(table) {
        table.alignment.indices.map { c -> table.rows.maxOf { it[c].length }.coerceIn(8, 40) }
    }
    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val minimum = 96.dp * scale
        val width = maxOf(maxWidth, minimum * weights.size)
        val overflow = width > maxWidth
        val extra = width - minimum * weights.size
        val total = weights.sum()
        Column(Modifier.fillMaxWidth().clip(shape).border(1.dp, colors.outlineVariant, shape)) {
            Box(Modifier.fillMaxWidth().horizontalScroll(scroll)) {
                Column(Modifier.width(width).semantics {
                    collectionInfo = CollectionInfo(table.rows.size, weights.size)
                }) {
                    table.rows.forEachIndexed { index, row ->
                        if (index > 0) HorizontalDivider(color = colors.outlineVariant)
                        Row(Modifier.fillMaxWidth().background(if (index == 0) colors.surfaceVariant else Color.Transparent),
                            verticalAlignment = Alignment.CenterVertically) {
                            row.forEachIndexed { c, value ->
                                val cell = remember(value, colors.surfaceVariant) { chatText(value, colors.surfaceVariant, link) }
                                val sizing = if (c == row.lastIndex) Modifier.weight(1f)
                                    else Modifier.width(minimum + extra * (weights[c].toFloat() / total))
                                Text(cell, sizing.semantics {
                                    collectionItemInfo = CollectionItemInfo(index, 1, c, 1)
                                    if (index == 0) heading()
                                }.padding(horizontal = 13.dp, vertical = 9.dp),
                                    fontSize = 14.sp, lineHeight = 21.sp, textAlign = table.alignment[c],
                                    fontWeight = if (index == 0) FontWeight.SemiBold else FontWeight.Normal)
                            }
                        }
                    }
                }
            }
            if (overflow) HorizontalScrollbar(rememberScrollbarAdapter(scroll),
                Modifier.fillMaxWidth().padding(4.dp).semantics { contentDescription = "Scroll table" })
        }
    }
}
