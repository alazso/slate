package so.alaz.slate.gui.editor

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.UUID
import java.util.concurrent.CompletableFuture
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import so.alaz.taffy.platform.SkullBuilder

class ManagedPlayerHeadTest {
    private val skulls = mockk<SkullBuilder>()
    private val steve = UUID.randomUUID()
    private val alex = UUID.randomUUID()

    @Test
    fun `the head is looked up by uuid, shown once the lookup completes, and drawn again then`() {
        val lookup = CompletableFuture<ItemStack>()
        every { skulls.fromUuid(steve) } returns lookup
        val head = ManagedPlayerHead { skulls }
        var redraws = 0

        head.lookUp(steve) { redraws++ }

        assertNull(head.of(steve))
        assertEquals(0, redraws)
        val copy = mockk<ItemStack>()
        lookup.complete(skull(copy))
        assertSame(copy, head.of(steve))
        assertNull(head.of(alex))
        assertEquals(1, redraws)
        verify(exactly = 1) { skulls.fromUuid(steve) }
    }

    @Test
    fun `a lookup that completes within the call shows the head without drawing again`() {
        val copy = mockk<ItemStack>()
        every { skulls.fromUuid(steve) } returns CompletableFuture.completedFuture(skull(copy))
        val head = ManagedPlayerHead { skulls }
        var redraws = 0

        head.lookUp(steve) { redraws++ }

        assertSame(copy, head.of(steve))
        assertEquals(0, redraws)
    }

    @Test
    fun `a lookup that completes after another player was selected shows nothing and draws nothing`() {
        val first = CompletableFuture<ItemStack>()
        every { skulls.fromUuid(steve) } returns first
        every { skulls.fromUuid(alex) } returns CompletableFuture()
        val head = ManagedPlayerHead { skulls }
        var redraws = 0

        head.lookUp(steve) { redraws++ }
        head.lookUp(alex) { redraws++ }
        first.complete(skull(mockk()))

        assertNull(head.of(steve))
        assertNull(head.of(alex))
        assertEquals(0, redraws)
    }

    @Test
    fun `without a SkullBuilder no lookup starts and no head is shown`() {
        val head = ManagedPlayerHead { null }
        var redraws = 0

        head.lookUp(steve) { redraws++ }

        assertNull(head.of(steve))
        assertEquals(0, redraws)
    }

    /** A head whose clone is [copy]. */
    private fun skull(copy: ItemStack): ItemStack {
        val skull = mockk<ItemStack>()
        every { skull.clone() } returns copy
        return skull
    }
}
