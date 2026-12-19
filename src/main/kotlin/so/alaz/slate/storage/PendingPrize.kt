package so.alaz.slate.storage

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.Instant

/**
 * A prize of [crateId] won and not fully delivered, which the player claims. [remaining] is what the claim still
 * gives, or null for a row that Slate 0.7.0 or earlier wrote, which owes every item and reward command of the prize.
 */
data class PendingPrize(
    val crateId: String,
    val prizeId: String,
    val createdAt: Instant,
    val remaining: PendingParts? = null,
)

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
