package so.alaz.slate.gui

import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.api.SlateAPI
import so.alaz.taffy.platform.Scheduler

/**
 * The tasks the scheduler is handed are not run, and no sound is matched: `org.bukkit.Sound` needs a server to load.
 * A task that plays a sound reads the player's location first.
 */
class GuiSoundsTest {
    private val player = mockk<Player>(relaxed = true)
    private val scheduler = mockk<Scheduler>()

    @BeforeEach
    fun setUp() {
        mockkStatic(Bukkit::class)
        mockkObject(SlateAPI)
        every { SlateAPI.scheduler() } returns scheduler
        every { scheduler.entity(player, any<Runnable>()) } just runs
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI)
        unmockkStatic(Bukkit::class)
    }

    @Test
    fun `a sound asked for off the player's thread is handed to Scheduler entity`() {
        every { Bukkit.isOwnedByCurrentRegion(player) } returns false

        GuiSounds.click(player)
        GuiSounds.navigate(player)
        GuiSounds.pageTurn(player)
        GuiSounds.success(player)
        GuiSounds.denied(player)

        verify(exactly = 5) { scheduler.entity(player, any<Runnable>()) }
        verify(exactly = 0) { player.location }
    }
}
