package so.alaz.slate.key

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.bukkit.entity.Player
import so.alaz.slate.crate.CrateConfigException
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.storage.KeyDelivery
import so.alaz.slate.storage.KeyGiveRecord
import so.alaz.slate.storage.KeyGiveSource
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.EntityUnavailableException

/**
 * What a give of [KeyGiveAll] did for [players] players: [given] got the keys, [queued] get their physical keys when
 * their give is delivered, [repeated] already got keys of the crate from the give's store transaction and got none,
 * and [failed] got none or may have got them, as the console says. [failure] is the message of the first failure
 * that gave no key, or else of the first that may have given some.
 */
data class GiveAllResult(
    val players: Int,
    val given: Int,
    val queued: Int,
    val repeated: Int,
    val failed: Int,
    val failure: String? = null,
)

/**
 * Gives keys of one crate to many players, [batchSize] players at a time, each batch after the one before it ended.
 *
 * The database work of a batch is one transaction through [storage], which runs it on storage's own threads: the
 * virtual keys of every player of the batch and, with a store transaction id, the record of each player's delivery
 * through [StorageService.recordKeyDeliveries], so a player whose delivery is recorded already, also by another
 * server sharing the database, gets nothing. The physical keys of a batch are given through
 * [KeyGives.giveRecordedPhysical], which puts them in each player's inventory in a task on that player's own thread,
 * the players of the batch at the same time.
 *
 * Each player given keys gets a [KeyGiveRecord] with the source [KeyGiveSource.GIVE_ALL], written with the virtual keys
 * of a batch in its transaction, and with the physical keys of a player as [KeyGives] writes them.
 *
 * Each batch runs through [KeyGives.whileOpen], so Slate waits for a running batch while it disables, and the batches
 * not started by then are not run. Once every batch has ended, the console names the players who got no key, so they
 * can be given theirs with `/slate key give`, and the players whose give failed after it may have given some.
 *
 * Call from a coroutine that runs on no server thread. Thread-safe.
 */
internal class KeyGiveAll(
    private val storage: StorageService,
    private val keyGives: KeyGives,
    private val batchSize: Int = BATCH_SIZE,
) {
    init {
        require(batchSize > 0) { "batchSize must be positive" }
    }

    /**
     * Gives [amount] virtual keys of [crate] to each player of [players] and tells each online player that got them,
     * unless [silent]. With [transactionId], a player whose delivery of that transaction and crate is recorded gets
     * nothing. A batch whose transaction fails is counted as failed and logged, and the next batch still runs.
     */
    suspend fun giveVirtual(
        players: Collection<Player>,
        crate: CrateDefinition,
        amount: Int,
        silent: Boolean,
        transactionId: String?,
    ): GiveAllResult {
        val targets = players.distinctBy(Player::getUniqueId)
        val tally = Tally(crate, amount, "virtual")
        eachBatch(targets, tally) { batch ->
            val ids = batch.map(Player::getUniqueId)
            val records = batch.map { player ->
                KeyGiveRecord(
                    player.uniqueId,
                    player.name,
                    crate.id,
                    KeyType.Virtual,
                    amount,
                    KeyGiveSource.GIVE_ALL,
                    transactionId,
                    virtual = amount,
                    serverId = keyGives.serverId,
                )
            }
            val credited = try {
                if (transactionId == null) {
                    storage.addVirtualKeysToEach(ids, crate.id, amount, records)
                    ids
                } else {
                    val deliveries = ids.map { KeyDelivery(transactionId, it, crate.id, amount, KeyType.Virtual) }
                    storage.recordKeyDeliveries(deliveries, creditVirtualKeys = true, gives = records).map(KeyDelivery::uuid)
                }
            } catch (batchFailure: Exception) {
                if (batchFailure is CancellationException) throw batchFailure
                LogUtil.error(
                    "storage",
                    "Giving $amount virtual key(s) of crate '${crate.id}' to a batch of ${batch.size} player(s) failed" +
                        (transactionId?.let { "; running the give again with transaction $it gives them once" } ?: "") +
                        ": ${names(batch)}",
                    batchFailure,
                )
                tally.notGiven(batch, messageOf(batchFailure))
                return@eachBatch
            }
            tally.given += credited.size
            tally.repeated += batch.size - credited.size
            credited.forEach { keyGives.notifyVirtual(it, crate, amount, silent) }
        }
        return tally.finish(targets.size)
    }

    /**
     * Gives [amount] physical keys of [crate] to each player of [players] as [KeyGives.givePhysical] does, telling
     * each what arrived unless [silent]: a player whose thread takes no task or whose key item plugin is still loading
     * is queued. With [transactionId], the deliveries of a batch are recorded in one transaction before any of its keys
     * are given, and a player whose delivery is recorded already gets nothing.
     */
    suspend fun givePhysical(
        players: Collection<Player>,
        crate: CrateDefinition,
        amount: Int,
        silent: Boolean,
        transactionId: String?,
    ): GiveAllResult {
        val targets = players.distinctBy(Player::getUniqueId)
        val tally = Tally(crate, amount, "physical")
        eachBatch(targets, tally) { batch ->
            val gives: List<Pair<Player, KeyDelivery?>> = if (transactionId == null) {
                batch.map { it to null }
            } else {
                val deliveries = batch.associateBy(
                    { player -> player.uniqueId },
                    { player -> KeyDelivery(transactionId, player.uniqueId, crate.id, amount, KeyType.Physical) },
                )
                val recorded = try {
                    storage.recordKeyDeliveries(deliveries.values.toList(), creditVirtualKeys = false).map(KeyDelivery::uuid).toSet()
                } catch (batchFailure: Exception) {
                    if (batchFailure is CancellationException) throw batchFailure
                    LogUtil.error(
                        "storage",
                        "Recording the give of $amount physical key(s) of crate '${crate.id}' to a batch of " +
                            "${batch.size} player(s) with transaction $transactionId failed, so none was given: ${names(batch)}",
                        batchFailure,
                    )
                    tally.notGiven(batch, messageOf(batchFailure))
                    return@eachBatch
                }
                tally.repeated += batch.size - recorded.size
                batch.filter { it.uniqueId in recorded }.map { it to deliveries.getValue(it.uniqueId) }
            }
            val outcomes = coroutineScope {
                gives.map { (player, delivery) ->
                    async { player to giveOne(player, crate, amount, silent, delivery) }
                }.awaitAll()
            }
            outcomes.forEach { (player, outcome) ->
                when (outcome) {
                    is PhysicalOutcome.Given -> when (outcome.give) {
                        is PhysicalGive.Delivered -> tally.given++
                        is PhysicalGive.Queued -> tally.queued++
                        PhysicalGive.Repeated -> tally.repeated++
                    }

                    is PhysicalOutcome.Failed ->
                        if (outcome.nothingGiven) {
                            tally.notGiven(listOf(player), outcome.message)
                        } else {
                            tally.uncertain(player, outcome.message)
                        }
                }
            }
        }
        return tally.finish(targets.size)
    }

    /** Runs [give] for each batch of [targets] in turn, and counts the players of the batches not run as not given. */
    private suspend fun eachBatch(targets: List<Player>, tally: Tally, give: suspend (List<Player>) -> Unit) {
        val batches = targets.chunked(batchSize)
        for ((index, batch) in batches.withIndex()) {
            if (keyGives.whileOpen { give(batch) }) continue
            LogUtil.warn(
                "Slate is disabling, so ${batches.size - index} of ${batches.size} batch(es) of the give-all of " +
                    "${tally.amount} ${tally.type} key(s) of crate '${tally.crate.id}' were not run",
            )
            tally.notGiven(batches.drop(index).flatten(), "Slate disabled before their batch ran")
            return
        }
    }

    private suspend fun giveOne(
        player: Player,
        crate: CrateDefinition,
        amount: Int,
        silent: Boolean,
        delivery: KeyDelivery?,
    ): PhysicalOutcome = try {
        PhysicalOutcome.Given(keyGives.giveRecordedPhysical(player, crate, amount, silent, KeyGiveSource.GIVE_ALL, delivery))
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        val nothingGiven = failure is CrateConfigException || failure is KeysNotGivenException || failure is EntityUnavailableException
        if (!nothingGiven) {
            LogUtil.error(
                "keys",
                "Giving $amount physical key(s) of crate '${crate.id}' to ${player.name} (${player.uniqueId}) failed " +
                    "and may have given some",
                failure,
            )
        }
        PhysicalOutcome.Failed(messageOf(failure), nothingGiven)
    }

    /** The counts of one give-all, and the players it gave no key to or whose give may have given some. */
    private class Tally(val crate: CrateDefinition, val amount: Int, val type: String) {
        var given = 0
        var queued = 0
        var repeated = 0
        private val notGiven = mutableListOf<Player>()
        private var notGivenReason: String? = null
        private val uncertain = mutableListOf<Player>()
        private var uncertainReason: String? = null

        fun notGiven(players: List<Player>, reason: String) {
            notGiven += players
            notGivenReason = notGivenReason ?: reason
        }

        fun uncertain(player: Player, reason: String) {
            uncertain += player
            uncertainReason = uncertainReason ?: reason
        }

        /** Logs the players given no key and those whose give may have given some, and returns the result. */
        fun finish(players: Int): GiveAllResult {
            val what = "$amount $type key(s) of crate '${crate.id}'"
            if (notGiven.isNotEmpty()) {
                LogUtil.warn(
                    "The give-all of $what gave no key to ${notGiven.size} of $players player(s) ($notGivenReason), " +
                        "who can be given them with /slate key give: ${names(notGiven)}",
                )
            }
            if (uncertain.isNotEmpty()) {
                LogUtil.warn(
                    "The give-all of $what failed for ${uncertain.size} of $players player(s) after it may have given " +
                        "them some ($uncertainReason), so check what they hold before giving more: ${names(uncertain)}",
                )
            }
            return GiveAllResult(
                players,
                given,
                queued,
                repeated,
                failed = notGiven.size + uncertain.size,
                failure = notGivenReason ?: uncertainReason,
            )
        }
    }

    private sealed interface PhysicalOutcome {
        data class Given(val give: PhysicalGive) : PhysicalOutcome

        data class Failed(val message: String, val nothingGiven: Boolean) : PhysicalOutcome
    }

    companion object {
        /** How many players a batch holds. */
        const val BATCH_SIZE = 100

        private fun names(players: List<Player>): String = players.joinToString(", ") { it.name }

        private fun messageOf(failure: Exception): String = failure.message ?: failure.javaClass.simpleName
    }
}
