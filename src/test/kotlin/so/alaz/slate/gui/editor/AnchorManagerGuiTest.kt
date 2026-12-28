package so.alaz.slate.gui.editor

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.SlatePlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.crate.anchor.AnchorWorlds
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.slate.crate.anchor.WorldFolders
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiSession
import so.alaz.slate.gui.GuiSounds
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.FakeDispatcher

/**
 * A Shift-Right-click on an anchor of the Anchor Manager removes its stored row through
 * [StorageService.removeCrateAnchor], whether its world is loaded or missing on this server.
 */
class AnchorManagerGuiTest {
    @TempDir
    lateinit var container: Path

    private val player = mockk<Player>(relaxed = true).also { every { it.uniqueId } returns UUID.randomUUID() }
    private val storage = mockk<StorageService>()
    private val messages = mockk<SlateMessages>(relaxed = true)
    private val failures = mutableListOf<Throwable>()

    @AfterEach
    fun tearDown() {
        unmockkConstructor(ItemStack::class)
        unmockkStatic(Bukkit::class, ItemStack::class)
        unmockkObject(SlateAPI, GuiSounds, LogUtil)
    }

    @Test
    fun `an anchor whose world is missing is removed with Shift-Right-click`() = runTest {
        val gone = CrateAnchor("gold", "minecraft:gone", 10, 64, 10)
        setUp(listOf(gone))

        val gui = AnchorManagerGui(backFactory = null)
        gui.onBeforeOpen(player)
        click(gui, ANCHOR_SLOTS[0], ClickType.SHIFT_RIGHT)

        coVerify(exactly = 1) { storage.removeCrateAnchor("minecraft:gone", 10, 64, 10) }
        verify { messages.sendActionBar(player, MessageKeys.GUI_ANCHOR_MANAGER_REMOVE_HOTBAR, mapOf("crate" to "gold")) }
        verify(exactly = 0) { GuiSounds.denied(player) }
        assertEquals(emptyList<Throwable>(), failures)
    }

    @Test
    fun `an anchor whose world is loaded is removed with Shift-Right-click as before`() = runTest {
        val lobby = CrateAnchor("vote", "minecraft:lobby", 0, 70, 0)
        setUp(listOf(lobby), loaded = listOf("minecraft:lobby"))

        val gui = AnchorManagerGui(backFactory = null)
        gui.onBeforeOpen(player)
        click(gui, ANCHOR_SLOTS[0], ClickType.SHIFT_RIGHT)

        coVerify(exactly = 1) { storage.removeCrateAnchor("minecraft:lobby", 0, 70, 0) }
        verify { messages.sendActionBar(player, MessageKeys.GUI_ANCHOR_MANAGER_REMOVE_HOTBAR, mapOf("crate" to "vote")) }
        assertEquals(emptyList<Throwable>(), failures)
    }

    @Test
    fun `a click without Shift-Right on an anchor whose world is missing removes nothing`() = runTest {
        setUp(listOf(CrateAnchor("gold", "minecraft:gone", 10, 64, 10)))

        val gui = AnchorManagerGui(backFactory = null)
        gui.onBeforeOpen(player)
        click(gui, ANCHOR_SLOTS[0], ClickType.RIGHT)

        coVerify(exactly = 0) { storage.removeCrateAnchor(any(), any(), any(), any()) }
        verify(exactly = 1) { GuiSounds.denied(player) }
    }

    /** Clicks [slot] of [gui] with [type] and runs what the click started. */
    private suspend fun TestScope.click(gui: AnchorManagerGui, slot: Int, type: ClickType) {
        val session = GuiSession(playerId = player.uniqueId, gui = gui, inventory = mockk(relaxed = true))
        checkNotNull(gui.getSlot(slot)) { "slot $slot is empty" }.onClick(GuiClickContext(player, session, slot, type))
        advanceUntilIdle()
    }

    /**
     * Stores [anchors], of which the worlds of the keys [loaded] are loaded and the others have no folder, and gives
     * Slate a scope that runs on the test's scheduler.
     */
    private fun TestScope.setUp(anchors: List<CrateAnchor>, loaded: List<String> = emptyList()) {
        coEvery { storage.listCrateAnchors() } returns anchors
        coEvery { storage.removeCrateAnchor(any(), any(), any(), any()) } returns true
        val level = Files.createDirectories(container.resolve("world"))
        val plugin = mockk<SlatePlugin> {
            every { anchorWorlds } returns AnchorWorlds(FakeDispatcher(), WorldFolders(container, level))
        }

        mockkStatic(Bukkit::class, ItemStack::class)
        val worlds = loaded.map { key ->
            mockk<World> { every { this@mockk.key } returns checkNotNull(NamespacedKey.fromString(key)) }
        }
        every { Bukkit.getWorlds() } returns worlds
        every { Bukkit.getWorld(any<NamespacedKey>()) } answers { worlds.firstOrNull { it.key == firstArg<NamespacedKey>() } }
        val stack = mockk<ItemStack>(relaxed = true).also { every { it.clone() } returns it }
        every { ItemStack.of(any<Material>(), any<Int>()) } returns stack
        every { ItemStack.of(any<Material>()) } returns stack
        mockkConstructor(ItemStack::class)
        every { anyConstructed<ItemStack>().editMeta(any()) } returns true

        mockkObject(SlateAPI, GuiSounds, LogUtil)
        every { SlateAPI.anchorService() } returns AnchorService(storage)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.pluginScope() } returns this
        every { SlateAPI.scheduler() } returns null
        every { SlateAPI.messages() } returns messages
        every { GuiSounds.success(any()) } returns Unit
        every { GuiSounds.denied(any()) } returns Unit
        every { GuiSounds.navigate(any()) } returns Unit
        every { LogUtil.error(any<String>(), any<String>(), any<Throwable>()) } answers { failures += thirdArg<Throwable>() }
    }

    private companion object {
        val ANCHOR_SLOTS = listOf(10, 11, 12)
    }
}
