package so.alaz.slate.placeholder

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.UUID
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerQuitEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PlaceholderQuitListenerTest {
    @Test
    fun `forgets a player who quits during the event and again in the later task`() {
        val id = UUID.randomUUID()
        val player = mockk<Player> { every { uniqueId } returns id }
        val event = mockk<PlayerQuitEvent> { every { this@mockk.player } returns player }
        val placeholders = mockk<PlaceholderResolverService>(relaxed = true)
        val later = mutableListOf<Runnable>()

        PlaceholderQuitListener(placeholders) { later += it }.onQuit(event)

        verify(exactly = 1) { placeholders.forget(id) }
        assertEquals(1, later.size)
        later.single().run()
        verify(exactly = 2) { placeholders.forget(id) }
    }
}
