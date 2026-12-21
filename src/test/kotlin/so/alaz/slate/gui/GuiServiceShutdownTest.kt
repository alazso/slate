package so.alaz.slate.gui

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateAnimationConfig
import so.alaz.slate.crate.Prize
import so.alaz.slate.gui.animation.PrizeDisplay
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.Scheduler

class GuiServiceShutdownTest {
    @AfterEach
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `closing every menu ends a running animation so the opening waiting on it resumes`() = runBlocking {
        val inventory = mockk<Inventory>(relaxed = true)
        val holder = slot<InventoryHolder>()
        mockkStatic(Bukkit::class)
        every { Bukkit.createInventory(capture(holder), any<Int>(), any<Component>()) } returns inventory
        every { inventory.holder } answers { holder.captured }
        val animationTask = mockk<ScheduledTask>()
        every { animationTask.isCancelled } returns false
        every { animationTask.cancel() } returns ScheduledTask.CancelledState.CANCELLED_BY_CALLER
        val animationStarted = CompletableDeferred<Unit>()
        val scheduler = mockk<Scheduler>()
        every { scheduler.repeatingEntity(any(), any(), any(), any(), any()) } answers {
            animationStarted.complete(Unit)
            animationTask
        }
        every { scheduler.entity(any(), any(), any()) } answers { thirdArg<Runnable>().run() }
        every { scheduler.delayedEntity(any(), any(), any(), any()) } returns null
        val player = mockk<Player>(relaxed = true)
        every { player.uniqueId } returns UUID.randomUUID()
        every { Bukkit.getPlayer(player.uniqueId) } returns player
        val service = GuiService(
            mockk(relaxed = true),
            scheduler,
            FakeDispatcher(),
            this,
            pluginConfigProvider = { PluginConfig() },
            prizeDisplay = { _, _ -> PrizeDisplay { mockk(relaxed = true) } },
        )

        val opening = launch {
            service.playAnimation(player, "crate", CrateAnimationConfig(enabled = true), prize(), emptyList())
        }
        withTimeout(5.seconds) { animationStarted.await() }
        assertFalse(opening.isCompleted)

        service.closeAll()
        withTimeout(5.seconds) { opening.join() }

        assertTrue(opening.isCompleted)
        assertFalse(opening.isCancelled)
        verify(exactly = 1) { animationTask.cancel() }
    }

    private fun prize(): Prize = Prize(
        id = "win",
        name = "Win",
        tier = null,
        weight = 1,
        broadcast = false,
        broadcastMessage = "",
        items = emptyList(),
        commands = emptyList(),
        messages = emptyList(),
    )
}
