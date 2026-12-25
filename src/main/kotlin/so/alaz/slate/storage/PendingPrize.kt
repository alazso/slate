package so.alaz.slate.storage

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.Instant
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.item.InvalidItemReferenceException
import so.alaz.taffy.platform.ItemBuilder

/**
 * A prize [prizeId] of [crateId] won and not fully delivered, which the player claims.
 *
 * When [snapshot] is set, the claim gives what it holds and reads nothing of the crate. Otherwise the row was written
 * before snapshots, and the claim resolves it against the prize as the crate holds it then: [remaining] is the parts
 * of that prize the claim still gives, or null for a row that Slate 0.7.0 or earlier wrote, which owes every item and
 * reward command of the prize.
 *
 * [operationId] names the receipt of the opening that won the prize, or is null on a row written before pending prizes
 * named one. [outcomeUnknown] is true when a claim gave part of the prize with an unknown outcome and kept the rest
 * pending. [id] is the id of the stored row, and 0 on a pending prize that is not read from storage.
 */
data class PendingPrize(
    val crateId: String,
    val prizeId: String,
    val createdAt: Instant,
    val remaining: PendingParts? = null,
    val snapshot: PrizeSnapshot? = null,
    val operationId: String? = null,
    val outcomeUnknown: Boolean = false,
    val id: Long = 0,
)

/**
 * A part of a pending prize that a claim gives in one task on the player's thread, recording its start before. A claim
 * gives the parts in this order.
 */
enum class ClaimPart {
    /** Every item still owed, followed by `Player#saveData`. */
    ITEMS,

    /** Every message still owed. */
    MESSAGES,

    /** The broadcast still owed. */
    BROADCAST,

    /** The first reward command still owed. */
    COMMAND,
}

/** Whether this pending prize owes nothing. False on a row that Slate 0.7.0 or earlier wrote, which owes the whole prize. */
internal fun PendingPrize.owesNothing(): Boolean = snapshot?.isEmpty() ?: remaining?.isEmpty() ?: false

/**
 * This pending prize split at [part], as startup recovery splits a pending prize whose claim stopped while giving
 * [part]: first what [part] gives of it, then what it owes without [part], with [PendingPrize.outcomeUnknown] set. Null
 * on a row that Slate 0.7.0 or earlier wrote, which holds neither a snapshot nor owed parts.
 */
internal fun PendingPrize.splitAt(part: ClaimPart): Pair<PendingPrize, PendingPrize>? {
    snapshot?.let { owed ->
        val (started, rest) = when (part) {
            ClaimPart.ITEMS -> PrizeSnapshot(items = owed.items) to owed.copy(items = emptyList())
            ClaimPart.MESSAGES -> PrizeSnapshot(messages = owed.messages) to owed.copy(messages = emptyList())
            ClaimPart.BROADCAST -> PrizeSnapshot(broadcast = owed.broadcast) to owed.copy(broadcast = null)
            ClaimPart.COMMAND -> PrizeSnapshot(commands = owed.commands.take(1)) to owed.copy(commands = owed.commands.drop(1))
        }
        return copy(snapshot = started) to copy(snapshot = rest, outcomeUnknown = true)
    }
    val owed = remaining ?: return null
    val (started, rest) = when (part) {
        ClaimPart.ITEMS -> PendingParts(items = owed.items) to owed.copy(items = emptyMap())
        ClaimPart.MESSAGES, ClaimPart.BROADCAST -> PendingParts() to owed
        ClaimPart.COMMAND -> PendingParts(commands = owed.commands.take(1)) to owed.copy(commands = owed.commands.drop(1))
    }
    return copy(remaining = started) to copy(remaining = rest, outcomeUnknown = true)
}

/**
 * What a pending prize gives, taken from the prize when it was won: [items], given in order, then the [messages] of the
 * prize, sent as they were rendered when it was won, then its [broadcast], rendered the same way, or null when it owes
 * none, then the reward [commands], run in order as the prize held them. The placeholders of the player and of
 * PlaceholderAPI in the messages, the broadcast, the commands and the names and lore of the items are filled when
 * they are given, except in a [SnapshotItem.Stack] whose placeholders were filled in before it was stored.
 */
data class PrizeSnapshot(
    val items: List<SnapshotItem> = emptyList(),
    val commands: List<String> = emptyList(),
    val messages: List<String> = emptyList(),
    val broadcast: String? = null,
) {
    /** Whether nothing is owed. */
    fun isEmpty(): Boolean = items.isEmpty() && commands.isEmpty() && messages.isEmpty() && broadcast == null
}

/** One item a [PrizeSnapshot] gives. */
sealed interface SnapshotItem {
    /**
     * [amount] units of the item whose single unit [SnapshotStacks][so.alaz.slate.opening.SnapshotStacks] encoded as
     * [stack]: the Base64 text of the bytes `ItemStack.serializeAsBytes` wrote, which keep every data component and
     * the custom data of item plugins. [filled] is true when the placeholders of its name and lore were filled in
     * before it was stored, so a claim gives it as stored and never fills them in again; when false, a claim fills
     * them in.
     */
    data class Stack(val stack: String, val amount: Int, val filled: Boolean = false) : SnapshotItem

    /**
     * The prize item [item], which could not be built when the prize was won, so a claim builds it: [amount] units of
     * it, or all it builds when null.
     */
    data class Unbuilt(val item: PrizeItem, val amount: Int? = null) : SnapshotItem
}

/**
 * The parts of a prize a pending prize still gives. [items] maps the index of an item in the prize's item list to the
 * number of that item still owed, or to null when all of it is owed. [commands] holds the indexes of the reward
 * commands still to run, in the order they run.
 */
data class PendingParts(
    val items: Map<Int, Int?> = emptyMap(),
    val commands: List<Int> = emptyList(),
) {
    /** Whether nothing is owed. */
    fun isEmpty(): Boolean = items.isEmpty() && commands.isEmpty()

    companion object {
        /** Every item and every reward command of a prize with [itemCount] items and [commandCount] reward commands. */
        fun whole(itemCount: Int, commandCount: Int): PendingParts =
            PendingParts((0 until itemCount).associateWith { null }, (0 until commandCount).toList())
    }
}

/**
 * The JSON text the column `pending_prizes.remaining` holds: `{"items":[{"item":0,"amount":37}],"commands":[0,2]}`,
 * where an item without an amount is owed in full.
 */
internal object PendingJson {
    fun write(parts: PendingParts?): String? = parts?.let {
        JsonObject().apply {
            add(
                "items",
                JsonArray().apply {
                    it.items.toSortedMap().forEach { (index, amount) ->
                        add(
                            JsonObject().apply {
                                addProperty("item", index)
                                amount?.let { units -> addProperty("amount", units) }
                            },
                        )
                    }
                },
            )
            add("commands", JsonArray().apply { it.commands.forEach(::add) })
        }.toString()
    }

    fun read(text: String?): PendingParts? {
        if (text.isNullOrBlank()) return null
        val json = JsonParser.parseString(text).asJsonObject
        val items = json.getAsJsonArray("items")?.associate { element ->
            val item = element.asJsonObject
            item.get("item").asInt to item.get("amount")?.takeUnless { it.isJsonNull }?.asInt
        }.orEmpty()
        val commands = json.getAsJsonArray("commands")?.map { it.asInt }.orEmpty()
        return PendingParts(items, commands)
    }
}

/**
 * The JSON text the column `pending_prizes.snapshot` holds, such as
 * `{"items":[{"stack":"<Base64>","amount":37},{"item":{"material":"DIAMOND","amount":3},"amount":2}],`
 * `"commands":["give %player% diamond"],"messages":["<green>You won"],"broadcast":"<gold>%player% won"}`, where
 * `messages` and `broadcast` are left out when there is none. An item is either a `stack` with its `amount`, and
 * `"filled":true` when its placeholders were filled in before it was stored, or an `item` definition with an optional
 * `amount`, owed in full without one. A definition holds `material`, `amount`, and
 * when set `customItem`, `ignoredItemId`, `serialized`, `customModelData`, `itemModel` and `pdc`, where `serialized`
 * holds a `serialized:<base64>` reference of the crate file as its bare base64.
 */
internal object SnapshotJson {
    fun write(snapshot: PrizeSnapshot?): String? = snapshot?.let {
        JsonObject().apply {
            add("items", JsonArray().apply { it.items.forEach { item -> add(writeItem(item)) } })
            add("commands", JsonArray().apply { it.commands.forEach(::add) })
            if (it.messages.isNotEmpty()) add("messages", JsonArray().apply { it.messages.forEach(::add) })
            it.broadcast?.let { broadcast -> addProperty("broadcast", broadcast) }
        }.toString()
    }

    fun read(text: String?): PrizeSnapshot? {
        if (text.isNullOrBlank()) return null
        val json = JsonParser.parseString(text).asJsonObject
        val items = json.getAsJsonArray("items")?.map { readItem(it.asJsonObject) }.orEmpty()
        val commands = json.getAsJsonArray("commands")?.map { it.asString }.orEmpty()
        val messages = json.getAsJsonArray("messages")?.map { it.asString }.orEmpty()
        val broadcast = json.get("broadcast")?.takeUnless(JsonElement::isJsonNull)?.asString
        return PrizeSnapshot(items, commands, messages, broadcast)
    }

    private fun writeItem(item: SnapshotItem): JsonObject = JsonObject().apply {
        when (item) {
            is SnapshotItem.Stack -> {
                addProperty("stack", item.stack)
                addProperty("amount", item.amount)
                if (item.filled) addProperty("filled", true)
            }

            is SnapshotItem.Unbuilt -> {
                add("item", writeDefinition(item.item))
                item.amount?.let { addProperty("amount", it) }
            }
        }
    }

    private fun readItem(json: JsonObject): SnapshotItem {
        val amount = json.get("amount")?.takeUnless(JsonElement::isJsonNull)?.asInt
        val stack = json.get("stack")?.takeUnless(JsonElement::isJsonNull)?.asString
        if (stack != null) {
            val filled = json.get("filled")?.takeUnless(JsonElement::isJsonNull)?.asBoolean ?: false
            return SnapshotItem.Stack(stack, requireNotNull(amount) { "A snapshot stack has no amount" }, filled)
        }
        return SnapshotItem.Unbuilt(readDefinition(json.getAsJsonObject("item")), amount)
    }

    private fun writeDefinition(item: PrizeItem): JsonObject = JsonObject().apply {
        addProperty("material", item.material)
        addProperty("amount", item.amount)
        item.customItem?.let { addProperty("customItem", it.text) }
        item.ignoredItemId?.let { addProperty("ignoredItemId", it) }
        item.serialized?.let { addProperty("serialized", storedSerialized(it)) }
        if (item.customModelData.isNotEmpty()) {
            add("customModelData", JsonArray().apply { item.customModelData.forEach(::add) })
        }
        item.itemModel?.let { addProperty("itemModel", it) }
        if (item.pdc.isNotEmpty()) {
            add("pdc", JsonObject().apply { item.pdc.forEach { (key, value) -> addProperty(key, value) } })
        }
    }

    /**
     * [serialized] as a definition stores it: a `serialized:<base64>` reference as its bare base64, the form Slate
     * 0.8.0 reads, since servers of both versions may share one database. Any other value, and a reference with
     * nothing after the prefix, is stored as it is.
     */
    private fun storedSerialized(serialized: String): String =
        serialized.removePrefix(ItemBuilder.SERIALIZED_PREFIX).ifBlank { serialized }

    /**
     * Reads a definition. `ignoredItemId` is kept as text and never built, and so is a `customItem` that names no item
     * plugin Slate knows.
     */
    private fun readDefinition(json: JsonObject): PrizeItem {
        val reference = json.get("customItem")?.takeUnless(JsonElement::isJsonNull)?.asString
        val customItem = reference?.let {
            try {
                CustomItemReference.parse(it)
            } catch (_: InvalidItemReferenceException) {
                null
            }
        }
        return PrizeItem(
            material = json.get("material")?.takeUnless(JsonElement::isJsonNull)?.asString.orEmpty(),
            amount = json.get("amount")?.takeUnless(JsonElement::isJsonNull)?.asInt ?: 1,
            customItem = customItem,
            serialized = json.get("serialized")?.takeUnless(JsonElement::isJsonNull)?.asString,
            customModelData = json.getAsJsonArray("customModelData")?.map { it.asFloat }.orEmpty(),
            itemModel = json.get("itemModel")?.takeUnless(JsonElement::isJsonNull)?.asString,
            pdc = json.getAsJsonObject("pdc")?.entrySet()?.associate { (key, value) -> key to value.asString }.orEmpty(),
            ignoredItemId = reference.takeIf { customItem == null }
                ?: json.get("ignoredItemId")?.takeUnless(JsonElement::isJsonNull)?.asString,
        )
    }
}
