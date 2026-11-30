package app.ultima.platform.desktop

/** Longest piece of text handed to one `input text` command. */
private const val ADB_TEXT_PIECE = 200

/**
 * Turns text from a viewer into arguments for the emulator's `input text` command (ADR-039). Each
 * returned string is one complete shell word in single quotes, to be written after `input text `
 * on a line of the emulator's shell. This is the only place where data from another device meets
 * a shell, so the rule is narrow:
 * - only printable ASCII is kept, which is all `input text` can type; everything else, line
 *   breaks and control characters included, is dropped;
 * - inside single quotes the shell reads every character as itself; a single quote in the text
 *   closes the quotes, adds an escaped quote and opens them again;
 * - `input text` reads "%s" as a space, so a percent sign is never followed by "s" in one piece:
 *   the text is split there and typed by two commands.
 *
 * Returns no piece when nothing of the text can be typed.
 */
internal fun adbTextArguments(text: String): List<String> {
    val pieces = mutableListOf<String>()
    val piece = StringBuilder()
    fun flush() {
        if (piece.isNotEmpty()) pieces += "'" + piece.toString().replace("'", "'\\''") + "'"
        piece.clear()
    }
    for (char in text) {
        if (char !in ' '..'~') continue
        if (piece.length >= ADB_TEXT_PIECE || (char == 's' && piece.endsWith('%'))) flush()
        piece.append(char)
    }
    flush()
    return pieces
}
