package so.alaz.slate.player

import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger
import kotlinx.coroutines.test.runTest
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerJoinEvent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.ErrorReports

class PendingClaimOfferTest {
    private val playerId = UUID.randomUUID()
    private val player = mockk<Player>(relaxed = true)
    private val offers = CopyOnWriteArrayList<Pair<Player, Int>>()
    private val reported = CopyOnWriteArrayList<Throwable>()

    @BeforeEach
    fun setUp() {
        every { player.uniqueId } returns playerId
        every { player.name } returns "Alex"
        every { player.hasPermission(SlatePermissions.PLAYER_CLAIM) } returns true
        val reports = ErrorReports()
        reports.install({ _, error -> reported += error }, { _, error -> reported += error })
        LogUtil.init(Logger.getAnonymousLogger().apply { useParentHandlers = false }, reports)
    }

    @AfterEach
    fun tearDown() {
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports().apply { clear() })
    }

    @Test
    fun `a joining player with pending prizes is offered to claim them`() = runTest {
        PendingClaimOffer(this, { if (it == playerId) 3 else 0 }) { joined, count -> offers += joined to count }
            .onJoin(join())
        testScheduler.advanceUntilIdle()

        assertEquals(listOf(player to 3), offers.toList())
    }

    @Test
    fun `a joining player without pending prizes is offered nothing`() = runTest {
        PendingClaimOffer(this, { 0 }) { joined, count -> offers += joined to count }.onJoin(join())
        testScheduler.advanceUntilIdle()

        assertEquals(emptyList<Pair<Player, Int>>(), offers.toList())
    }

    @Test
    fun `a joining player who may not claim is offered nothing and storage is not read`() = runTest {
        every { player.hasPermission(SlatePermissions.PLAYER_CLAIM) } returns false
        var reads = 0
        PendingClaimOffer(this, { reads++; 3 }) { joined, count -> offers += joined to count }.onJoin(join())
        testScheduler.advanceUntilIdle()

        assertEquals(0, reads)
        assertEquals(emptyList<Pair<Player, Int>>(), offers.toList())
    }

    @Test
    fun `a count that fails is logged and offers nothing`() = runTest {
        PendingClaimOffer(this, { throw IllegalStateException("database gone") }) { joined, count -> offers += joined to count }
            .onJoin(join())
        testScheduler.advanceUntilIdle()

        assertEquals(emptyList<Pair<Player, Int>>(), offers.toList())
        assertEquals(listOf("database gone"), reported.map { it.message })
    }

    private fun join(): PlayerJoinEvent {
        val event = mockk<PlayerJoinEvent>()
        every { event.player } returns player
        return event
    }
}
