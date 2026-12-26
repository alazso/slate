package so.alaz.slate.listener

import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AnchorBreakConfirmationsTest {
    private var now = 0L
    private val confirmations = AnchorBreakConfirmations { now }
    private val player = UUID.randomUUID()
    private val world = mockk<World>().also { every { it.key } returns NamespacedKey.minecraft("overworld") }
    private val block = Location(world, 1.0, 64.0, 1.0)

    @Test
    fun `a second break within the window is confirmed without a dig, as a break by another plugin is`() {
        assertFalse(confirmations.confirm(player, block, 5_000))
        now = 4_999
        assertTrue(confirmations.confirm(player, block, 5_000))
        now = 6_000
        assertFalse(confirmations.confirm(player, block, 5_000))
    }

    @Test
    fun `a dig started in the window confirms its break after the window, once`() {
        assertFalse(confirmations.confirm(player, block, 5_000))
        now = 4_000
        confirmations.digStarted(player, block)
        now = 300_000
        assertTrue(confirmations.confirm(player, block, 5_000))
        assertFalse(confirmations.confirm(player, block, 5_000))
    }

    @Test
    fun `a dig stopped before the block breaks confirms nothing once the window ends`() {
        assertFalse(confirmations.confirm(player, block, 5_000))
        now = 1_000
        confirmations.digStarted(player, block)
        now = 2_000
        confirmations.digStopped(player, block)
        now = 300_000
        assertFalse(confirmations.confirm(player, block, 5_000))
    }

    @Test
    fun `a dig started again within the window after a stopped one still confirms`() {
        assertFalse(confirmations.confirm(player, block, 5_000))
        now = 1_000
        confirmations.digStarted(player, block)
        confirmations.digStopped(player, block)
        now = 4_000
        confirmations.digStarted(player, block)
        now = 60_000
        assertTrue(confirmations.confirm(player, block, 5_000))
    }

    @Test
    fun `a new dig after the window ends drops the confirmation of an earlier dig`() {
        assertFalse(confirmations.confirm(player, block, 5_000))
        now = 1_000
        confirmations.digStarted(player, block)
        now = 9_000
        confirmations.digStarted(player, block)
        now = 20_000
        assertFalse(confirmations.confirm(player, block, 5_000))
    }

    @Test
    fun `a confirmation belongs to one player and one block`() {
        assertFalse(confirmations.confirm(player, block, 5_000))
        now = 1_000
        assertFalse(confirmations.confirm(UUID.randomUUID(), block, 5_000))
        assertFalse(confirmations.confirm(player, Location(world, 2.0, 64.0, 1.0), 5_000))
        assertTrue(confirmations.confirm(player, block, 5_000))
    }
}
