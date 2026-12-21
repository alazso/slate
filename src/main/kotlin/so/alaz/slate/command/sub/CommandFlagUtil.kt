package so.alaz.slate.command.sub

object CommandFlagUtil {
    fun tokenize(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
    }

    fun hasFlag(tokens: List<String>, flag: String): Boolean = tokens.any { it.equals(flag, ignoreCase = true) }

    fun extractReason(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val idx = raw.indexOf(REASON)
        if (idx < 0) return null
        val start = idx + REASON.length
        if (start >= raw.length) return null
        return raw.substring(start).trim().trim('"').takeIf { it.isNotBlank() }
    }

    /**
     * The word after [flag], matched ignoring case, in the flags of [raw] before `--reason`, whose text runs to the end.
     * Returns null when [flag] is absent, and an empty string when no word follows it or the next word is a flag.
     */
    fun extractValue(raw: String?, flag: String): String? {
        val flags = raw?.let { text -> text.indexOf(REASON).takeIf { it >= 0 }?.let { text.substring(0, it) } ?: text }
        val tokens = tokenize(flags)
        val index = tokens.indexOfFirst { it.equals(flag, ignoreCase = true) }
        if (index < 0) return null
        return tokens.getOrNull(index + 1)?.takeUnless { it.startsWith("--") } ?: ""
    }

    private const val REASON = "--reason"
}
