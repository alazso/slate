package so.alaz.slate.key

import java.util.UUID
import java.util.function.Supplier
import kotlinx.coroutines.future.await
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import so.alaz.slate.config.InventoryFull
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.scheduler.runForPlayer
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.ThreadTag

/**
 * Keys through [StorageService] for virtual keys and through the inventory of the player for physical ones. Physical
 * key work runs on the region thread owning the player through [runForPlayer] on [dispatcher], and a suspending
 * physical key call throws [EntityUnavailableException], having changed nothing, when that thread takes no task.
 */
class KeyServiceImpl(
    private val crateManager: CrateManager,
    private val storageService: StorageService,
    private val dispatcher: Dispatcher,
) : KeyService {
    override suspend fun countKeys(player: Player, crate: CrateDefinition, type: KeyType): Int = when (type) {
        KeyType.Physical -> dispatcher.runForPlayer(player) { countPhysicalKeys(player, crate) }
        KeyType.Virtual -> getVirtualKeys(player.uniqueId, crate.id)
    }

    override fun countPhysicalKeys(player: Player, crate: CrateDefinition): Int =
        player.inventory.contents
            .filterNotNull()
            .filter { getCrateForKey(it)?.id == crate.id }
            .sumOf { it.amount }

    override suspend fun hasKey(player: Player, crate: CrateDefinition, type: KeyType): Boolean =
        countKeys(player, crate, type) >= crate.requiredKeys

    override suspend fun consumeKey(player: Player, crate: CrateDefinition, type: KeyType): Boolean = when (type) {
        KeyType.Physical -> dispatcher.runForPlayer(player) {
            val content = player.inventory.contents
            val matchingTotal = content
                .filterNotNull()
                .filter { getCrateForKey(it)?.id == crate.id }
                .sumOf { it.amount }
            if (matchingTotal < crate.requiredKeys) {
                return@runForPlayer false
            }
            var required = crate.requiredKeys
            for (index in content.indices) {
                val item = content[index] ?: continue
                if (getCrateForKey(item)?.id != crate.id) continue
                if (required <= 0) break
                val consume = minOf(required, item.amount)
                item.subtract(consume)
                required -= consume
            }
            required <= 0
        }

        KeyType.Virtual -> storageService.tryConsumeVirtualKeys(player.uniqueId, crate.id, crate.requiredKeys)
    }

    override suspend fun givePhysicalKeys(player: Player, crate: CrateDefinition, amount: Int): Int = dispatcher.runForPlayer(player) {
        if (amount <= 0) return@runForPlayer 0
        val stacks = keyStacks(crate, amount)
        val overflow = player.inventory.addItem(*stacks.toTypedArray())
        val overflowAmount = overflow.values.sumOf { it.amount }
        amount - overflowAmount
    }

    override suspend fun deliverPhysicalKeys(
        player: Player,
        crate: CrateDefinition,
        amount: Int,
        inventoryFull: InventoryFull,
    ): PhysicalKeyDelivery = dispatcher.runForPlayer(player) {
        if (amount <= 0) return@runForPlayer PhysicalKeyDelivery(0, 0, 0)
        val stacks = keyStacks(crate, amount)
        val left = player.inventory.addItem(*stacks.toTypedArray()).values
        val leftAmount = left.sumOf { it.amount }
        var dropped = 0
        var droppedAt: KeyDropLocation? = null
        if (inventoryFull == InventoryFull.DROP && left.isNotEmpty()) {
            val location = player.location
            val world = player.world
            left.forEach { stack ->
                world.dropItem(location, stack)
                dropped += stack.amount
            }
            droppedAt = KeyDropLocation(world.name, location.blockX, location.blockY, location.blockZ)
        }
        try {
            player.saveData()
        } catch (failure: Exception) {
            LogUtil.error("keys", "Could not save the data of ${player.name} after giving physical keys of crate ${crate.id}", failure)
        }
        PhysicalKeyDelivery(
            given = amount - leftAmount,
            dropped = dropped,
            virtual = if (inventoryFull == InventoryFull.VIRTUAL) leftAmount else 0,
            droppedAt = droppedAt,
        )
    }

    /**
     * Builds one physical key item of [crate] and drops it, on the thread that owns [player], or on the global region
     * thread when [player] is null, so a give can tell beforehand whether its key can be built.
     *
     * @throws EntityUnavailableException when the thread of [player] takes no task
     * @throws ItemPluginLoadingException when the item plugin of the key is still loading its items
     * @throws so.alaz.slate.crate.CrateConfigException when the key item cannot be built for any other reason
     */
    internal suspend fun buildKeyItem(player: Player?, crate: CrateDefinition) {
        if (player != null) {
            dispatcher.runForPlayer(player) { KeyItems.mint(crate, 1) }
        } else {
            dispatcher.dispatch(ThreadTag.GLOBAL, Supplier { KeyItems.mint(crate, 1) }).await()
        }
    }

    /** [amount] keys of [crate] in stacks of at most the key item's stack size, all built before any is returned. */
    private fun keyStacks(crate: CrateDefinition, amount: Int): List<ItemStack> {
        val maxStack = KeyItems.mint(crate, 1).type.maxStackSize.coerceAtLeast(1)
        var remaining = amount
        val stacks = mutableListOf<ItemStack>()
        while (remaining > 0) {
            val take = minOf(remaining, maxStack)
            stacks += PhysicalKeyUtil.markAsKey(KeyItems.mint(crate, take), crate)
            remaining -= take
        }
        return stacks
    }

    override suspend fun takePhysicalKeys(player: Player, crate: CrateDefinition, amount: Int): Int = dispatcher.runForPlayer(player) {
        if (amount <= 0) return@runForPlayer 0
        var toRemove = amount
        val contents = player.inventory.contents
        for (index in contents.indices) {
            val item = contents[index] ?: continue
            if (getCrateForKey(item)?.id != crate.id) continue
            if (toRemove <= 0) break
            val remove = minOf(toRemove, item.amount)
            item.subtract(remove)
            toRemove -= remove
        }
        amount - toRemove
    }

    override suspend fun resetPhysicalKeys(player: Player, crate: CrateDefinition): Int = dispatcher.runForPlayer(player) {
        var removed = 0
        val contents = player.inventory.contents
        for (index in contents.indices) {
            val item = contents[index] ?: continue
            if (getCrateForKey(item)?.id != crate.id) continue
            removed += item.amount
            player.inventory.setItem(index, null)
        }
        removed
    }

    override suspend fun getVirtualKeys(uuid: UUID, crateId: String): Int =
        storageService.getVirtualKeys(uuid, crateId)

    override suspend fun giveVirtualKeys(uuid: UUID, crateId: String, amount: Int, silent: Boolean) {
        storageService.addVirtualKeys(uuid, crateId, amount)
        // Service layer stays transport-agnostic; callers decide whether and how to notify players.
    }

    override suspend fun takeVirtualKeys(uuid: UUID, crateId: String, amount: Int) {
        storageService.takeVirtualKeys(uuid, crateId, amount)
    }

    override suspend fun setVirtualKeys(uuid: UUID, crateId: String, amount: Int) {
        storageService.setVirtualKeys(uuid, crateId, amount.coerceAtLeast(0))
    }

    override fun isKey(item: ItemStack): Boolean = PhysicalKeyUtil.keyCrateId(item) != null

    /** Resolves by the crate file name in the key's tag, ignoring case as CrazyCrates does. */
    override fun getCrateForKey(item: ItemStack): CrateDefinition? {
        val crateId = PhysicalKeyUtil.keyCrateId(item) ?: return null
        return crateManager.byId(crateId)
            ?: crateManager.all().firstOrNull { it.id.equals(crateId, ignoreCase = true) }
    }
}
