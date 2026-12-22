package so.alaz.slate.storage

import java.time.Instant
import java.util.UUID
import so.alaz.slate.key.KeyDropLocation
import so.alaz.slate.key.KeyType

/** What ran a key give a [KeyGiveRecord] records, stored as [serialized]. */
enum class KeyGiveSource(val serialized: String) {
    /** `/slate key give` without a store transaction id. */
    COMMAND("command"),

    /** `/slate key give` with a store transaction id. */
    STORE("store"),

    /** `/slate key give-all`. */
    GIVE_ALL("give-all"),

    /** The delivery of a queued physical give once its player is online. */
    OFFLINE_DELIVERY("offline-delivery"),

    /** The key manager of the in-game editor. */
    EDITOR("editor"),

    /** A call of another plugin to the [so.alaz.slate.key.KeyService] that `SlateAPI.keyService()` returns. */
    API("api"),

    /**
     * A source this version of Slate does not know, such as one a newer Slate sharing the database wrote.
     * [KeyGiveRecord.storedSource] holds the name it was stored under.
     */
    UNKNOWN("unknown"),
    ;

    companion object {
        /** The source stored as [serialized], or [UNKNOWN] when this version of Slate knows none stored so. */
        fun of(serialized: String): KeyGiveSource = entries.firstOrNull { it.serialized == serialized } ?: UNKNOWN
    }
}

/**
 * One key give as `/slate audit` lists it: [amount] keys of [keyType] of the crate [crateId] given to the player [uuid],
 * named [playerName], by [source], with the store transaction [transactionId] or none, on the server [serverId] at
 * [createdAt]. Where the keys went: [placed] into the inventory, [dropped] on the ground at [droppedAt], [virtual]
 * credited as virtual keys, and [queued] queued until the player is online. [id] is the id of its row, and 0 on a
 * record not stored yet. [storedSource] is the name a record of [KeyGiveSource.UNKNOWN] was read with, and null on
 * every other record.
 */
data class KeyGiveRecord(
    val uuid: UUID,
    val playerName: String?,
    val crateId: String,
    val keyType: KeyType,
    val amount: Int,
    val source: KeyGiveSource,
    val transactionId: String? = null,
    val placed: Int = 0,
    val dropped: Int = 0,
    val droppedAt: KeyDropLocation? = null,
    val virtual: Int = 0,
    val queued: Int = 0,
    val serverId: String? = null,
    val createdAt: Instant = Instant.EPOCH,
    val id: Long = 0,
    val storedSource: String? = null,
) {
    /** The name [source] is stored under: [storedSource] when it is not null, and the name of [source] otherwise. */
    val sourceName: String
        get() = storedSource ?: source.serialized

    companion object {
        /** The longest player name `key_gives.player_name` holds. */
        const val MAX_PLAYER_NAME_LENGTH = 64

        /** The longest world name `key_gives.drop_world` holds. */
        const val MAX_WORLD_LENGTH = 128
    }
}

/** One page of the key gives a [ReceiptFilter] matches: [gives], newest first, of the [total] it matches. */
data class KeyGivePage(val gives: List<KeyGiveRecord>, val total: Int)
