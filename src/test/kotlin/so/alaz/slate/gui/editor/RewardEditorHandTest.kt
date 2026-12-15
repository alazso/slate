package so.alaz.slate.gui.editor

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import java.util.UUID
import java.util.function.Supplier
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.Prize
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiSounds
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.Scheduler
import so.alaz.taffy.platform.ThreadTag

class RewardEditorHandTest {
    private val id = UUID.randomUUID()
    private val player = mockk<Player>(relaxed = true).also { every { it.uniqueId } returns id }
    private val dispatcher = FakeDispatcher()
    private val scheduler = mockk<Scheduler>()

    @BeforeEach
    fun setUp() {
        mockkStatic(Bukkit::class)
        every { Bukkit.getPlayer(id) } returns player
        every { scheduler.dispatch<Any?>(any(), any()) } answers {
            dispatcher.dispatch(firstArg<ThreadTag>(), secondArg<Supplier<Any?>>())
        }
        mockkObject(SlateAPI, GuiSounds)
        every { SlateAPI.scheduler() } returns scheduler
        every { SlateAPI.messages() } returns null
        every { GuiSounds.denied(any()) } returns Unit
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI, GuiSounds)
        unmockkStatic(Bukkit::class)
    }

    @Test
    fun `the item to add is read from the player's hand on the player's thread`() = runTest {
        val hand = mockk<ItemStack>()
        every { hand.clone() } returns hand
        every { hand.type } returns Material.AIR
        every { player.inventory.itemInMainHand } returns hand
        val gui = RewardEditorGui(crate())
        val context = GuiClickContext(player, mockk(relaxed = true), 36, ClickType.LEFT)

        dispatcher.hold()
        val adding = async { gui.addItemFromHand(context) }
        testScheduler.runCurrent()

        assertEquals(1, dispatcher.held())
        verify(exactly = 0) { player.inventory }

        dispatcher.runHeld()
        adding.await()

        verify(exactly = 1) { player.inventory }
        verify(exactly = 1) { hand.clone() }
        verify(exactly = 1) { GuiSounds.denied(player) }
        assertEquals(listOf(ThreadTag.entity(id)), dispatcher.tags())
    }

    /** Calls the private suspending `addItemFromHand` of the reward editor. */
    private suspend fun RewardEditorGui.addItemFromHand(context: GuiClickContext) {
        val method = RewardEditorGui::class.java
            .getDeclaredMethod("addItemFromHand", GuiClickContext::class.java, Continuation::class.java)
            .apply { isAccessible = true }
        suspendCoroutineUninterceptedOrReturn<Unit> { continuation -> method.invoke(this, context, continuation) }
    }

    private fun crate() = CrateDefinition(
        id = "astral",
        name = "Astral",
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
