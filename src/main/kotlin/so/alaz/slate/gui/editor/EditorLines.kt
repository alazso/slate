package so.alaz.slate.gui.editor

/** Reads and writes several lines, such as a key's lore or a display's lines, as one answer of an editor ask. */
internal object EditorLines {
    /** What separates two lines in an answer. */
    const val SEPARATOR = "|"

    /**
     * The lines of [raw]: each part between two [SEPARATOR]s, without surrounding whitespace, is one line, and an empty
     * part between two lines is a blank line. Empty parts before the first line and after the last are dropped, so a
     * blank answer gives no line.
     */
    fun parse(raw: String): List<String> {
        val parts = raw.split(SEPARATOR).map(String::trim)
        val first = parts.indexOfFirst(String::isNotEmpty)
        if (first < 0) return emptyList()
        val last = parts.indexOfLast(String::isNotEmpty)
        return parts.subList(first, last + 1).toList()
    }

    /**
     * [lines] written as one answer that [parse] reads back to the same lines, or null when no answer does: a line
     * holds [SEPARATOR] or starts or ends with whitespace, or the first or last line is blank.
     */
    fun join(lines: List<String>): String? =
        lines.joinToString(" $SEPARATOR ").takeIf { parse(it) == lines }
}
