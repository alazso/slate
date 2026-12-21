package so.alaz.slate.key

import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import so.alaz.slate.config.InventoryFull
import so.alaz.slate.crate.CrateConfigException
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.OwnerText
import so.alaz.slate.storage.KeyDelivery
import so.alaz.slate.storage.KeyGiveRecord
import so.alaz.slate.storage.KeyGiveSource
import so.alaz.slate.storage.QueuedKeyGive
import so.alaz.slate.storage.ServerIdentity
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.CustomItemPlugin
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.TaskGate

/** What [KeyGives.givePhysical] did. */
sealed interface PhysicalGive {
    /** The keys arrived as [delivery] says, with [PhysicalKeyDelivery.virtual] credited as virtual keys. */
    data class Delivered(val delivery: PhysicalKeyDelivery) : PhysicalGive

    /**
     * The give is queued and delivered once the player is online, and, when [waitingFor] is not null, once that item
     * plugin has loaded its items.
     */
    data class Queued(val waitingFor: CustomItemPlugin?) : PhysicalGive

    /** The store transaction of the give already gave keys of the crate to the player, so nothing was given. */
    data object Repeated : PhysicalGive
}

/**
 * Gives keys to players and tells each player what arrived, unless the give is silent: [notify] sends the message
 * under a key of [MessageKeys] to a player and may be called on any thread.
 *
 * A physical give to an online player puts the keys in the inventory, and the keys that do not fit are dropped at the
 * player's feet or credited as virtual keys, as [inventoryFull] says. A physical give to an offline player, to one
 * whose thread takes no task, or whose key item plugin is still loading its items, is stored as a [QueuedKeyGive]. A
 * delivery of the queued gives of a player runs when the player joins, when the give is queued while the player is
 * online, and for every online player through [deliverOnline], which Slate runs once an item plugin has loaded its
 * items. A give queued for an item plugin that has loaded its items meanwhile is delivered at once. A delivery takes
 * the player's rows under a claim id of [identity] through [StorageService.takeQueuedKeyGives], so a row is delivered
 * by one delivery, also on another server sharing the database. It gives each row on the player's thread, then removes the row and credits the keys
 * that did not fit as virtual keys in one transaction through [StorageService.settleQueuedKeyGive], whether the keys
 * went into the inventory, to the ground or to virtual keys. A row whose give gave nothing, because the player's
 * thread took no task, the crate is not loaded or its key cannot be built yet, is given back to the queue. A row
 * whose give failed in another way, or whose removal failed, stays held, is never given again on its own, and is
 * listed by `/slate audit` once it has been held for long, since its keys may have arrived.
 *
 * Each give that gives or queues keys writes a [KeyGiveRecord] of what ran it and where the keys went, which
 * `/slate audit` lists: a virtual give and a queued give in the transaction that credits or queues the keys, a
 * delivered queued give in the transaction that removes its row, and a physical give to an online player in the
 * transaction that credits the keys that did not fit as virtual keys, after the keys are given.
 *
 * Thread-safe.
 */
internal class KeyGives(
    private val scope: CoroutineScope,
    private val keyService: KeyService,
    private val storage: StorageService,
    private val identity: ServerIdentity,
    private val crates: (String) -> CrateDefinition?,
    private val onlinePlayer: (UUID) -> Player?,
    private val onlinePlayers: () -> Collection<Player>,
    private val inventoryFull: () -> InventoryFull,
    private val loading: (CustomItemPlugin) -> Boolean,
    private val notify: (Player, String, Map<String, Any?>) -> Unit,
) : Listener {
    private val deliveries = TaskGate()
    private val keyDeliveries = KeyDeliveries(storage)

    /** The server id each [KeyGiveRecord] of this server records. */
    val serverId: String
        get() = identity.serverId

    /**
     * Gives [amount] virtual keys of [crate] to the player [playerId], named [playerName], recorded as a give by
     * [source], and tells the player unless [silent]. With [delivery], the give is recorded through
     * [StorageService.recordKeyDelivery] in the transaction that credits the keys, and gives nothing when the delivery
     * is already recorded. Returns whether the keys were given.
     */
    suspend fun giveVirtual(
        playerId: UUID,
        playerName: String?,
        crate: CrateDefinition,
        amount: Int,
        silent: Boolean,
        source: KeyGiveSource,
        delivery: KeyDelivery? = null,
    ): Boolean {
        val record = record(playerId, playerName, crate.id, KeyType.Virtual, amount, source, delivery?.transactionId)
            .copy(virtual = amount)
        if (delivery == null) {
            storage.recordKeyGive(record)
        } else if (!storage.recordKeyDelivery(delivery, creditVirtualKeys = true, give = record)) {
            return false
        }
        notifyVirtual(playerId, crate, amount, silent)
        return true
    }

    /**
     * Gives [amount] physical keys of [crate] to the online [player], recorded as a give by [source], and tells the
     * player what arrived unless [silent]. With [delivery], the give is first recorded through
     * [KeyDeliveries.givePhysical] and gives nothing when the delivery is already recorded. When the player's thread
     * takes no task or the key item plugin is still loading its items, the give is queued instead, under the same
     * record.
     *
     * @throws CrateConfigException having given nothing, when the key cannot be built for another reason
     */
    suspend fun givePhysical(
        player: Player,
        crate: CrateDefinition,
        amount: Int,
        silent: Boolean,
        source: KeyGiveSource,
        delivery: KeyDelivery? = null,
    ): PhysicalGive {
        if (delivery == null) return giveOrQueue(player, crate, amount, silent, source, null)
        return keyDeliveries.givePhysical(delivery) {
            giveOrQueue(player, crate, amount, silent, source, delivery.transactionId)
        } ?: PhysicalGive.Repeated
    }

    /**
     * Gives as [givePhysical] does, for a [delivery] the caller has already recorded, such as through
     * [StorageService.recordKeyDeliveries], or without a store transaction when [delivery] is null. Never returns
     * [PhysicalGive.Repeated]. A give that gave nothing removes the record, as [KeyDeliveries.giveRecorded] says.
     *
     * @throws CrateConfigException having given nothing, when the key cannot be built for another reason
     */
    suspend fun giveRecordedPhysical(
        player: Player,
        crate: CrateDefinition,
        amount: Int,
        silent: Boolean,
        source: KeyGiveSource,
        delivery: KeyDelivery?,
    ): PhysicalGive {
        if (delivery == null) return giveOrQueue(player, crate, amount, silent, source, null)
        return keyDeliveries.giveRecorded(delivery) {
            giveOrQueue(player, crate, amount, silent, source, delivery.transactionId)
        }
    }

    /**
     * Queues a give of [amount] physical keys of [crate] to the player [playerId], named [playerName], delivered when
     * the player is online, and recorded as a give by [source]. With [delivery], the give is recorded in the same
     * transaction and queued only when the delivery is not recorded yet. Returns whether the give was queued. When the
     * player is online, the queued gives are delivered at once.
     */
    suspend fun queue(
        playerId: UUID,
        playerName: String,
        crate: CrateDefinition,
        amount: Int,
        silent: Boolean,
        source: KeyGiveSource,
        delivery: KeyDelivery? = null,
    ): Boolean {
        val give = QueuedKeyGive(playerId, playerName, crate.id, amount, silent, delivery?.transactionId)
        val record = record(playerId, playerName, crate.id, KeyType.Physical, amount, source, delivery?.transactionId)
            .copy(queued = amount)
        if (!storage.queueKeyGive(give, delivery, record)) return false
        LogUtil.info("Queued $amount physical key(s) of crate '${crate.id}' for $playerName ($playerId)")
        onlinePlayer(playerId)?.let(::deliverQueued)
        return true
    }

    /** Tells the online player [playerId] that [amount] virtual keys of [crate] arrived, unless [silent]. */
    fun notifyVirtual(playerId: UUID, crate: CrateDefinition, amount: Int, silent: Boolean) {
        if (silent || amount <= 0) return
        val player = onlinePlayer(playerId) ?: return
        notify(player, MessageKeys.KEYS_VIRTUAL_RECEIVED, values(crate, amount))
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        deliverQueued(event.player)
    }

    /** Delivers the queued gives of every online player, each in a coroutine of the scope. */
    fun deliverOnline() {
        onlinePlayers().forEach(::deliverQueued)
    }

    /** Delivers the queued gives of [player] in a coroutine of the scope. Does nothing once [close] has begun. */
    fun deliverQueued(player: Player) {
        if (!deliveries.enter()) return
        val exited = AtomicBoolean()
        val exit = { if (exited.compareAndSet(false, true)) deliveries.exit() }
        // The completion handler exits for a coroutine cancelled before its body started.
        scope.launch {
            try {
                deliver(player)
            } finally {
                exit()
            }
        }.invokeOnCompletion { exit() }
    }

    /**
     * Runs [give], a batch of a [KeyGiveAll], so that [close] waits for it, and returns true. Returns false without
     * running it once [close] has begun.
     */
    suspend fun whileOpen(give: suspend () -> Unit): Boolean {
        if (!deliveries.enter()) return false
        try {
            give()
        } finally {
            deliveries.exit()
        }
        return true
    }

    /**
     * Refuses every later delivery and give-all batch, then waits up to [wait] for the running ones to end. Returns
     * how many are still running: 0 once all have ended. Slate calls this while it disables, after the scheduler has
     * closed and before storage closes, so a running delivery gives its rows back or removes them, and a running
     * give-all batch records its keys.
     */
    fun close(wait: Duration): Int = deliveries.close(wait)

    private suspend fun giveOrQueue(
        player: Player,
        crate: CrateDefinition,
        amount: Int,
        silent: Boolean,
        source: KeyGiveSource,
        transactionId: String?,
    ): PhysicalGive {
        val record = record(player.uniqueId, player.name, crate.id, KeyType.Physical, amount, source, transactionId)
        val queued = QueuedKeyGive(player.uniqueId, player.name, crate.id, amount, silent, transactionId)
        val delivered = try {
            keyService.deliverPhysicalKeys(player, crate, amount, inventoryFull())
        } catch (_: EntityUnavailableException) {
            return queueRecorded(queued, record.copy(queued = amount), null)
        } catch (loading: ItemPluginLoadingException) {
            return queueRecorded(queued, record.copy(queued = amount), loading.plugin)
        }
        val credited = recordDelivered(record.landed(delivered), player.name, crate)
        if (!silent) tell(player, crate, delivered, credited)
        if (!credited) {
            throw IllegalStateException(
                "${delivered.virtual} key(s) that did not fit were not credited as virtual keys; the console names the command",
            )
        }
        return PhysicalGive.Delivered(delivered)
    }

    /**
     * Queues [give] with its [record], whose store transaction, if any, [KeyDeliveries.givePhysical] has already
     * recorded. A failure to queue is thrown as [KeysNotGivenException], so that record is removed.
     */
    private suspend fun queueRecorded(give: QueuedKeyGive, record: KeyGiveRecord, waitingFor: CustomItemPlugin?): PhysicalGive {
        try {
            storage.queueKeyGive(give, record = record)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            throw KeysNotGivenException("the give could not be queued: ${failure.message}").apply { initCause(failure) }
        }
        val reason = waitingFor?.let { " until ${it.plugin()} has loaded its items" } ?: ""
        LogUtil.info("Queued ${give.amount} physical key(s) of crate '${give.crateId}' for ${give.playerName}$reason")
        if (waitingFor == null || !loading(waitingFor)) onlinePlayer(give.uuid)?.let(::deliverQueued)
        return PhysicalGive.Queued(waitingFor)
    }

    /**
     * Writes [record] of a give that gave its keys and credits its [KeyGiveRecord.virtual] virtual keys of [crate] in
     * one transaction. Returns false, having logged the command that gives them again, when that fails with virtual
     * keys to credit, and true, having logged the failure, when it fails with none.
     */
    private suspend fun recordDelivered(record: KeyGiveRecord, playerName: String, crate: CrateDefinition): Boolean {
        return try {
            storage.recordKeyGive(record)
            true
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            if (record.virtual > 0) {
                LogUtil.error("keys", notCreditedMessage(playerName, record.uuid, crate.id, record.virtual), failure)
                false
            } else {
                LogUtil.error(
                    "storage",
                    "Could not write the give of ${record.amount} physical key(s) of crate '${crate.id}' to $playerName " +
                        "(${record.uuid}) for /slate audit; the keys were given",
                    failure,
                )
                true
            }
        }
    }

    /**
     * A record of a give by [source] on this server of [amount] keys of [keyType] of [crateId] to [playerId], named
     * [playerName], with the store transaction [transactionId], that has not given any key yet.
     */
    private fun record(
        playerId: UUID,
        playerName: String?,
        crateId: String,
        keyType: KeyType,
        amount: Int,
        source: KeyGiveSource,
        transactionId: String?,
    ) = KeyGiveRecord(playerId, playerName, crateId, keyType, amount, source, transactionId, serverId = identity.serverId)

    /** This record with the keys of [delivered] placed, dropped and credited as virtual keys. */
    private fun KeyGiveRecord.landed(delivered: PhysicalKeyDelivery) = copy(
        placed = delivered.given,
        dropped = delivered.dropped,
        droppedAt = delivered.droppedAt,
        virtual = delivered.virtual,
    )

    private suspend fun deliver(player: Player) {
        val playerId = player.uniqueId
        val claimId = identity.newClaimId()
        val taken = try {
            if (!storage.hasQueuedKeyGives(playerId)) return
            storage.takeQueuedKeyGives(playerId, claimId, identity.serverId)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            LogUtil.error("keys", "Could not read the queued physical key gives of ${player.name} ($playerId)", failure)
            return
        }
        for ((index, give) in taken.withIndex()) {
            val next = try {
                deliverOne(player, give, claimId)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { taken.drop(index + 1).forEach { release(it, claimId) } }
                throw cancelled
            }
            if (!next) {
                withContext(NonCancellable) { taken.drop(index + 1).forEach { release(it, claimId) } }
                return
            }
        }
    }

    /**
     * Delivers the queued [give] held by [claimId] to [player]. Returns false when the player's thread took no task,
     * so the rows after it are given back too.
     */
    private suspend fun deliverOne(player: Player, give: QueuedKeyGive, claimId: String): Boolean {
        val crate = crates(give.crateId)
        if (crate == null) {
            LogUtil.warn(
                "Queued physical key(s) of crate '${give.crateId}' for ${give.playerName} were not given: the crate is " +
                    "not loaded. They stay queued",
            )
            release(give, claimId)
            return true
        }
        val delivered = try {
            keyService.deliverPhysicalKeys(player, crate, give.amount, inventoryFull())
        } catch (_: EntityUnavailableException) {
            release(give, claimId)
            return false
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { release(give, claimId) }
            throw cancelled
        } catch (loading: ItemPluginLoadingException) {
            LogUtil.info(
                "Queued physical key(s) of crate '${crate.id}' for ${give.playerName} wait until " +
                    "${loading.plugin.plugin()} has loaded its items",
            )
            release(give, claimId)
            return true
        } catch (refused: CrateConfigException) {
            LogUtil.warn(
                "Queued physical key(s) of crate '${crate.id}' for ${give.playerName} were not given: " +
                    "${refused.message}. They stay queued",
            )
            release(give, claimId)
            return true
        } catch (failure: Exception) {
            LogUtil.error(
                "keys",
                "Giving ${give.amount} queued physical key(s) of crate '${crate.id}' to ${give.playerName} " +
                    "(${give.uuid}) failed and may have given some; the give is not run again and /slate audit lists it",
                failure,
            )
            return true
        }
        val record = record(
            give.uuid,
            give.playerName,
            give.crateId,
            KeyType.Physical,
            give.amount,
            KeyGiveSource.OFFLINE_DELIVERY,
            give.transactionId,
        ).landed(delivered)
        val settled = try {
            storage.settleQueuedKeyGive(give.id, claimId, delivered.virtual, record)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            LogUtil.error("keys", settleFailedMessage(give, delivered), failure)
            false
        }
        if (!settled) LogUtil.error(settleFailedMessage(give, delivered))
        if (!give.silent) tell(player, crate, delivered, credited = settled)
        return true
    }

    private fun settleFailedMessage(give: QueuedKeyGive, delivered: PhysicalKeyDelivery): String {
        val base = "The queued give of ${give.amount} physical key(s) of crate '${give.crateId}' to ${give.playerName} " +
            "(${give.uuid}) was given and its row could not be removed, so it is not run again and /slate audit lists it"
        return if (delivered.virtual > 0) "$base. ${notCreditedMessage(give.playerName, give.uuid, give.crateId, delivered.virtual)}" else base
    }

    /** Gives the row of [give] back to the queue, logging a failure, after which the row stays held. */
    private suspend fun release(give: QueuedKeyGive, claimId: String) {
        try {
            storage.releaseQueuedKeyGive(give.id, claimId)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            LogUtil.error(
                "keys",
                "Could not give the queued physical key(s) of crate '${give.crateId}' for ${give.playerName} " +
                    "(${give.uuid}) back to the queue; /slate audit lists them",
                failure,
            )
        }
    }

    /**
     * Tells [player] what of a give of keys of [crate] arrived: the keys put in the inventory, those dropped and, when
     * [credited], those credited as virtual keys.
     */
    private fun tell(player: Player, crate: CrateDefinition, delivered: PhysicalKeyDelivery, credited: Boolean) {
        if (delivered.given > 0) notify(player, MessageKeys.KEYS_PHYSICAL_RECEIVED, values(crate, delivered.given))
        if (delivered.dropped > 0) notify(player, MessageKeys.KEYS_PHYSICAL_DROPPED, values(crate, delivered.dropped))
        if (credited && delivered.virtual > 0) {
            notify(player, MessageKeys.KEYS_OVERFLOW_VIRTUAL, values(crate, delivered.virtual))
        }
    }

    private fun values(crate: CrateDefinition, amount: Int): Map<String, Any?> =
        mapOf("amount" to amount, "crate" to OwnerText(crate.name), "crate_id" to crate.id)

    private fun notCreditedMessage(playerName: String, playerId: UUID, crateId: String, amount: Int): String =
        "$amount physical key(s) of crate '$crateId' that did not fit in the inventory of $playerName ($playerId) " +
            "were not credited as virtual keys; give them with /slate key give $playerId $crateId $amount --virtual"
}
