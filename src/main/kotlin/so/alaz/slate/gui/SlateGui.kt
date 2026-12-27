package so.alaz.slate.gui

import java.util.UUID
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.scheduler.runForPlayer
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.EntityUnavailableException

/**
 * A menu of [rows] rows. Its slots are built off the server threads, and the inventory is created, filled and opened
 * on the region thread owning the player through [runForPlayer] on the [Dispatcher] passed in. [open], [refresh] and
 * [rebuildAndRefresh] throw [EntityUnavailableException], having changed no inventory, when that thread takes no task.
 */
abstract class SlateGui(
    private val title: GuiTitle,
    val rows: Int,
) {
    init {
        require(rows in 1..6) { "rows must be between 1 and 6" }
    }

    protected val size: Int get() = rows * 9
    private val slotMap: Array<GuiSlot?> = arrayOfNulls(size)

    suspend fun open(player: Player, dispatcher: Dispatcher): GuiSession = checkNotNull(open(player, dispatcher) { true })

    /**
     * Opens this menu for [player] as [open] does when [opens], asked on the region thread owning the player right
     * before the inventory is created, takes the player, and otherwise creates and opens no inventory and gives null.
     * Clears the slot map before [onBeforeOpen], so a menu opened again shows only the slots its state sets now.
     */
    internal suspend fun open(player: Player, dispatcher: Dispatcher, opens: (Player) -> Boolean): GuiSession? {
        clearSlots()
        onBeforeOpen(player)
        val holder = GuiInventoryHolder()
        val titleComponent = GuiText.forViewer(player) { viewer -> title.render(viewer) }
        val renderedItems = renderSlots(player)
        val inventory = dispatcher.runForPlayer(player) {
            if (!opens(player)) return@runForPlayer null
            val inventory = Bukkit.createInventory(holder, size, titleComponent)
            holder.inventoryRef = inventory
            place(inventory, renderedItems)
            player.openInventory(inventory)
            inventory
        } ?: return null
        val session = GuiSession(playerId = player.uniqueId, gui = this, inventory = inventory)
        onAfterOpen(player, session)
        return session
    }

    open suspend fun onBeforeOpen(player: Player) = Unit

    open suspend fun onAfterOpen(player: Player, session: GuiSession) = Unit

    open suspend fun onClose(player: Player, session: GuiSession) = Unit

    open suspend fun onClick(
        context: GuiClickContext,
        session: GuiSession,
        slot: GuiSlot?,
    ) {
        slot?.onClick(
            context,
        )
    }

    fun slot(index: Int, slot: GuiSlot?) {
        require(index in 0 until size) { "slot index $index is out of bounds for size $size" }
        slotMap[index] = slot
    }

    protected fun slots(): Array<GuiSlot?> = slotMap.copyOf()

    protected fun fillEmptySlots(slotFactory: (index: Int) -> GuiSlot?) {
        val snapshot = slots()
        snapshot.forEachIndexed { index, slot ->
            if (slot == null) {
                this.slot(index, slotFactory(index))
            }
        }
    }

    suspend fun renderSlot(player: Player, index: Int): org.bukkit.inventory.ItemStack? {
        if (index !in 0 until size) return null
        return slotMap[index]?.render(player)
    }

    suspend fun refresh(player: Player, dispatcher: Dispatcher, inventory: Inventory) {
        val renderedItems = renderSlots(player)
        dispatcher.runForPlayer(player) { place(inventory, renderedItems) }
    }

    /**
     * Clears the current slot map and reruns [onBeforeOpen] so the GUI reflects
     * the latest local state and backing data. The framework calls [refresh] after
     * the click pipeline returns, so callers that mutate state inside [onClick]
     * should simply invoke this and let the automatic refresh redraw the inventory.
     */
    protected suspend fun rebuild(player: Player) {
        clearSlots()
        onBeforeOpen(player)
    }

    /**
     * Rebuilds the slot map and immediately pushes the new layout to [inventory].
     * Use this from asynchronous callbacks (post-claim, post-mutation completions)
     * that fire outside the click pipeline and therefore miss the framework's
     * automatic refresh.
     */
    suspend fun rebuildAndRefresh(
        player: Player,
        dispatcher: Dispatcher,
        inventory: Inventory,
    ) {
        rebuild(player)
        refresh(player, dispatcher, inventory)
    }

    /**
     * [rebuildAndRefresh] through the scheduler of the enabled Slate. Does nothing while Slate is not enabled, and
     * leaves [inventory] as it is when the player's thread takes no task.
     */
    suspend fun rebuildAndRefresh(player: Player, inventory: Inventory) {
        val dispatcher = SlateAPI.scheduler() ?: return
        try {
            rebuildAndRefresh(player, dispatcher, inventory)
        } catch (_: EntityUnavailableException) {
            return
        }
    }

    protected fun clearSlots() {
        for (index in slotMap.indices) {
            slotMap[index] = null
        }
    }

    internal fun getSlot(index: Int): GuiSlot? = slotMap.getOrNull(index)

    private suspend fun renderSlots(player: Player): List<org.bukkit.inventory.ItemStack?> =
        slots().map { guiSlot -> guiSlot?.render(player) }

    /** Puts [renderedItems] into [inventory], skipping the slots that hold an equivalent item. */
    private fun place(inventory: Inventory, renderedItems: List<org.bukkit.inventory.ItemStack?>) {
        renderedItems.forEachIndexed { index, item ->
            val existing = inventory.getItem(index)
            if (!itemsEquivalent(existing, item)) {
                inventory.setItem(index, item)
            }
        }
    }

    private fun itemsEquivalent(
        existing: org.bukkit.inventory.ItemStack?,
        rendered: org.bukkit.inventory.ItemStack?,
    ): Boolean {
        if (existing == null && rendered == null) return true
        if (existing == null || rendered == null) return false
        return existing.amount == rendered.amount && existing.isSimilar(rendered)
    }
}

class GuiInventoryHolder(
    val holderId: UUID = UUID.randomUUID(),
) : InventoryHolder {
    var inventoryRef: Inventory? = null

    override fun getInventory(): Inventory = requireNotNull(inventoryRef) {
        "Inventory not assigned yet for holder $holderId"
    }
}

