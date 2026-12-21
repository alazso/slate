package so.alaz.slate.key

import so.alaz.slate.crate.CrateConfigException
import so.alaz.slate.storage.KeyDelivery
import so.alaz.slate.storage.StorageService
import so.alaz.taffy.platform.EntityUnavailableException

/** A physical key give that gave no key, such as one to an offline player whose give could not be held. */
class KeysNotGivenException(message: String) : IllegalStateException(message)

/**
 * Key gives that a store runs with a transaction id. Each is recorded through [StorageService.recordKeyDelivery] under
 * its transaction id, player and crate, and a give whose delivery is already recorded gives nothing, so a store that
 * runs the same command again, on this server or another sharing the database, credits once.
 */
class KeyDeliveries(private val storage: StorageService) {
    /**
     * Gives the virtual keys of [delivery] in the transaction that records it. Returns false, giving nothing, when the
     * delivery is already recorded.
     */
    suspend fun giveVirtual(delivery: KeyDelivery): Boolean = storage.recordKeyDelivery(delivery, creditVirtualKeys = true)

    /**
     * Records [delivery], then runs [give], which gives its physical keys, and returns what [give] returns. Returns null,
     * running nothing, when the delivery is already recorded.
     *
     * When [give] throws [EntityUnavailableException], [CrateConfigException] or [KeysNotGivenException], which it
     * throws having given no key, the record is removed so the delivery can run again, and the failure is thrown. Any
     * other failure keeps the record, since keys may have been given.
     */
    suspend fun <T : Any> givePhysical(delivery: KeyDelivery, give: suspend () -> T): T? {
        if (!storage.recordKeyDelivery(delivery, creditVirtualKeys = false)) return null
        return giveRecorded(delivery, give)
    }

    /**
     * Runs [give], which gives the physical keys of [delivery], a delivery the caller has recorded, and returns what
     * [give] returns. A failure of [give] removes the record or keeps it as [givePhysical] says.
     */
    suspend fun <T : Any> giveRecorded(delivery: KeyDelivery, give: suspend () -> T): T {
        return try {
            give()
        } catch (notGiven: Exception) {
            if (notGiven is EntityUnavailableException || notGiven is CrateConfigException || notGiven is KeysNotGivenException) {
                try {
                    storage.removeKeyDelivery(delivery.transactionId, delivery.uuid, delivery.crateId)
                } catch (unremoved: Exception) {
                    notGiven.addSuppressed(unremoved)
                }
            }
            throw notGiven
        }
    }
}
