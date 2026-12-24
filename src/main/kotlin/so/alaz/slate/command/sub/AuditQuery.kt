package so.alaz.slate.command.sub

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.storage.OpenOperationState

/**
 * What the text after `/slate audit` asks for, read by [parse]: a page of receipts ([AuditQuery.Listing]), one
 * receipt ([AuditQuery.Show]), or nothing, with the message that tells why ([AuditQuery.Invalid]).
 *
 * The text is an optional number of rows per page of 1 to 3 digits, then options: `--player <name or UUID>`,
 * `--crate <id>`, `--state <state>[,<state>...]`, `--since <time>`, `--until <time>` and `--page <n>`. A single word
 * that is not such a number and not an option is a receipt id, or the start of one, so a receipt id prefix made of 4
 * or more digits is read as an id. Such a word followed by more text is refused with the message that the player is
 * given with `--player`. A time is a duration before now, such as `30m`, `12h`,
 * `7d` or `1d12h`, a date such as `2026-12-01`, which `--until` includes, a local date and time such as
 * `2026-12-01T18:30` in [zone], or an instant such as `2026-12-01T18:30:00Z`.
 */
internal sealed interface AuditQuery {
    /**
     * Page [page] of the receipts [filter] matches, [pageSize] a page. [checkLimit] is how many of each kind of
     * opening, claim and key give to check by hand page 1 lists when [AuditFilter.listsEveryReceipt].
     */
    data class Listing(
        val filter: AuditFilter,
        val page: Int,
        val pageSize: Int,
        val checkLimit: Int,
    ) : AuditQuery

    /** The receipt whose id is [id] or starts with it. */
    data class Show(val id: String) : AuditQuery

    /** A query that cannot run, and the message under [key] with [placeholders] that tells the sender why. */
    data class Invalid(val key: String, val placeholders: Map<String, Any?> = emptyMap()) : AuditQuery

    companion object {
        /** Rows per page when the query names no number. */
        const val DEFAULT_PAGE_SIZE = 10

        /** How many of each kind to check by hand page 1 lists when the query names no number. */
        const val DEFAULT_CHECK_LIMIT = 20

        /** The largest number of rows per page. */
        const val MAX_PAGE_SIZE = 100

        const val PLAYER = "--player"
        const val CRATE = "--crate"
        const val STATE = "--state"
        const val SINCE = "--since"
        const val UNTIL = "--until"
        const val PAGE = "--page"

        /** The options, each with the space before its value, as the command suggests them. */
        val OPTIONS = listOf("$PLAYER ", "$CRATE ", "$STATE ", "$SINCE ", "$UNTIL ", "$PAGE ")

        /** A number of rows per page as the query may give it. */
        private val LIMIT = Regex("\\d{1,3}")

        private val DURATION = Regex("(\\d{1,9}[smhdw])+")
        private val DURATION_PART = Regex("(\\d{1,9})([smhdw])")

        /** Reads [raw], with times before now counted back from [now] and local times read in [zone]. */
        fun parse(raw: String?, now: Instant, zone: ZoneId): AuditQuery {
            val tokens = CommandFlagUtil.tokenize(raw)
            if (tokens.isEmpty()) return Listing(AuditFilter(), 1, DEFAULT_PAGE_SIZE, DEFAULT_CHECK_LIMIT)
            var index = 0
            var pageSize = DEFAULT_PAGE_SIZE
            var checkLimit = DEFAULT_CHECK_LIMIT
            val first = tokens.first()
            if (!first.startsWith("--")) {
                if (!LIMIT.matches(first)) {
                    if (tokens.size == 1) return Show(first)
                    if (first.toIntOrNull() != null) return invalidLimit(first)
                    return Invalid(MessageKeys.AUDIT_PLAYER_OPTION, mapOf("value" to first))
                }
                val number = first.toInt()
                if (number !in 1..MAX_PAGE_SIZE) return invalidLimit(first)
                pageSize = number
                checkLimit = number
                index = 1
            }
            var filter = AuditFilter()
            var page = 1
            while (index < tokens.size) {
                val option = tokens[index].lowercase(Locale.ROOT)
                if (option !in OPTIONS.map { it.trim() }) {
                    return Invalid(MessageKeys.AUDIT_INVALID_OPTION, mapOf("value" to tokens[index], "options" to optionList()))
                }
                val value = tokens.getOrNull(index + 1)?.takeUnless { it.startsWith("--") }
                    ?: return Invalid(MessageKeys.AUDIT_MISSING_VALUE, mapOf("option" to option))
                index += 2
                when (option) {
                    PLAYER -> filter = filter.copy(player = value)
                    CRATE -> filter = filter.copy(crateId = value)
                    STATE -> filter = filter.copy(states = states(value) ?: return invalidState(value))
                    SINCE -> filter = filter.copy(since = time(value, now, zone, endOfDay = false) ?: return invalidTime(value))
                    UNTIL -> filter = filter.copy(until = time(value, now, zone, endOfDay = true) ?: return invalidTime(value))
                    PAGE -> page = value.toIntOrNull()?.takeIf { it >= 1 } ?: return Invalid(MessageKeys.AUDIT_INVALID_PAGE, mapOf("value" to value))
                }
            }
            return Listing(filter, page, pageSize, checkLimit)
        }

        /** The text after `/slate audit` that asks for page [page] of [listing], with each time as an instant. */
        fun command(listing: Listing, page: Int): String {
            val parts = mutableListOf<String>()
            if (listing.pageSize != DEFAULT_PAGE_SIZE || listing.checkLimit != DEFAULT_CHECK_LIMIT) parts += listing.pageSize.toString()
            val filter = listing.filter
            filter.player?.let { parts += "$PLAYER $it" }
            filter.crateId?.let { parts += "$CRATE $it" }
            if (filter.states.isNotEmpty()) parts += "$STATE ${filter.states.joinToString(",") { it.name.lowercase(Locale.ROOT) }}"
            filter.since?.let { parts += "$SINCE $it" }
            filter.until?.let { parts += "$UNTIL $it" }
            if (page != 1) parts += "$PAGE $page"
            return parts.joinToString(" ")
        }

        private fun states(value: String): Set<OpenOperationState>? {
            val names = value.split(',').filter { it.isNotBlank() }
            if (names.isEmpty()) return null
            return names.map { name ->
                OpenOperationState.entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: return null
            }.toSet()
        }

        private fun time(value: String, now: Instant, zone: ZoneId, endOfDay: Boolean): Instant? {
            val lower = value.lowercase(Locale.ROOT)
            if (DURATION.matches(lower)) {
                val back = runCatching { duration(lower) }.getOrNull() ?: return null
                return runCatching { now.minus(back) }.getOrNull()
            }
            return runCatching { Instant.parse(value) }.getOrNull()
                ?: runCatching { LocalDateTime.parse(value).atZone(zone).toInstant() }.getOrNull()
                ?: runCatching {
                    val day = LocalDate.parse(value)
                    (if (endOfDay) day.plusDays(1) else day).atStartOfDay(zone).toInstant()
                }.getOrNull()
        }

        private fun duration(text: String): Duration =
            DURATION_PART.findAll(text).fold(Duration.ZERO) { total, part ->
                val amount = part.groupValues[1].toLong()
                total + when (part.groupValues[2]) {
                    "s" -> Duration.ofSeconds(amount)
                    "m" -> Duration.ofMinutes(amount)
                    "h" -> Duration.ofHours(amount)
                    "d" -> Duration.ofDays(amount)
                    else -> Duration.ofDays(amount * 7)
                }
            }

        private fun invalidState(value: String) = Invalid(
            MessageKeys.AUDIT_INVALID_STATE,
            mapOf("value" to value, "states" to OpenOperationState.entries.joinToString(", ") { it.name.lowercase(Locale.ROOT) }),
        )

        private fun invalidLimit(value: String) = Invalid(MessageKeys.AUDIT_INVALID_LIMIT, mapOf("value" to value, "max" to MAX_PAGE_SIZE))

        private fun invalidTime(value: String) = Invalid(MessageKeys.AUDIT_INVALID_TIME, mapOf("value" to value))

        private fun optionList(): String = OPTIONS.joinToString(", ") { it.trim() }
    }
}

/**
 * The receipts a [AuditQuery.Listing] lists: of the player [player], a name or a UUID, of the crate [crateId], in one
 * of [states] when it is not empty, opened at or after [since] and before [until]. A null field filters nothing.
 */
internal data class AuditFilter(
    val player: String? = null,
    val crateId: String? = null,
    val states: Set<OpenOperationState> = emptySet(),
    val since: Instant? = null,
    val until: Instant? = null,
) {
    /**
     * Whether the filter names no player, crate, state or start time. An end time alone only holds the list to the
     * receipts opened before it, as the page links do.
     */
    val listsEveryReceipt: Boolean
        get() = player == null && crateId == null && states.isEmpty() && since == null

    /** Whether the listing also lists key gives: the filter names a player and no state, which a key give does not have. */
    val listsKeyGives: Boolean
        get() = player != null && states.isEmpty()
}
