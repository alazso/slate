package so.alaz.slate.command.sub

import java.time.Instant
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.storage.OpenOperationState

class AuditQueryTest {
    private val now = Instant.parse("2026-12-20T12:00:00Z")

    private fun parse(raw: String?) = AuditQuery.parse(raw, now, ZoneOffset.UTC)

    @Test
    fun `no query lists the first page of every receipt`() {
        val expected = AuditQuery.Listing(AuditFilter(), 1, AuditQuery.DEFAULT_PAGE_SIZE, AuditQuery.DEFAULT_CHECK_LIMIT)
        assertEquals(expected, parse(null))
        assertEquals(expected, parse("   "))
    }

    @Test
    fun `a number sets the rows per page and the checks listed`() {
        assertEquals(AuditQuery.Listing(AuditFilter(), 1, 50, 50), parse("50"))
        assertEquals(MessageKeys.AUDIT_INVALID_LIMIT, (parse("0") as AuditQuery.Invalid).key)
        assertEquals(MessageKeys.AUDIT_INVALID_LIMIT, (parse("101") as AuditQuery.Invalid).key)
        assertEquals(MessageKeys.AUDIT_INVALID_LIMIT, (parse("1000 --player Steve") as AuditQuery.Invalid).key)
    }

    @Test
    fun `a single word is a receipt id`() {
        assertEquals(AuditQuery.Show("3f2a9c1e"), parse("3f2a9c1e"))
        assertEquals(AuditQuery.Show("12345678"), parse("12345678"))
        assertEquals(AuditQuery.Show("00000042"), parse("00000042"))
        assertEquals(MessageKeys.AUDIT_PLAYER_OPTION, (parse("3f2a9c1e extra") as AuditQuery.Invalid).key)
    }

    @Test
    fun `a word before the options is refused with the message that the player is given with --player`() {
        assertEquals(
            AuditQuery.Invalid(MessageKeys.AUDIT_PLAYER_OPTION, mapOf("value" to "Steve")),
            parse("Steve --crate rare"),
        )
    }

    @Test
    fun `options filter by player, crate, state and time and pick the page`() {
        val query = parse("--player Steve --crate rare --state delivered,UNKNOWN --since 7d --until 2026-12-19 --page 3")

        assertEquals(
            AuditQuery.Listing(
                AuditFilter(
                    player = "Steve",
                    crateId = "rare",
                    states = setOf(OpenOperationState.DELIVERED, OpenOperationState.UNKNOWN),
                    since = Instant.parse("2026-12-13T12:00:00Z"),
                    until = Instant.parse("2026-12-20T00:00:00Z"),
                ),
                3,
                AuditQuery.DEFAULT_PAGE_SIZE,
                AuditQuery.DEFAULT_CHECK_LIMIT,
            ),
            query,
        )
    }

    @Test
    fun `times are durations before now, dates, local date times or instants`() {
        fun since(value: String) = ((parse("--since $value") as AuditQuery.Listing).filter.since)

        assertEquals(Instant.parse("2026-12-19T00:00:00Z"), since("1d12h"))
        assertEquals(Instant.parse("2026-12-20T11:30:00Z"), since("30m"))
        assertEquals(Instant.parse("2026-12-06T12:00:00Z"), since("2w"))
        assertEquals(Instant.parse("2026-12-01T00:00:00Z"), since("2026-12-01"))
        assertEquals(Instant.parse("2026-12-01T18:30:00Z"), since("2026-12-01T18:30"))
        assertEquals(Instant.parse("2026-12-01T18:30:00.5Z"), since("2026-12-01T18:30:00.5Z"))
        assertEquals(MessageKeys.AUDIT_INVALID_TIME, (parse("--since yesterday") as AuditQuery.Invalid).key)
    }

    @Test
    fun `a bad option, state, page or missing value is refused`() {
        assertEquals(MessageKeys.AUDIT_INVALID_OPTION, (parse("--who Steve") as AuditQuery.Invalid).key)
        assertEquals(MessageKeys.AUDIT_INVALID_STATE, (parse("--state lost") as AuditQuery.Invalid).key)
        assertEquals(MessageKeys.AUDIT_INVALID_PAGE, (parse("--page 0") as AuditQuery.Invalid).key)
        assertEquals(MessageKeys.AUDIT_MISSING_VALUE, (parse("--player") as AuditQuery.Invalid).key)
        assertEquals(MessageKeys.AUDIT_MISSING_VALUE, (parse("--player --crate rare") as AuditQuery.Invalid).key)
    }

    @Test
    fun `the command of a page asks for the same receipts`() {
        val listing = parse("20 --player Steve --state delivered --since 2026-12-01T00:00:00Z") as AuditQuery.Listing
        val command = AuditQuery.command(listing, 2)

        assertEquals("20 --player Steve --state delivered --since 2026-12-01T00:00:00Z --page 2", command)
        assertEquals(listing.copy(page = 2), parse(command))
        assertEquals("", AuditQuery.command(parse(null) as AuditQuery.Listing, 1))
    }
}
