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
import so.alaz.slate.display.DisplayService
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
 * [StorageService.removeCrateAnchor] and its hologram through [DisplayService.removeAnchorDisplay], whether its world is
 * loaded, not loaded or missing on this server. The removal of an anchor whose world is missing takes a second
 * Shift-Right-click within [AnchorManagerGui.REMOVE_CONFIRM_WINDOW_MILLIS] of the first.
 */
class AnchorManagerGuiTest {
    @TempDir
    lateinit var container: Path

    private val player = mockk<Player>(relaxed = true).also { every { it.uniqueId } returns UUID.randomUUID() }
    private val storage = mockk<StorageService>()
    private val messages = mockk<SlateMessages>(relaxed = true)
    private val displays = mockk<DisplayService>(relaxed = true)
    private val failures = mutableListOf<Throwable>()
    private var now = 1_000_000L

    @AfterEach
    fun tearDown() {
        unmockkConstructor(ItemStack::class)
        unmockkStatic(Bukkit::class, ItemStack::class)
        unmockkObject(SlateAPI, GuiSounds, LogUtil)
    }

    @Test
    fun `an anchor whose world is missing is removed with a second Shift-Right-click within the window`() = runTest {
        val gone = CrateAnchor("gold", "minecraft:gone", 10, 64, 10)
        setUp(listOf(gone))

        val gui = gui()
        gui.onBeforeOpen(player)
        click(gui, ANCHOR_SLOTS[0], ClickType.SHIFT_RIGHT)

        coVerify(exactly = 0) { storage.removeCrateAnchor(any(), any(), any(), any()) }
        verify(exactly = 1) { messages.send(player, MessageKeys.GUI_ANCHOR_MANAGER_REMOVE_CONFIRM_SHARED, confirmValues(gone)) }

        now += AnchorManagerGui.REMOVE_CONFIRM_WINDOW_MILLIS - 1
        click(gui, ANCHOR_SLOTS[0], ClickType.SHIFT_RIGHT)

        coVerify(exactly = 1) { storage.removeCrateAnchor("minecraft:gone", 10, 64, 10) }
        verify(exactly = 1) { displays.removeAnchorDisplay(gone) }
        verify(exactly = 1) { messages.send(player, MessageKeys.GUI_ANCHOR_MANAGER_REMOVE_CONFIRM_SHARED, any()) }
        verify { messages.sendActionBar(player, MessageKeys.GUI_ANCHOR_MANAGER_REMOVE_HOTBAR, mapOf("crate" to "gold")) }
        verify(exactly = 0) { GuiSounds.denied(player) }
        assertEquals(emptyList<Throwable>(), failures)
    }

    @Test
    fun `a second Shift-Right-click on an anchor whose world is missing after the window asks again`() = runTest {
        val gone = CrateAnchor("gold", "minecraft:gone", 10, 64, 10)
        setUp(listOf(gone))

        val gui = gui()
        gui.onBeforeOpen(player)
        click(gui, ANCHOR_SLOTS[0], ClickType.SHIFT_RIGHT)
        now += AnchorManagerGui.REMOVE_CONFIRM_WINDOW_MILLIS
        click(gui, ANCHOR_SLOTS[0], ClickType.SHIFT_RIGHT)

        coVerify(exactly = 0) { storage.removeCrateAnchor(any(), any(), any(), any()) }
        verify(exactly = 2) { messages.send(player, MessageKeys.GUI_ANCHOR_MANAGER_REMOVE_CONFIRM_SHARED, confirmValues(gone)) }

        click(gui, ANCHOR_SLOTS[0], ClickType.SHIFT_RIGHT)

        coVerify(exactly = 1) { storage.removeCrateAnchor("minecraft:gone", 10, 64, 10) }
    }

    @Test
    fun `a Shift-Right-click on another anchor whose world is missing does not confirm the first`() = runTest {
        val first = CrateAnchor("gold", "minecraft:gone", 10, 64, 10)
        val second = CrateAnchor("gold", "minecraft:gone", 11, 64, 10)
        setUp(listOf(first, second))

        val gui = gui()
        gui.onBeforeOpen(player)
        click(gui, ANCHOR_SLOTS[0], ClickType.SHIFT_RIGHT)
        click(gui, ANCHOR_SLOTS[1], ClickType.SHIFT_RIGHT)

        coVerify(exactly = 0) { storage.removeCrateAnchor(any(), any(), any(), any()) }
        verify(exactly = 1) { messages.send(player, MessageKeys.GUI_ANCHOR_MANAGER_REMOVE_CONFIRM_SHARED, confirmValues(first)) }
        verify(exactly = 1) { messages.send(player, MessageKeys.GUI_ANCHOR_MANAGER_REMOVE_CONFIRM_SHARED, confirmValues(second)) }
    }

    @Test
    fun `an anchor whose world is loaded is removed with its hologram with Shift-Right-click`() = runTest {
        val lobby = CrateAnchor("vote", "minecraft:lobby", 0, 70, 0)
        setUp(listOf(lobby), loaded = listOf("minecraft:lobby"))

        val gui = gui()
        gui.onBeforeOpen(player)
        click(gui, ANCHOR_SLOTS[0], ClickType.SHIFT_RIGHT)

        coVerify(exactly = 1) { storage.removeCrateAnchor("minecraft:lobby", 0, 70, 0) }
        verify(exactly = 1) { displays.removeAnchorDisplay(lobby) }
        verify { messages.sendActionBar(player, MessageKeys.GUI_ANCHOR_MANAGER_REMOVE_HOTBAR, mapOf("crate" to "vote")) }
        verify(exactly = 0) { messages.send(player, MessageKeys.GUI_ANCHOR_MANAGER_REMOVE_CONFIRM_SHARED, any()) }
        assertEquals(emptyList<Throwable>(), failures)
    }

    @Test
    fun `an anchor whose world is not loaded but has a folder is removed with one Shift-Right-click`() = runTest {
        val skyblock = CrateAnchor("vote", "minecraft:skyblock", 5, 80, 5)
        setUp(listOf(skyblock))
        Files.createDirectories(container.resolve("skyblock"))

        val gui = gui()
        gui.onBeforeOpen(player)
        click(gui, ANCHOR_SLOTS[0], ClickType.SHIFT_RIGHT)

        coVerify(exactly = 1) { storage.removeCrateAnchor("minecraft:skyblock", 5, 80, 5) }
        verify(exactly = 1) { displays.removeAnchorDisplay(skyblock) }
        verify(exactly = 0) { messages.send(player, MessageKeys.GUI_ANCHOR_MANAGER_REMOVE_CONFIRM_SHARED, any()) }
        assertEquals(emptyList<Throwable>(), failures)
    }

    @Test
    fun `an anchor that storage no longer has leaves the holograms alone`() = runTest {
        val lobby = CrateAnchor("vote", "minecraft:lobby", 0, 70, 0)
        setUp(listOf(lobby), loaded = listOf("minecraft:lobby"), removes = false)

        val gui = gui()
        gui.onBeforeOpen(player)
        click(gui, ANCHOR_SLOTS[0], ClickType.SHIFT_RIGHT)

        coVerify(exactly = 1) { storage.removeCrateAnchor("minecraft:lobby", 0, 70, 0) }
        verify(exactly = 0) { displays.removeAnchorDisplay(any()) }
        verify(exactly = 1) { GuiSounds.denied(player) }
    }

    @Test
    fun `a click without Shift-Right on an anchor whose world is missing removes nothing`() = runTest {
        setUp(listOf(CrateAnchor("gold", "minecraft:gone", 10, 64, 10)))

        val gui = gui()
        gui.onBeforeOpen(player)
        click(gui, ANCHOR_SLOTS[0], ClickType.RIGHT)

        coVerify(exactly = 0) { storage.removeCrateAnchor(any(), any(), any(), any()) }
        verify(exactly = 1) { GuiSounds.denied(player) }
    }

    /** An Anchor Manager with no back tile, whose clock reads [now]. */
    private fun gui() = AnchorManagerGui(backFactory = null, clock = { now })

    /** The placeholders of the message that asks for a second Shift-Right-click on [anchor]. */
    private fun confirmValues(anchor: CrateAnchor): Map<String, Any?> = mapOf(
        "crate" to anchor.crateId,
        "world" to anchor.worldKey,
        "x" to anchor.x,
        "y" to anchor.y,
        "z" to anchor.z,
        "seconds" to AnchorManagerGui.REMOVE_CONFIRM_WINDOW_MILLIS / 1000,
    )

    /** Clicks [slot] of [gui] with [type] and runs what the click started. */
    private suspend fun TestScope.click(gui: AnchorManagerGui, slot: Int, type: ClickType) {
        val session = GuiSession(playerId = player.uniqueId, gui = gui, inventory = mockk(relaxed = true))
        checkNotNull(gui.getSlot(slot)) { "slot $slot is empty" }.onClick(GuiClickContext(player, session, slot, type))
        advanceUntilIdle()
    }

    /**
     * Stores [anchors], of which the worlds of the keys [loaded] are loaded and the others have no folder unless a test
     * makes one, and gives Slate a scope that runs on the test's scheduler. Storage gives [removes] for a removal.
     */
    private fun TestScope.setUp(anchors: List<CrateAnchor>, loaded: List<String> = emptyList(), removes: Boolean = true) {
        coEvery { storage.listCrateAnchors() } returns anchors
        coEvery { storage.removeCrateAnchor(any(), any(), any(), any()) } returns removes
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
        every { SlateAPI.displayService() } returns displays
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.pluginScope() } returns this
        every { SlateAPI.scheduler() } returns null
        every { SlateAPI.messages() } returns messages
        every { GuiSounds.success(any()) } returns Unit
        every { GuiSounds.click(any()) } returns Unit
        every { GuiSounds.denied(any()) } returns Unit
        every { GuiSounds.navigate(any()) } returns Unit
        every { LogUtil.error(any<String>(), any<String>(), any<Throwable>()) } answers { failures += thirdArg<Throwable>() }
    }

    private companion object {
        val ANCHOR_SLOTS = listOf(10, 11, 12)
    }
}
