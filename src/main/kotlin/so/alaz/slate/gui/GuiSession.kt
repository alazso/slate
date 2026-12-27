package so.alaz.slate.gui

import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory

data class GuiSession(
    val sessionId: UUID = UUID.randomUUID(),
    val playerId: UUID,
    val gui: SlateGui,
    val inventory: Inventory,
    val openedAtMs: Long = System.currentTimeMillis(),
    @Volatile var closeRequested: Boolean = false,
) {
    /**
     * Set by a click handler that asks the player through Taffy's prompts, which close this menu for the ask, so that
     * [GuiService] opens [gui] again once the click is handled.
     */
    @Volatile
    var reopenRequested: Boolean = false

    private val lastClickMs = AtomicLong(0L)

    fun passesDebounce(cooldownMs: Long): Boolean {
        val now = System.currentTimeMillis()
        val previous = lastClickMs.get()
        if (now - previous < cooldownMs) return false
        lastClickMs.set(now)
        return true
    }

    fun isOwner(player: Player): Boolean = player.uniqueId == playerId
}

