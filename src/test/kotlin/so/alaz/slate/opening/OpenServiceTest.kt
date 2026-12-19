package so.alaz.slate.opening

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.bukkit.Material
import org.bukkit.entity.Player
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.CrateType
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.Prize
import so.alaz.slate.key.KeyService
import so.alaz.slate.key.KeyType
import so.alaz.taffy.platform.EntityUnavailableException

class OpenServiceTest {
    @Test
    fun `a second open of a player and a crate while one runs is rejected without running`() = runTest {
        val crateManager = mockk<CrateManager>()
        val openingPipeline = mockk<OpeningPipeline>()
        val service = OpenService(crateManager, mockk<KeyService>(), openingPipeline)
        val player = mockk<Player>(relaxed = true)
        val crate = testCrate()
        val playerId = UUID.randomUUID()
        val release = CompletableDeferred<Unit>()
        val executed = AtomicInteger(0)

        io.mockk.every { player.uniqueId } returns playerId
        io.mockk.every { crateManager.byId(crate.id) } returns crate
        coEvery { openingPipeline.isCooldownActive(playerId, crate, any()) } returns false
        coEvery { openingPipeline.setCooldownNow(playerId, crate) } returns Unit
        coEvery { openingPipeline.execute(player, crate, any(), any(), any(), any()) } coAnswers {
            executed.incrementAndGet()
            release.await()
            OpeningResult.Success("p1")
        }

        val first = async { service.openFromInteraction(player, crate, null) }
        testScheduler.runCurrent()

        assertEquals(
            OpeningResult.Failure(FailureReason.ALREADY_OPENING),
            service.openFromInteraction(player, crate, null),
        )
        val command = service.openById(player, crate.id, 3) as OpenBatchResult.Executed
        assertEquals(0, command.opened)
        assertEquals(3, command.attempted)
        assertEquals(OpeningResult.Failure(FailureReason.ALREADY_OPENING), command.failure)
        assertEquals(1, executed.get())
        coVerify(exactly = 0) { openingPipeline.isCooldownActive(any(), any(), any()) }

        release.complete(Unit)
        assertEquals(OpeningResult.Success("p1"), first.await())
        assertEquals(OpeningResult.Success("p1"), service.openFromInteraction(player, crate, null))
        assertEquals(2, executed.get())
    }

    @Test
    fun `opens of other players or other crates run beside a running one`() = runTest {
        val openingPipeline = mockk<OpeningPipeline>()
        val service = OpenService(mockk<CrateManager>(), mockk<KeyService>(), openingPipeline)
        val crate = testCrate()
        val otherCrate = testCrate().copy(id = "other")
        val player = mockk<Player>(relaxed = true)
        val otherPlayer = mockk<Player>(relaxed = true)
        val release = CompletableDeferred<Unit>()
        val inFlight = AtomicInteger(0)

        io.mockk.every { player.uniqueId } returns UUID.randomUUID()
        io.mockk.every { otherPlayer.uniqueId } returns UUID.randomUUID()
        coEvery { openingPipeline.execute(any(), any(), any(), any(), any(), any()) } coAnswers {
            inFlight.incrementAndGet()
            release.await()
            OpeningResult.Success("p1")
        }

        val opens = listOf(
            async { service.openFromInteraction(player, crate, null) },
            async { service.openFromInteraction(player, otherCrate, null) },
            async { service.openFromInteraction(otherPlayer, crate, null) },
        )
        testScheduler.runCurrent()
        assertEquals(3, inFlight.get())

        release.complete(Unit)
        assertTrue(opens.awaitAll().all { it == OpeningResult.Success("p1") })
    }

    @Test
    fun `openById uses a fresh request id batch for each command invocation`() = runTest {
        val crateManager = mockk<CrateManager>()
        val keyService = mockk<KeyService>()
        val openingPipeline = mockk<OpeningPipeline>()
        val service = OpenService(crateManager, keyService, openingPipeline)
        val player = mockk<Player>(relaxed = true)
        val crate = testCrate()
        val requestIds = mutableListOf<String>()
        val playerId = UUID.randomUUID()

        io.mockk.every { player.uniqueId } returns playerId
        io.mockk.every { crateManager.byId(crate.id) } returns crate
        coEvery { openingPipeline.isCooldownActive(playerId, crate, any()) } returns false
        coEvery { openingPipeline.setCooldownNow(playerId, crate) } returns Unit
        coEvery { openingPipeline.execute(player, crate, any(), any(), any(), any()) } coAnswers {
            requestIds += arg<String>(3)
            OpeningResult.Success("p1")
        }

        service.openById(player, crate.id, 2)
        service.openById(player, crate.id, 2)

        assertEquals(4, requestIds.size)
        assertEquals(4, requestIds.toSet().size)
        assertNotEquals(commandBatchId(requestIds[0]), commandBatchId(requestIds[2]))
        coVerify(exactly = 2) { openingPipeline.setCooldownNow(playerId, crate) }
    }

    @Test
    fun `openById checks cooldown once and skips per-attempt cooldown writes`() = runTest {
        val crateManager = mockk<CrateManager>()
        val keyService = mockk<KeyService>()
        val openingPipeline = mockk<OpeningPipeline>()
        val service = OpenService(crateManager, keyService, openingPipeline)
        val player = mockk<Player>(relaxed = true)
        val crate = testCrate()
        val playerId = UUID.randomUUID()

        io.mockk.every { player.uniqueId } returns playerId
        io.mockk.every { crateManager.byId(crate.id) } returns crate
        coEvery { openingPipeline.isCooldownActive(playerId, crate, any()) } returns false
        coEvery { openingPipeline.setCooldownNow(playerId, crate) } returns Unit
        coEvery { openingPipeline.execute(player, crate, KeyType.Virtual, any(), false, false) } returns OpeningResult.Success("p1")

        val result = service.openById(player, crate.id, 2)

        assertTrue(result is OpenBatchResult.Executed && result.opened == 2)
        coVerify(exactly = 1) { openingPipeline.isCooldownActive(playerId, crate, any()) }
        coVerify(exactly = 2) { openingPipeline.execute(player, crate, KeyType.Virtual, any(), false, false) }
        coVerify(exactly = 1) { openingPipeline.setCooldownNow(playerId, crate) }
    }

    @Test
    fun `openById returns cooldown failure before any attempt when preflight blocked`() = runTest {
        val crateManager = mockk<CrateManager>()
        val keyService = mockk<KeyService>()
        val openingPipeline = mockk<OpeningPipeline>()
        val service = OpenService(crateManager, keyService, openingPipeline)
        val player = mockk<Player>(relaxed = true)
        val crate = testCrate()
        val playerId = UUID.randomUUID()

        io.mockk.every { player.uniqueId } returns playerId
        io.mockk.every { crateManager.byId(crate.id) } returns crate
        coEvery { openingPipeline.isCooldownActive(playerId, crate, any()) } returns true

        val result = service.openById(player, crate.id, 2)
        val executed = result as OpenBatchResult.Executed

        assertEquals(0, executed.opened)
        assertEquals(FailureReason.ON_COOLDOWN, executed.failedReason)
        coVerify(exactly = 0) { openingPipeline.execute(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { openingPipeline.setCooldownNow(any(), any()) }
    }

    @Test
    fun `openById stops with PLAYER_UNAVAILABLE when the player's thread takes no task`() = runTest {
        val crateManager = mockk<CrateManager>()
        val openingPipeline = mockk<OpeningPipeline>()
        val service = OpenService(crateManager, mockk<KeyService>(), openingPipeline)
        val player = mockk<Player>(relaxed = true)
        val crate = testCrate()
        val playerId = UUID.randomUUID()
        var attempts = 0

        io.mockk.every { player.uniqueId } returns playerId
        io.mockk.every { crateManager.byId(crate.id) } returns crate
        coEvery { openingPipeline.isCooldownActive(playerId, crate, any()) } returns false
        coEvery { openingPipeline.setCooldownNow(playerId, crate) } returns Unit
        coEvery { openingPipeline.execute(player, crate, KeyType.Virtual, any(), false, false) } coAnswers {
            if (attempts++ == 0) OpeningResult.Success("p1") else throw EntityUnavailableException(playerId)
        }

        val result = service.openById(player, crate.id, 3) as OpenBatchResult.Executed

        assertEquals(1, result.opened)
        assertEquals(3, result.attempted)
        assertEquals(OpeningResult.Failure(FailureReason.PLAYER_UNAVAILABLE), result.failure)
        coVerify(exactly = 2) { openingPipeline.execute(player, crate, KeyType.Virtual, any(), false, false) }
        coVerify(exactly = 1) { openingPipeline.setCooldownNow(playerId, crate) }
    }

    @Test
    fun `openFromInteraction returns PLAYER_UNAVAILABLE when the player's thread takes no task`() = runTest {
        val openingPipeline = mockk<OpeningPipeline>()
        val service = OpenService(mockk<CrateManager>(), mockk<KeyService>(), openingPipeline)
        val player = mockk<Player>(relaxed = true)
        val crate = testCrate()
        val playerId = UUID.randomUUID()

        io.mockk.every { player.uniqueId } returns playerId
        coEvery { openingPipeline.execute(player, crate, KeyType.Virtual, any(), any(), any()) } throws
            EntityUnavailableException(playerId)

        assertEquals(
            OpeningResult.Failure(FailureReason.PLAYER_UNAVAILABLE),
            service.openFromInteraction(player, crate, null),
        )
    }

    @Test
    fun `preflightById and maxAffordable report an unavailable player without throwing`() = runTest {
        val crateManager = mockk<CrateManager>()
        val openingPipeline = mockk<OpeningPipeline>()
        val service = OpenService(crateManager, mockk<KeyService>(), openingPipeline)
        val player = mockk<Player>(relaxed = true)
        val crate = testCrate()
        val playerId = UUID.randomUUID()

        io.mockk.every { player.uniqueId } returns playerId
        io.mockk.every { crateManager.byId(crate.id) } returns crate
        coEvery { openingPipeline.preflight(player, crate, any(), any(), any(), any()) } throws
            EntityUnavailableException(playerId)
        coEvery { openingPipeline.maxAffordable(player, crate, any(), any(), any()) } throws
            EntityUnavailableException(playerId)

        assertEquals(OpenPreflightResult.Blocked(FailureReason.PLAYER_UNAVAILABLE), service.preflightById(player, crate.id))
        assertEquals(OpenPreflightResult.Blocked(FailureReason.PLAYER_UNAVAILABLE), service.preflightById(player, crate.id, 2, null))
        assertEquals(0, service.maxAffordable(player, crate.id, 10))
        assertEquals(0, service.maxAffordable(player, crate.id, 10, null))
    }

    private fun commandBatchId(requestId: String): String = requestId.split(":")[3]

    private fun testCrate() = CrateDefinition(
        id = "basic",
        name = "Basic",
        type = CrateType.Unknown,
        keyDefinition = KeyDefinition("Key", emptyList(), Material.TRIPWIRE_HOOK, emptyList(), null, KeyProvider.Vanilla, null, false),
        prizes = listOf(
            Prize(
                id = "p1",
                name = "Prize",
                tier = null,
                weight = 1,
                broadcast = false,
                broadcastMessage = "",
                items = emptyList(),
                commands = emptyList(),
                messages = emptyList(),
            ),
        ),
    )
}
