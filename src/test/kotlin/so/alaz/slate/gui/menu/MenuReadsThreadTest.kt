package so.alaz.slate.gui.menu

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import java.util.UUID
import java.util.function.Supplier
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.ItemType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.CrateOpenEligibility
import so.alaz.slate.crate.CrateVisibility
import so.alaz.slate.gui.SlateGui
import so.alaz.slate.opening.OpenService
import so.alaz.slate.player.PlayerCrateQueryService
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.Scheduler
import so.alaz.taffy.platform.ThreadTag

/**
 * The player reads of the menu builders run in one task on the player's thread. Each test ends the build with [Stop]
 * from the first service the menu calls after that task.
 */
class MenuReadsThreadTest {
    private val id = UUID.randomUUID()
    private val player = mockk<Player>(relaxed = true).also { every { it.uniqueId } returns id }
    private val location = Location(null, 4.0, 64.0, -8.0)
    private val dispatcher = FakeDispatcher()
    private val scheduler = mockk<Scheduler>()
    private val crate = mockk<CrateDefinition>(relaxed = true).also {
        every { it.id } returns "astral"
        every { it.name } returns "Astral"
    }
    private val crateManager = mockk<CrateManager>()
    private val eligibility = mockk<CrateEligibilityService>()
    private val allowed = CrateOpenEligibility(true)
    private val query = mockk<PlayerCrateQueryService>()

    private class Stop : RuntimeException()

    @BeforeEach
    fun setUp() {
        mockkStatic(Bukkit::class)
        every { Bukkit.getPlayer(id) } returns player
        every { player.location } returns location
        every { scheduler.dispatch<Any?>(any(), any()) } answers {
            dispatcher.dispatch(firstArg<ThreadTag>(), secondArg<Supplier<Any?>>())
        }
        every { crateManager.byId("astral") } returns crate
        every { crateManager.all() } returns listOf(crate)
        every { eligibility.canOpen(player, crate) } returns allowed
        every { eligibility.visibilityFor(player, crate) } returns CrateVisibility.VISIBLE

        mockkObject(SlateAPI)
        every { SlateAPI.scheduler() } returns scheduler
        every { SlateAPI.crateManager() } returns crateManager
        every { SlateAPI.crateEligibilityService() } returns eligibility
        every { SlateAPI.playerCrateQueryService() } returns query
        every { SlateAPI.keyService() } returns null
        every { SlateAPI.openService() } returns null
        every { SlateAPI.configManager() } returns null
        every { SlateAPI.messages() } returns null

        val pane = mockk<ItemType>()
        every { pane.createItemStack(any()) } answers { mockk<ItemStack>(relaxed = true) }
        mockkObject(Material.GRAY_STAINED_GLASS_PANE)
        every { Material.GRAY_STAINED_GLASS_PANE.asItemType() } returns pane
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI, Material.GRAY_STAINED_GLASS_PANE)
        unmockkStatic(Bukkit::class)
    }

    @Test
    fun `the crate menu reads visibility and eligibility on the player's thread`() = runTest {
        coEvery { query.keyWallet(player) } throws Stop()

        buildHeld(CrateMenuGui(player))

        verify(exactly = 1) { eligibility.visibilityFor(player, crate) }
        verify(exactly = 1) { eligibility.canOpen(player, crate) }
    }

    @Test
    fun `the crate detail menu reads the location and eligibility on the player's thread`() = runTest {
        coEvery { query.nearestAnchorForCrate(any<Location>(), "astral") } throws Stop()

        buildHeld(CrateDetailGui(player, "astral") { mockk() })

        verify(exactly = 1) { player.location }
        verify(exactly = 1) { eligibility.canOpen(player, crate) }
        coVerify(exactly = 1) { query.nearestAnchorForCrate(location, "astral") }
    }

    @Test
    fun `the bulk open menu reads eligibility on the player's thread`() = runTest {
        val openService = mockk<OpenService>()
        every { SlateAPI.openService() } returns openService
        coEvery { openService.maxAffordable(player, "astral", 10, allowed) } throws Stop()

        buildHeld(BulkOpenConfirmGui(player, "astral"))

        verify(exactly = 1) { eligibility.canOpen(player, crate) }
        coVerify(exactly = 1) { openService.maxAffordable(player, "astral", 10, allowed) }
    }

    /**
     * Builds [gui] with the player's thread held, checks that nothing of the player is read before that thread runs
     * the held task, runs it, and checks that the build went on to [Stop] after one task on the player's thread.
     */
    private suspend fun TestScope.buildHeld(gui: SlateGui) {
        dispatcher.hold()
        val building = async { runCatching { gui.onBeforeOpen(player) }.exceptionOrNull() }
        testScheduler.runCurrent()

        assertEquals(1, dispatcher.held())
        verify(exactly = 0) { player.location }
        verify(exactly = 0) { eligibility.canOpen(any(), any()) }
        verify(exactly = 0) { eligibility.visibilityFor(any(), any()) }

        dispatcher.runHeld()
        val failure = building.await()

        assertTrue(failure is Stop, "the build ended with $failure")
        assertEquals(listOf(ThreadTag.entity(id)), dispatcher.tags())
    }
}
