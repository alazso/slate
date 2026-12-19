package so.alaz.slate.storage

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import so.alaz.slate.key.KeyType

enum class OpenOperationState {
    CREATED,
    KEY_CONSUMED,
    PRIZE_SELECTED,
    DELIVERED,
    FAILED,
    RECOVERABLE,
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
 * version of the selection algorithm. [contentHash] is the hash of the crate file the opening read.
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
)

/**
 * The first write of a receipt: the receipt in [state] with its first step [step], and [errorMessage] for a receipt
 * that starts failed. Its [OpenOperation.amountCharged] starts at 0.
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
)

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
    /** Started, and not known to have ended. */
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
