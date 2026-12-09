package so.alaz.slate.gui

import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack

data class GuiClickContext(
    val player: Player,
    val session: GuiSession,
    val slotIndex: Int,
    val clickType: org.bukkit.event.inventory.ClickType,
)

sealed interface GuiSlot {
    suspend fun render(player: Player): ItemStack?
    suspend fun onClick(context: GuiClickContext) = Unit
}

data class StaticSlot(
    private val itemStack: ItemStack,
    private val clickHandler: (suspend (GuiClickContext) -> Unit)? = null,
) : GuiSlot {
    override suspend fun render(player: Player): ItemStack = itemStack.clone()
    override suspend fun onClick(context: GuiClickContext) {
        clickHandler?.invoke(context)
    }
}
