package so.alaz.slate.gui

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.ThreadTag

class SlateGuiThreadTest {
    private val id = UUID.randomUUID()
    private val player = mockk<Player>(relaxed = true).also { every { it.uniqueId } returns id }
    private val inventory = mockk<Inventory>(relaxed = true)
    private val stone = mockk<ItemStack>(relaxed = true).also {
        every { it.type } returns Material.STONE
        every { it.clone() } returns it
    }

    @BeforeEach
    fun setUp() {
        mockkStatic(Bukkit::class)
        every { Bukkit.getPlayer(id) } returns player
        every { Bukkit.isOwnedByCurrentRegion(player) } returns false
        every { Bukkit.createInventory(any<InventoryHolder>(), any<Int>(), any<Component>()) } returns inventory
        every { inventory.getItem(any()) } returns null
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(Bukkit::class)
    }

    @Test
    fun `a menu creates, fills and opens its inventory only on the player's thread`() = runTest {
        val dispatcher = FakeDispatcher()
        dispatcher.hold()

        val opening = async { StoneGui().open(player, dispatcher) }
        testScheduler.runCurrent()

        assertEquals(1, dispatcher.held())
        verify(exactly = 0) { Bukkit.createInventory(any<InventoryHolder>(), any<Int>(), any<Component>()) }
        verify(exactly = 0) { inventory.setItem(any(), any()) }
        verify(exactly = 0) { player.openInventory(any<Inventory>()) }

        dispatcher.runHeld()
        opening.await()

        verify(exactly = 1) { inventory.setItem(0, stone) }
        verify(exactly = 1) { player.openInventory(inventory) }
        assertEquals(listOf(ThreadTag.entity(id)), dispatcher.tags())
    }

    @Test
    fun `a refresh fills the inventory on the player's thread`() = runTest {
        val dispatcher = FakeDispatcher()
        val gui = StoneGui()
        gui.open(player, dispatcher)

        gui.refresh(player, dispatcher, inventory)

        assertEquals(List(2) { ThreadTag.entity(id) }, dispatcher.tags())
    }

    @Test
    fun `a menu the player's thread refuses throws without opening`() = runTest {
        val dispatcher = FakeDispatcher()
        dispatcher.refuse()

        val failure = runCatching { StoneGui().open(player, dispatcher) }.exceptionOrNull()

        assertTrue(failure is EntityUnavailableException, "the menu failed with $failure")
        verify(exactly = 0) { player.openInventory(any<Inventory>()) }
    }

    private inner class StoneGui : SlateGui(title = GuiTitle.template("Test"), rows = 1) {
        override suspend fun onBeforeOpen(player: Player) {
            slot(0, StaticSlot(stone))
        }
    }
}
