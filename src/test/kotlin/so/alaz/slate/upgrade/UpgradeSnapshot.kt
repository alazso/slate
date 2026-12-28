package so.alaz.slate.upgrade

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Instant
import java.util.UUID
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import org.bukkit.configuration.file.YamlConfiguration
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.slate.key.KeyDropLocation
import so.alaz.slate.key.KeyType
import so.alaz.slate.storage.DeliveryStep
import so.alaz.slate.storage.DeliveryStepStatus
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.PrizeSnapshot
import so.alaz.slate.storage.SQLITE_FILE
import so.alaz.slate.storage.ServerDumps
import so.alaz.slate.storage.ServerIdentity
import so.alaz.slate.storage.SnapshotJson
import so.alaz.taffy.storage.Dialect

/**
 * A pending prize as a build wrote it: prize [prize] of crate [crate] owed to [player], with the receipt [operation] of
 * the opening that won it and the [snapshot] of what it gives. A null [snapshot] is a pending prize that owes the whole
 * prize, and a null [operation] one that names no receipt, as Slate 0.7.0 and earlier wrote them.
 */
data class WrittenPending(
    val player: UUID,
    val crate: String,
    val prize: String,
    val operation: String? = null,
    val snapshot: PrizeSnapshot? = null,
)

/** An opening of the open history as a build wrote it. */
data class WrittenOpen(val player: UUID, val crate: String, val prize: String, val name: String, val key: KeyType)

/**
 * A receipt as a build wrote it, in its last [state]. A null [request] is a receipt written without a request id, which
 * Slate 0.7.0 and earlier allowed. [name], [keys], [server], [deliverySteps] and [prizeSnapshot] are the player name,
 * the keys debited, the server id, the delivery steps and the prize snapshot of the receipt, null or empty on a receipt
 * written before Slate 0.8.0.
 */
data class WrittenReceipt(
    val operation: String,
    val request: String?,
    val player: UUID,
    val crate: String,
    val key: KeyType,
    val state: OpenOperationState,
    val prize: String?,
    val error: String?,
    val name: String? = null,
    val keys: Int? = null,
    val server: String? = null,
    val deliverySteps: List<DeliveryStep> = emptyList(),
    val prizeSnapshot: PrizeSnapshot? = null,
)

/**
 * A key give as a build wrote it for `/slate audit`, with the [source] it is stored under. A give with a [transaction]
 * was written with the store delivery of that transaction id, player and crate.
 */
data class WrittenKeyGive(
    val player: UUID,
    val name: String?,
    val crate: String,
    val key: KeyType,
    val amount: Int,
    val source: String,
    val transaction: String? = null,
    val placed: Int = 0,
    val dropped: Int = 0,
    val droppedAt: KeyDropLocation? = null,
    val virtual: Int = 0,
    val queued: Int = 0,
    val server: String? = null,
)

/** A give of physical keys as a build queued it until its player is online, held by no delivery. */
data class WrittenQueuedGive(
    val player: UUID,
    val name: String,
    val crate: String,
    val amount: Int,
    val silent: Boolean,
    val transaction: String? = null,
)

/**
 * The values the database of an upgrade snapshot holds, each list in the order the build wrote it, as its
 * `snapshot.yml` names them. Within a snapshot a crate and a prize name at most one pending prize and one opening.
 */
data class SnapshotValues(
    val virtualKeys: Map<Pair<UUID, String>, Int>,
    val pity: Map<Pair<UUID, String>, Int>,
    val cooldowns: Map<Pair<UUID, String>, Instant>,
    val pendingPrizes: List<WrittenPending>,
    val opens: List<WrittenOpen>,
    val receipts: List<WrittenReceipt>,
    val anchors: List<CrateAnchor>,
    val keyGives: List<WrittenKeyGive> = emptyList(),
    val queuedGives: List<WrittenQueuedGive> = emptyList(),
) {
    init {
        require(pendingPrizes.distinctBy { it.crate to it.prize }.size == pendingPrizes.size) { "a pending prize repeats" }
        require(opens.distinctBy { it.crate to it.prize }.size == opens.size) { "an opening repeats" }
    }

    /** Every player the values name, in the order first named. */
    val players: List<UUID>
        get() = (virtualKeys.keys.map { it.first } + pity.keys.map { it.first } + cooldowns.keys.map { it.first } +
            pendingPrizes.map { it.player } + opens.map { it.player } + receipts.map { it.player } +
            keyGives.map { it.player } + queuedGives.map { it.player }).distinct()

    /**
     * The text of `snapshot.yml` for these values, written by the Slate [version]. A snapshot of a pending prize or a
     * receipt is the JSON text its column holds.
     */
    fun toYaml(version: String): String {
        val yaml = YamlConfiguration()
        yaml.options().width(Int.MAX_VALUE)
        yaml.options().setHeader(
            listOf(
                "The values the database of this snapshot holds, each list in the order the version below wrote",
                "it. The upgrade suite checks them once the current build has started on this snapshot.",
            ),
        )
        yaml.set(VERSION, version)
        yaml.set(VIRTUAL_KEYS, virtualKeys.map { (key, amount) -> owned(key) + (AMOUNT to amount) })
        yaml.set(PITY, pity.map { (key, count) -> owned(key) + (COUNT to count) })
        yaml.set(COOLDOWNS, cooldowns.map { (key, at) -> owned(key) + (AT to at.toString()) })
        yaml.set(
            PENDING_PRIZES,
            pendingPrizes.map {
                listOfNotNull(
                    PLAYER to "${it.player}",
                    CRATE to it.crate,
                    PRIZE to it.prize,
                    it.operation?.let { operation -> OPERATION to operation },
                    it.snapshot?.let { snapshot -> SNAPSHOT to SnapshotJson.write(snapshot) },
                ).toMap()
            },
        )
        yaml.set(
            OPENS,
            opens.map {
                mapOf(PLAYER to "${it.player}", CRATE to it.crate, PRIZE to it.prize, NAME to it.name, KEY to keyName(it.key))
            },
        )
        yaml.set(
            RECEIPTS,
            receipts.map {
                listOfNotNull(
                    OPERATION to it.operation,
                    it.request?.let { request -> REQUEST to request },
                    PLAYER to "${it.player}",
                    CRATE to it.crate,
                    KEY to keyName(it.key),
                    STATE to it.state.name,
                    it.prize?.let { prize -> PRIZE to prize },
                    it.error?.let { error -> ERROR to error },
                    it.name?.let { name -> NAME to name },
                    it.keys?.let { keys -> KEYS to keys },
                    it.server?.let { server -> SERVER to server },
                    it.deliverySteps.takeIf { steps -> steps.isNotEmpty() }?.let { steps -> DELIVERY_STEPS to steps.map(::stepEntry) },
                    it.prizeSnapshot?.let { snapshot -> PRIZE_SNAPSHOT to SnapshotJson.write(snapshot) },
                ).toMap()
            },
        )
        yaml.set(
            ANCHORS,
            anchors.map { mapOf(CRATE to it.crateId, WORLD to it.worldKey, X to it.x, Y to it.y, Z to it.z) },
        )
        yaml.set(
            KEY_GIVES,
            keyGives.map {
                listOfNotNull(
                    PLAYER to "${it.player}",
                    it.name?.let { name -> NAME to name },
                    CRATE to it.crate,
                    KEY to keyName(it.key),
                    AMOUNT to it.amount,
                    SOURCE to it.source,
                    it.transaction?.let { transaction -> TRANSACTION to transaction },
                    PLACED to it.placed,
                    DROPPED to it.dropped,
                    it.droppedAt?.let { at -> DROPPED_AT to mapOf(WORLD to at.world, X to at.x, Y to at.y, Z to at.z) },
                    VIRTUAL to it.virtual,
                    QUEUED to it.queued,
                    it.server?.let { server -> SERVER to server },
                ).toMap()
            },
        )
        yaml.set(
            QUEUED_KEY_GIVES,
            queuedGives.map {
                listOfNotNull(
                    PLAYER to "${it.player}",
                    NAME to it.name,
                    CRATE to it.crate,
                    AMOUNT to it.amount,
                    SILENT to it.silent,
                    it.transaction?.let { transaction -> TRANSACTION to transaction },
                ).toMap()
            },
        )
        return yaml.saveToString()
    }

    companion object {
        private const val VERSION = "version"
        private const val VIRTUAL_KEYS = "virtual-keys"
        private const val PITY = "pity"
        private const val COOLDOWNS = "cooldowns"
        private const val PENDING_PRIZES = "pending-prizes"
        private const val OPENS = "opens"
        private const val RECEIPTS = "receipts"
        private const val ANCHORS = "anchors"
        private const val KEY_GIVES = "key-gives"
        private const val QUEUED_KEY_GIVES = "queued-key-gives"
        private const val PLAYER = "player"
        private const val CRATE = "crate"
        private const val PRIZE = "prize"
        private const val AMOUNT = "amount"
        private const val COUNT = "count"
        private const val AT = "at"
        private const val NAME = "name"
        private const val KEY = "key"
        private const val KEYS = "keys"
        private const val OPERATION = "operation"
        private const val REQUEST = "request"
        private const val STATE = "state"
        private const val ERROR = "error"
        private const val SERVER = "server"
        private const val SNAPSHOT = "snapshot"
        private const val PRIZE_SNAPSHOT = "prize-snapshot"
        private const val DELIVERY_STEPS = "delivery-steps"
        private const val TYPE = "type"
        private const val STATUS = "status"
        private const val DETAIL = "detail"
        private const val SOURCE = "source"
        private const val TRANSACTION = "transaction"
        private const val PLACED = "placed"
        private const val DROPPED = "dropped"
        private const val DROPPED_AT = "dropped-at"
        private const val VIRTUAL = "virtual"
        private const val QUEUED = "queued"
        private const val SILENT = "silent"
        private const val WORLD = "world"
        private const val X = "x"
        private const val Y = "y"
        private const val Z = "z"

        /** The values a `snapshot.yml` of [toYaml] names, with the version of Slate that wrote them. */
        fun fromYaml(text: String): Pair<String, SnapshotValues> {
            val yaml = YamlConfiguration().apply { loadFromString(text) }
            val version = checkNotNull(yaml.getString(VERSION)) { "snapshot.yml names no $VERSION" }
            val values = SnapshotValues(
                virtualKeys = yaml.entries(VIRTUAL_KEYS).associate { owner(it) to int(it, AMOUNT) },
                pity = yaml.entries(PITY).associate { owner(it) to int(it, COUNT) },
                cooldowns = yaml.entries(COOLDOWNS).associate { owner(it) to Instant.parse(text(it, AT)) },
                pendingPrizes = yaml.entries(PENDING_PRIZES).map {
                    WrittenPending(
                        player = UUID.fromString(text(it, PLAYER)),
                        crate = text(it, CRATE),
                        prize = text(it, PRIZE),
                        operation = it[OPERATION]?.toString(),
                        snapshot = it[SNAPSHOT]?.let { snapshot -> SnapshotJson.read(snapshot.toString()) },
                    )
                },
                opens = yaml.entries(OPENS).map {
                    WrittenOpen(
                        UUID.fromString(text(it, PLAYER)),
                        text(it, CRATE),
                        text(it, PRIZE),
                        text(it, NAME),
                        keyType(text(it, KEY)),
                    )
                },
                receipts = yaml.entries(RECEIPTS).map {
                    WrittenReceipt(
                        operation = text(it, OPERATION),
                        request = it[REQUEST]?.toString(),
                        player = UUID.fromString(text(it, PLAYER)),
                        crate = text(it, CRATE),
                        key = keyType(text(it, KEY)),
                        state = OpenOperationState.valueOf(text(it, STATE)),
                        prize = it[PRIZE]?.toString(),
                        error = it[ERROR]?.toString(),
                        name = it[NAME]?.toString(),
                        keys = (it[KEYS] as? Number)?.toInt(),
                        server = it[SERVER]?.toString(),
                        deliverySteps = (it[DELIVERY_STEPS] as? List<*>).orEmpty().map { step -> readStep(step as Map<*, *>) },
                        prizeSnapshot = it[PRIZE_SNAPSHOT]?.let { snapshot -> SnapshotJson.read(snapshot.toString()) },
                    )
                },
                anchors = yaml.entries(ANCHORS).map {
                    CrateAnchor(text(it, CRATE), text(it, WORLD), int(it, X), int(it, Y), int(it, Z))
                },
                keyGives = yaml.entries(KEY_GIVES).map {
                    WrittenKeyGive(
                        player = UUID.fromString(text(it, PLAYER)),
                        name = it[NAME]?.toString(),
                        crate = text(it, CRATE),
                        key = keyType(text(it, KEY)),
                        amount = int(it, AMOUNT),
                        source = text(it, SOURCE),
                        transaction = it[TRANSACTION]?.toString(),
                        placed = int(it, PLACED),
                        dropped = int(it, DROPPED),
                        droppedAt = (it[DROPPED_AT] as? Map<*, *>)?.let { at ->
                            KeyDropLocation(text(at, WORLD), int(at, X), int(at, Y), int(at, Z))
                        },
                        virtual = int(it, VIRTUAL),
                        queued = int(it, QUEUED),
                        server = it[SERVER]?.toString(),
                    )
                },
                queuedGives = yaml.entries(QUEUED_KEY_GIVES).map {
                    WrittenQueuedGive(
                        player = UUID.fromString(text(it, PLAYER)),
                        name = text(it, NAME),
                        crate = text(it, CRATE),
                        amount = int(it, AMOUNT),
                        silent = checkNotNull(it[SILENT] as? Boolean) { "$it names no $SILENT true or false" },
                        transaction = it[TRANSACTION]?.toString(),
                    )
                },
            )
            return version to values
        }

        private fun owned(key: Pair<UUID, String>): Map<String, Any> = mapOf(PLAYER to "${key.first}", CRATE to key.second)

        private fun stepEntry(step: DeliveryStep): Map<String, String> =
            listOfNotNull(TYPE to step.type, STATUS to step.status.name, step.detail?.let { DETAIL to it }).toMap()

        private fun readStep(entry: Map<*, *>): DeliveryStep =
            DeliveryStep(text(entry, TYPE), DeliveryStepStatus.valueOf(text(entry, STATUS)), entry[DETAIL]?.toString())

        private fun keyName(key: KeyType): String = when (key) {
            KeyType.Physical -> "physical"
            KeyType.Virtual -> "virtual"
        }

        private fun keyType(name: String): KeyType = when (name) {
            "physical" -> KeyType.Physical
            "virtual" -> KeyType.Virtual
            else -> throw IllegalArgumentException("key is physical or virtual, not '$name'")
        }

        private fun YamlConfiguration.entries(path: String): List<Map<*, *>> = getMapList(path)

        private fun owner(entry: Map<*, *>): Pair<UUID, String> = UUID.fromString(text(entry, PLAYER)) to text(entry, CRATE)

        private fun text(entry: Map<*, *>, key: String): String = checkNotNull(entry[key]) { "$entry names no $key" }.toString()

        private fun int(entry: Map<*, *>, key: String): Int = (entry[key] as? Number)?.toInt() ?: error("$entry names no whole $key")
    }
}

/**
 * An upgrade snapshot in [folder]: the data folder of a server of Slate [version], with `config.yml`, the folder
 * `crates`, the folder `locales` and, when the snapshot holds one, the server id file [ServerIdentity.FILE_NAME], and
 * its database, on SQLite as [SQLITE_FILE] and on a server as the dump that [ServerDumps.fileName] names, beside
 * `snapshot.yml`, which names [values].
 */
class UpgradeSnapshot(val version: String, val folder: Path, val values: SnapshotValues) {
    /** The databases the snapshot holds. */
    val databases: Set<Dialect>
        get() = Dialect.entries.filterTo(mutableSetOf()) { Files.isRegularFile(folder.resolve(databaseFile(it))) }

    /** The crate files of the data folder, by file name, sorted. */
    val crateFiles: List<String>
        get() = folder.resolve(CRATES).takeIf { it.isDirectory() }
            ?.listDirectoryEntries("*.yml")
            ?.filter { it.isRegularFile() }
            ?.map { it.name }
            ?.sorted()
            .orEmpty()

    /** The bytes of the file at [path] in the data folder, or null when the snapshot has none. */
    fun dataFile(path: String): ByteArray? = folder.resolve(path).takeIf { it.isRegularFile() }?.let(Files::readAllBytes)

    /** Copies `config.yml`, the crate files, the locale files and the server id file into the empty data folder [target]. */
    fun copyDataFolder(target: Path) {
        DATA_FILES.map(folder::resolve).filter { it.exists() }.forEach { source ->
            Files.walk(source).use { paths ->
                paths.filter { it.isRegularFile() }.toList().forEach { file ->
                    val copy = target.resolve(folder.relativize(file).toString())
                    Files.createDirectories(copy.parent)
                    Files.copy(file, copy)
                }
            }
        }
    }

    /** The file of the snapshot that holds its [dialect] database. */
    fun databaseFile(dialect: Dialect): Path =
        folder.resolve(if (dialect == Dialect.SQLITE) SQLITE_FILE else ServerDumps.fileName(dialect))

    override fun toString(): String = version

    companion object {
        /** The file of a snapshot that names its values. */
        const val VALUES_FILE = "snapshot.yml"

        const val CONFIG = "config.yml"

        const val CRATES = "crates"

        const val LOCALES = "locales"

        private val DATA_FILES = listOf(CONFIG, CRATES, LOCALES, ServerIdentity.FILE_NAME)

        /** The folders under `upgrade/` that hold only the `config.yml` of their version, for the config upgrade tests. */
        val CONFIG_ONLY: Set<String> = setOf("0.8.0")

        /** The folder `upgrade/` of the test resources. */
        fun root(): Path = Paths.get(checkNotNull(UpgradeSnapshot::class.java.classLoader.getResource("upgrade")).toURI())

        /** The snapshot in [folder], with the version and the values its [VALUES_FILE] names. */
        fun at(folder: Path): UpgradeSnapshot {
            val (version, values) = SnapshotValues.fromYaml(Files.readString(folder.resolve(VALUES_FILE)))
            return UpgradeSnapshot(version, folder, values)
        }

        /** The snapshots stored under [root]: each folder there that holds a [VALUES_FILE], oldest version first. */
        fun stored(): List<UpgradeSnapshot> = root().listDirectoryEntries()
            .filter { it.resolve(VALUES_FILE).isRegularFile() }
            .map(::at)
            .sortedWith(compareBy(VERSION_ORDER) { it.version })

        /**
         * Orders versions as Semantic Versioning does. The numbers before the first `-` compare first, each as a
         * number, a missing one as 0. A version with a pre-release suffix after that `-`, such as `1.0.0-beta.1` or
         * `1.0.0-SNAPSHOT`, comes before the same version without one, and two suffixes compare by their parts between
         * dots: a part of digits as a number and before every other part, which compares as text. Build metadata after
         * a `+` is ignored.
         */
        val VERSION_ORDER: Comparator<String> = Comparator { left, right ->
            val (leftCore, leftSuffix) = versionParts(left)
            val (rightCore, rightSuffix) = versionParts(right)
            val core = (0 until maxOf(leftCore.size, rightCore.size)).asSequence()
                .map { compareIdentifiers(leftCore.getOrElse(it) { "0" }, rightCore.getOrElse(it) { "0" }) }
                .firstOrNull { it != 0 }
            core ?: when {
                leftSuffix == null && rightSuffix == null -> 0
                leftSuffix == null -> 1
                rightSuffix == null -> -1
                else -> leftSuffix.zip(rightSuffix).asSequence()
                    .map { (a, b) -> compareIdentifiers(a, b) }
                    .firstOrNull { it != 0 } ?: leftSuffix.size.compareTo(rightSuffix.size)
            }
        }

        /** The parts of the numbers of [version] and of its pre-release suffix, or null when it has none. */
        private fun versionParts(version: String): Pair<List<String>, List<String>?> {
            val plain = version.substringBefore('+')
            val suffix = if ('-' in plain) plain.substringAfter('-').split('.') else null
            return plain.substringBefore('-').split('.') to suffix
        }

        private fun compareIdentifiers(left: String, right: String): Int {
            val a = left.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toBigInteger()
            val b = right.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toBigInteger()
            return when {
                a != null && b != null -> a.compareTo(b)
                a != null -> -1
                b != null -> 1
                else -> left.compareTo(right)
            }
        }
    }
}
