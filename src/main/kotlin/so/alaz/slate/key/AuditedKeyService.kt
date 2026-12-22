package so.alaz.slate.key

import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import org.bukkit.entity.Player
import so.alaz.slate.config.InventoryFull
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.storage.KeyGiveRecord
import so.alaz.slate.storage.KeyGiveSource
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.LogUtil

/**
 * The [KeyService] that `SlateAPI.keyService()` gives other plugins: [keys], with each key give written as a
 * [KeyGiveRecord] of [KeyGiveSource.API] on the server [serverId], which `/slate audit` lists.
 *
 * [giveVirtualKeys] credits the keys and writes the record in one transaction through [StorageService.recordKeyGive].
 * [givePhysicalKeys] and [deliverPhysicalKeys] write the record after the keys are given, of the keys put in the
 * inventory or dropped; a record that cannot be written is logged, and the keys stay given. Every other call is that
 * of [keys].
 */
internal class AuditedKeyService(
    private val keys: KeyService,
    private val storage: StorageService,
    private val serverId: String,
) : KeyService by keys {
    override suspend fun giveVirtualKeys(uuid: UUID, crateId: String, amount: Int, silent: Boolean) {
        if (amount <= 0) {
            keys.giveVirtualKeys(uuid, crateId, amount, silent)
            return
        }
        storage.recordKeyGive(record(uuid, null, crateId, KeyType.Virtual, amount).copy(virtual = amount))
    }

    override suspend fun givePhysicalKeys(player: Player, crate: CrateDefinition, amount: Int): Int {
        val given = keys.givePhysicalKeys(player, crate, amount)
        recordPhysical(record(player.uniqueId, player.name, crate.id, KeyType.Physical, given).copy(placed = given))
        return given
    }

    override suspend fun deliverPhysicalKeys(
        player: Player,
        crate: CrateDefinition,
        amount: Int,
        inventoryFull: InventoryFull,
    ): PhysicalKeyDelivery {
        val delivered = keys.deliverPhysicalKeys(player, crate, amount, inventoryFull)
        recordPhysical(
            record(player.uniqueId, player.name, crate.id, KeyType.Physical, delivered.given + delivered.dropped).copy(
                placed = delivered.given,
                dropped = delivered.dropped,
                droppedAt = delivered.droppedAt,
            ),
        )
        return delivered
    }

    /** Writes [record] of physical keys that were given, when it gave any, and logs a failure. */
    private suspend fun recordPhysical(record: KeyGiveRecord) {
        if (record.amount <= 0) return
        try {
            storage.recordKeyGive(record)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            LogUtil.error(
                "storage",
                "Could not write the give of ${record.amount} physical key(s) of crate '${record.crateId}' to " +
                    "${record.playerName} (${record.uuid}) by another plugin for /slate audit; the keys were given",
                failure,
            )
        }
    }

    private fun record(uuid: UUID, playerName: String?, crateId: String, keyType: KeyType, amount: Int) =
        KeyGiveRecord(uuid, playerName, crateId, keyType, amount, KeyGiveSource.API, serverId = serverId)
}
