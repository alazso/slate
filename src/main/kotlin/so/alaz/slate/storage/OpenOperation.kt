package so.alaz.slate.storage

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import so.alaz.slate.key.KeyType

/**
 * How far an opening got. An opening moves through the states in this order: [CREATED] (a physical key is being
 * removed), [KEY_CONSUMED], [CHARGING] and back to [KEY_CONSUMED] when it has a cost, then [PRIZE_SELECTED], and ends
 * [DELIVERED], [RECOVERABLE] or, refunded, [FAILED], passing [REFUNDING] when the refund moves money or physical keys.
 * These five are [UNFINISHED]. Startup recovery ends a receipt its own server left in one of them.
 */
enum class OpenOperationState {
    /** The removal of a physical key started and is not recorded as done. A refused opening never holds it. */
    CREATED,

    /** The key was taken, and the cost charged when [OpenOperation.amountCharged] is above 0. */
    KEY_CONSUMED,

    /** The key was taken and the withdraw of the cost started and is not recorded as done. */
    CHARGING,

    /** The prize was selected, and [OpenOperation.deliverySteps] holds how far each step of its delivery got. */
    PRIZE_SELECTED,

    /** Every step of the delivery is confirmed. */
    DELIVERED,

    /** Refused, or refunded once the key was taken. */
    FAILED,

    /** The delivery ended with a step pending, failed or of unknown outcome. */
    RECOVERABLE,

    /**
     * A refund that moves money or gives physical keys back started and is not recorded as done. Virtual keys of the
     * refund are credited when the receipt enters this state.
     */
    REFUNDING,

    /**
     * Startup recovery found a step whose outcome it cannot know, such as a physical key removal or a withdraw that
     * started and is not recorded as done. It is never run again or refunded automatically; `/slate audit`
     * lists it for staff.
     */
    UNKNOWN,
    ;

    companion object {
        /** The states of a receipt an opening passes through before it ends. */
        val UNFINISHED: Set<OpenOperationState> = setOf(CREATED, KEY_CONSUMED, CHARGING, REFUNDING, PRIZE_SELECTED)
    }
}

/**
 * The receipt of one opening, stored under the UUID [operationId] with the request id [requestId], which no other
 * receipt has. Receipts written before Slate 0.8.0 hold null in each field from [playerName] on, and a receipt of
 * Slate 0.7.0 or earlier without a request id, or with one another receipt shared, holds `legacy:` followed by its
 * operation id.
 *
 * [keysDebited] is the number of keys the opening took. [amountCharged] is the total of its currency costs charged
 * through the economy, in major units at the 4 decimal places of a money column. [pityBefore] and [pityAfter] are the
 * pity count of the player on the crate before the opening counted and once the opening ended, null on a crate without
 * pity. [rollSeed], [rollValue] and [effectiveChance] are those of the prize selection, and [selectorVersion] the
 * version of the selection algorithm. [contentHash] is the hash of the crate file the opening read. [prizeSnapshot] is
 * what the selected prize gives, with each item as its definition, or null on an empty roll and on a receipt written
 * before Slate 0.8.0. [serverId] is the [ServerIdentity.serverId] of the server that wrote the receipt, which alone
 * ends it at startup, or null on a receipt written before Slate 0.8.0 or by a writer that names no server.
 */
data class OpenOperation(
    val operationId: String,
    val requestId: String?,
    val uuid: UUID,
    val crateId: String,
    val keyType: KeyType,
    val state: OpenOperationState,
    val prizeId: String?,
    val errorMessage: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val playerName: String? = null,
    val contentHash: String? = null,
    val selectorVersion: Int? = null,
    val keysDebited: Int? = null,
    val amountCharged: BigDecimal? = null,
    val pityBefore: Int? = null,
    val pityAfter: Int? = null,
    val limitReservations: List<LimitReservation> = emptyList(),
    val rollValue: Double? = null,
    val rollSeed: Long? = null,
    val effectiveChance: Double? = null,
    val deliverySteps: List<DeliveryStep> = emptyList(),
    val prizeSnapshot: PrizeSnapshot? = null,
    val serverId: String? = null,
)

/**
 * The first write of a receipt: the receipt in [state] with its first step [step], and [errorMessage] for a receipt
 * that starts failed. Its [OpenOperation.amountCharged] starts at 0. [serverId] is the [ServerIdentity.serverId] of the
 * server that runs the opening; startup recovery never ends a receipt written without one.
 */
data class OpenOperationCreate(
    val operationId: String,
    val requestId: String,
    val uuid: UUID,
    val playerName: String,
    val crateId: String,
    val keyType: KeyType,
    val contentHash: String?,
    val selectorVersion: Int,
    val keysDebited: Int,
    val limitReservations: List<LimitReservation>,
    val state: OpenOperationState,
    val step: String,
    val errorMessage: String? = null,
    val serverId: String? = null,
)

/** Fields of a receipt to set. A null field keeps the value stored. */
data class OpenReceiptUpdate(
    val amountCharged: BigDecimal? = null,
    val pityBefore: Int? = null,
    val pityAfter: Int? = null,
    val rollValue: Double? = null,
    val rollSeed: Long? = null,
    val effectiveChance: Double? = null,
    val deliverySteps: List<DeliveryStep>? = null,
    val prizeSnapshot: PrizeSnapshot? = null,
)

/**
 * A move of a receipt to the state [to], written in one transaction with what it records. [step], when set, is added
 * as a step of the receipt. [prizeId] and [errorMessage], when set, replace the stored values, and [update] sets its
 * fields. [creditVirtualKeys] virtual keys of the receipt's crate are added to the receipt's player, [openLog] is
 * added to the open log and [pending] is added as a pending prize of the receipt's player that names the receipt.
 *
 * [stepStatuses], when not empty, sets the status of the delivery steps at its positions in the steps read under the
 * lock, so a step another writer changed since keeps that change, and the receipt then moves to
 * [OpenOperationState.DELIVERED] instead of [to] when every step is confirmed. It cannot be set together with the
 * delivery steps of [update].
 *
 * [unchangedFrom], when set, is the receipt as the writer read it before it decided on this move: the move is written
 * only when the receipt read under the lock still holds its delivery steps and amount charged.
 */
data class OpenTransition(
    val to: OpenOperationState,
    val step: String? = null,
    val prizeId: String? = null,
    val errorMessage: String? = null,
    val update: OpenReceiptUpdate = OpenReceiptUpdate(),
    val creditVirtualKeys: Int = 0,
    val openLog: OpenLogEntry? = null,
    val pending: PrizeSnapshot? = null,
    val stepStatuses: Map<Int, DeliveryStepStatus> = emptyMap(),
    val unchangedFrom: OpenOperation? = null,
) {
    init {
        require(stepStatuses.isEmpty() || update.deliverySteps == null) { "stepStatuses and update.deliverySteps are both set" }
    }
}

/** One row of the open log: the prize [prizeId] named [prizeName], won with a key of [keyType]. */
data class OpenLogEntry(val prizeId: String, val prizeName: String, val keyType: KeyType)

/**
 * A conditional write of the receipt [operationId] found it in the state [actual], or found no receipt when null,
 * instead of one of [expected], as when startup recovery or another server ended it, or found it changed since the
 * writer read it when [changed] is true, as when another server is still running the opening. Nothing was written.
 */
class OpenOperationMovedException(
    val operationId: String,
    val expected: Set<OpenOperationState>,
    val actual: OpenOperationState?,
    val changed: Boolean = false,
) : IllegalStateException(
    if (changed) {
        "Open operation $operationId changed in state $actual since it was read"
    } else {
        "Open operation $operationId is ${actual ?: "not stored"}, not one of $expected"
    },
)

/**
 * The commit of a write of the receipt [operationId] failed, and whether it was written is not known. On SQLite the
 * write is read back instead, so this is thrown only on MySQL, MariaDB and PostgreSQL. The write is never run again;
 * startup recovery ends the receipt from what is stored.
 */
class OpenOperationUnknownException(val operationId: String, cause: Throwable) :
    IllegalStateException("Whether the write of open operation $operationId was stored is not known", cause)

/** A limit an opening counted against: [used] of [max] were used before the opening. */
data class LimitReservation(
    val limit: String,
    val used: Int,
    val max: Int,
) {
    companion object {
        /** The limit `max-pulls` of a crate file. */
        const val MAX_PULLS = "max-pulls"
    }
}

/** How far a delivery step got. */
enum class DeliveryStepStatus {
    /**
     * Not started. Startup recovery keeps a planned item, messages, broadcast or command pending, and pays a planned
     * grant.
     */
    PLANNED,

    /** Started, and not known to have ended. Never run again. */
    ATTEMPTED,

    /** Done. */
    CONFIRMED,

    /** Not done, and queued as a pending prize the player claims. */
    PENDING,

    /** Not done, and not queued. */
    FAILED,
}

/**
 * One step of the delivery of a prize: of [type], such as [ITEM] or [COMMAND], with [detail] naming what it moves.
 */
data class DeliveryStep(
    val type: String,
    val status: DeliveryStepStatus,
    val detail: String? = null,
) {
    companion object {
        /**
         * Gives one item of the prize. The detail names the item and, once it is given, how many: an item given in part
         * has a confirmed step for what was given and a pending step for the rest.
         */
        const val ITEM = "item"

        /** Runs one reward command, whose text is the detail. */
        const val COMMAND = "command"

        /** Sends the messages of the prize to the player. */
        const val MESSAGES = "messages"

        /** Sends the broadcast of the prize to every player online and the console. */
        const val BROADCAST = "broadcast"

        /** Deposits one currency grant, whose amount is the detail. */
        const val CURRENCY_GRANT = "currency_grant"
    }
}

/** The JSON text the receipt columns `limit_reservations` and `delivery_steps` hold. */
internal object ReceiptJson {
    fun reservations(values: List<LimitReservation>): String = JsonArray().apply {
        values.forEach { reservation ->
            add(
                JsonObject().apply {
                    addProperty("limit", reservation.limit)
                    addProperty("used", reservation.used)
                    addProperty("max", reservation.max)
                },
            )
        }
    }.toString()

    fun reservations(text: String?): List<LimitReservation> = objects(text).map {
        LimitReservation(it.get("limit").asString, it.get("used").asInt, it.get("max").asInt)
    }

    fun steps(values: List<DeliveryStep>): String = JsonArray().apply {
        values.forEach { step ->
            add(
                JsonObject().apply {
                    addProperty("type", step.type)
                    addProperty("status", step.status.name)
                    step.detail?.let { addProperty("detail", it) }
                },
            )
        }
    }.toString()

    fun steps(text: String?): List<DeliveryStep> = objects(text).map {
        DeliveryStep(
            type = it.get("type").asString,
            status = DeliveryStepStatus.valueOf(it.get("status").asString),
            detail = it.get("detail")?.takeUnless { detail -> detail.isJsonNull }?.asString,
        )
    }

    private fun objects(text: String?): List<JsonObject> {
        if (text.isNullOrBlank()) return emptyList()
        return JsonParser.parseString(text).asJsonArray.map { it.asJsonObject }
    }
}

data class OpenHistoryEntry(
    val crateId: String,
    val prizeId: String,
    val prizeName: String,
    val keyType: KeyType,
    val openedAt: Instant,
)

data class GlobalOpenHistoryEntry(
    val uuid: UUID,
    val crateId: String,
    val prizeId: String,
    val prizeName: String,
    val keyType: KeyType,
    val openedAt: Instant,
)
