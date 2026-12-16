package so.alaz.slate.gui.menu

import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import java.util.UUID
import java.util.function.Supplier
import kotlinx.coroutines.test.runTest
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.ItemType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.PrizeTier
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiService
import so.alaz.slate.gui.GuiSession
import so.alaz.slate.gui.StaticSlot
import so.alaz.slate.gui.preview.PreviewGui
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.Scheduler
import so.alaz.taffy.platform.ThreadTag

/**
 * The preview tile and the tier tiles of [CrateDetailGui] check the preview permissions and eligibility on the
 * player's thread before they open [PreviewGui]. The tiles are built through reflection, so the rest of the menu,
 * which needs storage and a server, is not built.
 */
class CrateDetailPreviewTest {
    private val id = UUID.randomUUID()
    private val player = mockk<Player>(relaxed = true).also {
        every { it.uniqueId } returns id
        every { it.hasPermission(any<String>()) } returns false
        every { it.isPermissionSet(any<String>()) } returns false
        every { it.hasPermission("slate.player.preview") } returns true
    }
    private val dispatcher = FakeDispatcher()
    private val scheduler = mockk<Scheduler>()
    private val crate = CrateDefinition(
        id = "astral",
        name = "Astral",
        keyDefinition = KeyDefinition("Key", emptyList(), Material.TRIPWIRE_HOOK, emptyList(), null, KeyProvider.Vanilla, null, false),
        prizes = emptyList(),
        tiers = mapOf("rare" to PrizeTier("rare")),
    )
    private val crateManager = mockk<CrateManager>()
    private val messages = mockk<SlateMessages>(relaxed = true)
    private val guiService = mockk<GuiService>(relaxed = true)
    private val tileMaterials = listOf(Material.ENDER_EYE, Material.LAPIS_BLOCK)

    @BeforeEach
    fun setUp() {
        mockkStatic(Bukkit::class)
        every { Bukkit.getPlayer(id) } returns player
        every { Bukkit.isOwnedByCurrentRegion(player) } returns false
        every { scheduler.dispatch<Any?>(any(), any()) } answers {
            dispatcher.dispatch(firstArg<ThreadTag>(), secondArg<Supplier<Any?>>())
        }
        every { scheduler.entity(player, any<Runnable>()) } just runs
        every { crateManager.byId("astral") } returns crate

        mockkObject(SlateAPI)
        every { SlateAPI.scheduler() } returns scheduler
        every { SlateAPI.crateManager() } returns crateManager
        every { SlateAPI.crateEligibilityService() } returns CrateEligibilityService()
        every { SlateAPI.messages() } returns messages
        every { SlateAPI.guiService() } returns guiService

        tileMaterials.forEach { material ->
            val type = mockk<ItemType>()
            every { type.createItemStack(any()) } answers { mockk<ItemStack>(relaxed = true) }
            mockkObject(material)
            every { material.asItemType() } returns type
        }
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI)
        tileMaterials.forEach { unmockkObject(it) }
        unmockkStatic(Bukkit::class)
    }

    @Test
    fun `the preview tile refuses a player whose slate preview node for the crate is false`() = runTest {
        refusePreviewNode()
        val gui = menu()

        click(gui, previewTile(gui))

        assertRefused()
    }

    @Test
    fun `a tier tile refuses a player whose slate preview node for the crate is false`() = runTest {
        refusePreviewNode()
        val gui = menu()

        click(gui, tierTile(gui))

        assertRefused()
    }

    @Test
    fun `the preview tile opens the preview when the player's slate preview node for the crate is not set`() = runTest {
        val gui = menu()

        click(gui, previewTile(gui))

        coVerify(exactly = 1) { guiService.openGui(player, match { it is PreviewGui && it.crateId == "astral" }) }
        verify(exactly = 0) { messages.send(any(), any(), any()) }
        assertEquals(listOf(ThreadTag.entity(id)), dispatcher.tags())
    }

    private fun refusePreviewNode() {
        every { player.isPermissionSet("slate.preview.astral") } returns true
        every { player.hasPermission("slate.preview.astral") } returns false
    }

    private fun assertRefused() {
        verify(exactly = 1) { messages.send(player, MessageKeys.PREVIEW_FORBIDDEN, mapOf("crate" to "astral")) }
        coVerify(exactly = 0) { guiService.openGui(any(), any()) }
        assertEquals(listOf(ThreadTag.entity(id)), dispatcher.tags())
    }

    private fun menu() = CrateDetailGui(player, "astral") { mockk() }

    private fun previewTile(gui: CrateDetailGui): StaticSlot =
        CrateDetailGui::class.java.getDeclaredMethod("previewTile", CrateDefinition::class.java)
            .apply { isAccessible = true }
            .invoke(gui, crate) as StaticSlot

    private fun tierTile(gui: CrateDetailGui): StaticSlot =
        CrateDetailGui::class.java.getDeclaredMethod("tierTile", CrateDefinition::class.java, PrizeTier::class.java)
            .apply { isAccessible = true }
            .invoke(gui, crate, crate.tiers.getValue("rare")) as StaticSlot

    private suspend fun click(gui: CrateDetailGui, tile: StaticSlot) {
        val session = GuiSession(playerId = id, gui = gui, inventory = mockk(relaxed = true))
        tile.onClick(GuiClickContext(player, session, 10, ClickType.LEFT))
    }
}
