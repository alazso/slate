package so.alaz.slate.key

import java.util.UUID
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import so.alaz.slate.crate.CrateDefinition

/**
 * Virtual and physical crate keys. The suspending calls on physical keys ([countKeys], [hasKey] and [consumeKey] with
 * [KeyType.Physical], [givePhysicalKeys], [takePhysicalKeys] and [resetPhysicalKeys]) run on the region thread that owns
 * the player, and throw `so.alaz.taffy.platform.EntityUnavailableException`, relocated under `so.alaz.slate.libs.taffy`
 * in the plugin jar, having changed nothing, when that thread takes no task: the player is offline, has left and
 * rejoined, or Slate is disabling.
 */
interface KeyService {
    suspend fun countKeys(player: Player, crate: CrateDefinition, type: KeyType): Int

    /**
     * The number of physical keys of [crate] in the inventory of [player], read on the calling thread. Call on the
     * thread that owns [player].
     */
    fun countPhysicalKeys(player: Player, crate: CrateDefinition): Int

    suspend fun hasKey(player: Player, crate: CrateDefinition, type: KeyType): Boolean
    suspend fun consumeKey(player: Player, crate: CrateDefinition, type: KeyType): Boolean
    suspend fun givePhysicalKeys(player: Player, crate: CrateDefinition, amount: Int): Int
    suspend fun takePhysicalKeys(player: Player, crate: CrateDefinition, amount: Int): Int
    suspend fun resetPhysicalKeys(player: Player, crate: CrateDefinition): Int
    suspend fun getVirtualKeys(uuid: UUID, crateId: String): Int
    suspend fun giveVirtualKeys(uuid: UUID, crateId: String, amount: Int, silent: Boolean = false)
    suspend fun takeVirtualKeys(uuid: UUID, crateId: String, amount: Int)
    suspend fun setVirtualKeys(uuid: UUID, crateId: String, amount: Int)
    fun isKey(item: ItemStack): Boolean
    fun getCrateForKey(item: ItemStack): CrateDefinition?
}
