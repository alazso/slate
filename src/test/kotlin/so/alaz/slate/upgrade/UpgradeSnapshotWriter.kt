package so.alaz.slate.upgrade

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlinx.coroutines.runBlocking
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.lifecycle.Startables
import so.alaz.slate.crate.CrateContentHash
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.slate.key.KeyDropLocation
import so.alaz.slate.key.KeyType
import so.alaz.slate.probability.ProbabilityEngine
import so.alaz.slate.storage.DatabaseImages
import so.alaz.slate.storage.DeliveryStep
import so.alaz.slate.storage.DeliveryStepStatus
import so.alaz.slate.storage.KeyDelivery
import so.alaz.slate.storage.KeyGiveRecord
import so.alaz.slate.storage.KeyGiveSource
import so.alaz.slate.storage.OpenLogEntry
import so.alaz.slate.storage.OpenOperationCreate
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.OpenReceiptUpdate
import so.alaz.slate.storage.OpenTransition
import so.alaz.slate.storage.PrizeSnapshot
import so.alaz.slate.storage.QueuedKeyGive
import so.alaz.slate.storage.SQLITE_FILE
import so.alaz.slate.storage.ServerDumps
import so.alaz.slate.storage.ServerIdentity
import so.alaz.slate.storage.ServerTestDatabases
import so.alaz.slate.storage.SnapshotItem
import so.alaz.slate.storage.SqliteTestDatabases
import so.alaz.slate.storage.StorageService
import so.alaz.slate.storage.TaffyStorage
import so.alaz.slate.storage.storagePlugin
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.storage.Dialect
import so.alaz.taffy.storage.StorageSettings

/**
 * Writes the upgrade snapshot of this build into an empty folder: the data folder a first start writes, with the
 * shipped `config.yml`, crate files and `locales/en.yml` and the server id file naming [SERVER], the database the
 * storage of this build writes holding [VALUES], on SQLite as [SQLITE_FILE] and on each server as its dump, and the
 * [UpgradeSnapshot.VALUES_FILE] that names [VALUES]. The clock of storage reads [START] for the first write and one
 * second more for each later one.
 *
 * Each value is written through the storage calls the plugin makes for it: key gives as the key give commands, store
 * deliveries and the API record them, openings as the opening pipeline moves their receipts, with each pending prize
 * and row of the open history in the move of its receipt, balances as `/slate key set` sets them, pity counts and
 * cooldowns as openings write them, and anchors as placing a crate stores them.
 *
 * `./gradlew upgradeSnapshot` runs [main] on SQLite and, in Docker containers, on PostgreSQL, MySQL and MariaDB.
 */
object UpgradeSnapshotWriter {
    val ALEX: UUID = UUID.fromString("6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b")
    val BLAKE: UUID = UUID.fromString("d2e3f4a5-b6c7-4d8e-9f01-23456789abcd")
    val CASEY: UUID = UUID.fromString("80000000-0000-4000-8000-000000000001")

    private val NAMES = mapOf(ALEX to "Alex", BLAKE to "Blake", CASEY to "Casey")

    /** The server id of the data folder, which every receipt and key give names. */
    const val SERVER = "4b8e2f1a-6c3d-4a5e-9f70-1d2c3b4a5e6f"

    /** The time of the first write. */
    val START: Instant = Instant.parse("2026-12-20T12:00:00Z")

    private const val NEBULA = "nebula_vault"
    private const val INFERNO = "inferno_cache"

    /** The Base64 text of a leftover stack. Only storage reads it here, and storage never decodes it. */
    private const val LEFTOVER_STACK = "c2xhdGUgdXBncmFkZSBzbmFwc2hvdDogSEVBUlRfT0ZfVEhFX1NFQQ=="

    private const val ROLL_VALUE = 0.4172
    private const val ROLL_SEED = 7_316_904_821L
    private const val EFFECTIVE_CHANCE = 0.0525

    /**
     * An opening this build writes: its [receipt], the [prizeName] its open log row names when it selected a prize,
     * the [pending] prize its move to [OpenOperationState.RECOVERABLE] queues, and the [lastStep] of that move or of
     * its move to [OpenOperationState.DELIVERED].
     */
    private class Opening(
        val receipt: WrittenReceipt,
        val prizeName: String? = null,
        val pending: PrizeSnapshot? = null,
        val lastStep: String? = null,
    )

    /** A key give this build writes, with whether the give it queues is [silent]. */
    private class Give(val record: WrittenKeyGive, val silent: Boolean = false)

    private val GIVES = listOf(
        Give(WrittenKeyGive(ALEX, "Alex", NEBULA, KeyType.Virtual, 8, KeyGiveSource.COMMAND.serialized, virtual = 8, server = SERVER)),
        Give(
            WrittenKeyGive(
                BLAKE, "Blake", INFERNO, KeyType.Virtual, 6, KeyGiveSource.STORE.serialized,
                transaction = "tebex-7001", virtual = 6, server = SERVER,
            ),
        ),
        Give(WrittenKeyGive(ALEX, null, INFERNO, KeyType.Virtual, 3, KeyGiveSource.API.serialized, virtual = 3, server = SERVER)),
        Give(
            WrittenKeyGive(
                CASEY, "Casey", NEBULA, KeyType.Virtual, 2, KeyGiveSource.STORE.serialized,
                transaction = "tebex-7002", virtual = 2, server = SERVER,
            ),
        ),
        Give(
            WrittenKeyGive(
                BLAKE, "Blake", NEBULA, KeyType.Physical, 3, KeyGiveSource.COMMAND.serialized,
                placed = 2, dropped = 1, droppedAt = KeyDropLocation("world", 12, 64, -8), server = SERVER,
            ),
        ),
        Give(
            WrittenKeyGive(
                CASEY, "Casey", INFERNO, KeyType.Physical, 2, KeyGiveSource.STORE.serialized,
                transaction = "tebex-7003", queued = 2, server = SERVER,
            ),
            silent = true,
        ),
    )

    private val OPENINGS = listOf(
        Opening(
            receipt(
                operation = "0c6b4a52-8f1e-4d3a-9b7c-2e5f6a7b8c9d",
                request = "interact:$ALEX:$NEBULA:73400000000",
                player = ALEX,
                crate = NEBULA,
                key = KeyType.Physical,
                state = OpenOperationState.DELIVERED,
                prize = "chorus_snack",
                keys = 1,
                deliverySteps = listOf(
                    confirmed(DeliveryStep.ITEM, "item 1: CHORUS_FRUIT x24"),
                    confirmed(DeliveryStep.ITEM, "item 2: POPPED_CHORUS_FRUIT x16"),
                    confirmed(DeliveryStep.MESSAGES, "1 message(s)"),
                ),
                prizeSnapshot = PrizeSnapshot(
                    items = listOf(item("CHORUS_FRUIT", 24), item("POPPED_CHORUS_FRUIT", 16)),
                    messages = listOf("<gray>The Vault hums with faint endermen chatter.</gray>"),
                ),
            ),
            prizeName = "<gray>Chorus Snack Pack</gray>",
        ),
        Opening(
            receipt(
                operation = "5d8e9f0a-1b2c-4d3e-8f4a-5b6c7d8e9f0a",
                request = "cmd:$ALEX:$NEBULA:1:0",
                player = ALEX,
                crate = NEBULA,
                key = KeyType.Virtual,
                state = OpenOperationState.DELIVERED,
                prize = "echo_compass",
                keys = 1,
                deliverySteps = listOf(
                    confirmed(DeliveryStep.ITEM, "item 1: RECOVERY_COMPASS x1"),
                    confirmed(DeliveryStep.ITEM, "item 2: COMPASS x1"),
                    confirmed(DeliveryStep.MESSAGES, "1 message(s)"),
                ),
                prizeSnapshot = PrizeSnapshot(
                    items = listOf(
                        SnapshotItem.Unbuilt(
                            PrizeItem(
                                material = "RECOVERY_COMPASS",
                                customModelData = listOf(26110f),
                                pdc = mapOf("slate:demo_reward" to "echo_compass"),
                            ),
                        ),
                        item("COMPASS", 1),
                    ),
                    messages = listOf("<aqua>The needle spins toward forgotten cities.</aqua>"),
                ),
            ),
            prizeName = "<aqua>Echo Compass</aqua>",
        ),
        Opening(
            receipt(
                operation = "a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d",
                request = "interact:$BLAKE:$INFERNO:73500000000",
                player = BLAKE,
                crate = INFERNO,
                key = KeyType.Physical,
                state = OpenOperationState.FAILED,
                error = "cooldown active",
                keys = 0,
            ),
        ),
        Opening(
            receipt(
                operation = "e7f8a9b0-c1d2-4e3f-a4b5-c6d7e8f9a0b1",
                request = "cmd:$BLAKE:$INFERNO:1:0",
                player = BLAKE,
                crate = INFERNO,
                key = KeyType.Virtual,
                state = OpenOperationState.DELIVERED,
                prize = "blaze_fuel",
                keys = 3,
                deliverySteps = listOf(
                    confirmed(DeliveryStep.ITEM, "item 1: BLAZE_POWDER x16"),
                    confirmed(DeliveryStep.ITEM, "item 2: COAL x32"),
                    confirmed(DeliveryStep.MESSAGES, "1 message(s)"),
                ),
                prizeSnapshot = PrizeSnapshot(
                    items = listOf(item("BLAZE_POWDER", 16), item("COAL", 32)),
                    messages = listOf("<gray>Brewers and smelters will appreciate this.</gray>"),
                ),
            ),
            prizeName = "<gray>Blaze Fuel Bundle</gray>",
        ),
        Opening(
            receipt(
                operation = "9c0d1e2f-3a4b-4c5d-8e6f-7a8b9c0d1e2f",
                request = "cmd:$CASEY:$NEBULA:2:0",
                player = CASEY,
                crate = NEBULA,
                key = KeyType.Virtual,
                state = OpenOperationState.RECOVERABLE,
                prize = "starfall_trident",
                error = "inventory full",
                keys = 1,
                deliverySteps = listOf(
                    confirmed(DeliveryStep.ITEM, "item 1: TRIDENT x1"),
                    DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.PENDING, "item 2: HEART_OF_THE_SEA x1"),
                    confirmed(DeliveryStep.MESSAGES, "1 message(s)"),
                    confirmed(DeliveryStep.BROADCAST, "broadcast"),
                    confirmed(DeliveryStep.COMMAND, "experience add %player% 3000 points"),
                ),
                prizeSnapshot = PrizeSnapshot(
                    items = listOf(
                        SnapshotItem.Unbuilt(
                            PrizeItem(
                                material = "TRIDENT",
                                customModelData = listOf(26150f),
                                pdc = mapOf("slate:demo_reward" to "starfall_trident", "slate:rarity" to "legendary"),
                            ),
                        ),
                        item("HEART_OF_THE_SEA", 1),
                    ),
                    commands = listOf("experience add %player% 3000 points"),
                    messages = listOf(
                        "<gold><bold>Legendary!</bold></gold> <yellow>The void gifts a weapon forged from falling stars.</yellow>",
                    ),
                    broadcast = "<gold><bold>%player%</bold></gold> <yellow>pulled a Starfall Trident from the Nebula Vault!</yellow>",
                ),
            ),
            prizeName = "<gold><bold>Starfall Trident</bold></gold>",
            pending = PrizeSnapshot(items = listOf(SnapshotItem.Stack(LEFTOVER_STACK, 1, filled = true))),
        ),
        Opening(
            receipt(
                operation = "3e4f5a6b-7c8d-4e9f-a0b1-c2d3e4f5a6b7",
                request = "interact:$ALEX:$INFERNO:73600000000",
                player = ALEX,
                crate = INFERNO,
                key = KeyType.Virtual,
                state = OpenOperationState.RECOVERABLE,
                prize = "magma_cream_jar",
                error = "player left during the opening",
                keys = 3,
                deliverySteps = listOf(
                    DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.PENDING, "item 1: MAGMA_CREAM x12"),
                    DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.PENDING, "item 2: SLIME_BALL x8"),
                    DeliveryStep(DeliveryStep.MESSAGES, DeliveryStepStatus.PENDING, "1 message(s)"),
                ),
                prizeSnapshot = PrizeSnapshot(
                    items = listOf(item("MAGMA_CREAM", 12), item("SLIME_BALL", 8)),
                    messages = listOf("<red>Sticky, hot, and oddly valuable.</red>"),
                ),
            ),
            prizeName = "<red>Magma Cream Jar</red>",
            pending = PrizeSnapshot(
                items = listOf(SnapshotItem.Unbuilt(PrizeItem("MAGMA_CREAM", 12), 12), item("SLIME_BALL", 8)),
                messages = listOf("<red>Sticky, hot, and oddly valuable.</red>"),
            ),
            lastStep = "player left during the opening, prize queued pending",
        ),
        Opening(
            receipt(
                operation = "f1e2d3c4-b5a6-4978-8a6b-5c4d3e2f1a0b",
                request = "cmd:$CASEY:$NEBULA:3:0",
                player = CASEY,
                crate = NEBULA,
                key = KeyType.Virtual,
                state = OpenOperationState.KEY_CONSUMED,
                keys = 1,
            ),
        ),
    )

    /** The values this build writes. Each names a crate and a prize of the shipped crate files. */
    val VALUES = SnapshotValues(
        virtualKeys = mapOf(
            (ALEX to NEBULA) to 7,
            (ALEX to INFERNO) to 3,
            (BLAKE to NEBULA) to 12,
            (BLAKE to INFERNO) to 3,
            (CASEY to NEBULA) to 1,
        ),
        pity = mapOf((ALEX to NEBULA) to 3, (BLAKE to INFERNO) to 9),
        cooldowns = mapOf(
            (ALEX to NEBULA) to Instant.parse("2026-05-18T12:00:00Z"),
            (BLAKE to INFERNO) to Instant.parse("2026-05-19T08:30:15.250Z"),
        ),
        pendingPrizes = OPENINGS.mapNotNull { opening ->
            val receipt = opening.receipt
            opening.pending?.let { WrittenPending(receipt.player, receipt.crate, checkNotNull(receipt.prize), receipt.operation, it) }
        },
        opens = OPENINGS.mapNotNull { opening ->
            val receipt = opening.receipt
            opening.prizeName?.let { WrittenOpen(receipt.player, receipt.crate, checkNotNull(receipt.prize), it, receipt.key) }
        },
        receipts = OPENINGS.map { it.receipt },
        anchors = listOf(
            CrateAnchor(crateId = NEBULA, worldKey = "minecraft:overworld", x = 10, y = 64, z = -20),
            CrateAnchor(crateId = INFERNO, worldKey = "minecraft:the_nether", x = -5, y = 70, z = 3),
        ),
        keyGives = GIVES.map { it.record },
        queuedGives = GIVES.filter { it.record.queued > 0 }.map {
            WrittenQueuedGive(it.record.player, checkNotNull(it.record.name), it.record.crate, it.record.queued, it.silent, it.record.transaction)
        },
    )

    /**
     * Writes the snapshot of this build, labelled [version] in its [UpgradeSnapshot.VALUES_FILE], into the empty
     * [folder]: the SQLite database, and the dump of a database written on each server of [servers], which must be
     * running.
     */
    suspend fun write(folder: Path, version: String, servers: Map<Dialect, JdbcDatabaseContainer<*>>) {
        writeDataFolder(folder)
        writeDatabase(folder, SqliteTestDatabases.create(folder).settings)
        val scratch = Files.createTempDirectory("slate-upgrade-snapshot")
        try {
            servers.forEach { (dialect, server) ->
                val database = ServerTestDatabases(dialect, server).create(scratch)
                writeDatabase(scratch, database.settings)
                Files.writeString(folder.resolve(ServerDumps.fileName(dialect)), ServerDumps.dump(server, database))
            }
        } finally {
            scratch.toFile().deleteRecursively()
        }
        Files.writeString(folder.resolve(UpgradeSnapshot.VALUES_FILE), VALUES.toYaml(version))
    }

    /**
     * Copies the shipped `config.yml`, every shipped crate file and `locales/en.yml` into [folder], and writes the
     * server id file naming [SERVER] there.
     */
    fun writeDataFolder(folder: Path) {
        val paths = listOf(UpgradeSnapshot.CONFIG, "${UpgradeSnapshot.LOCALES}/en.yml") +
            shippedCrates().map { "${UpgradeSnapshot.CRATES}/$it" }
        paths.forEach { path ->
            val target = folder.resolve(path)
            Files.createDirectories(target.parent)
            Files.write(target, shipped(path))
        }
        Files.writeString(folder.resolve(ServerIdentity.FILE_NAME), "$SERVER\n")
    }

    /** The file names of the shipped crate files. */
    private fun shippedCrates(): List<String> =
        Paths.get(checkNotNull(javaClass.classLoader.getResource(UpgradeSnapshot.CRATES)).toURI())
            .listDirectoryEntries("*.yml")
            .filter { it.isRegularFile() }
            .map { it.name }

    private fun shipped(path: String): ByteArray =
        checkNotNull(javaClass.classLoader.getResourceAsStream(path)) { "$path is not shipped" }.use { it.readBytes() }

    /** Starts storage of this build on [settings] for the data folder [dataPath], writes [VALUES] and closes it. */
    private suspend fun writeDatabase(dataPath: Path, settings: StorageSettings) {
        val clock = SteppedClock(START.minusSeconds(1))
        val storage = TaffyStorage(storagePlugin(dataPath), ErrorReports(), settings, clock)
        storage.initialize()
        try {
            writeValues(storage, clock::step)
        } finally {
            storage.shutdown()
        }
    }

    /**
     * Writes [VALUES] through [storage], running [step] before each write: first the key gives, whose virtual keys the
     * openings take, then the openings, then the balances, which replace what the gives and openings left, and last the
     * pity counts, cooldowns and anchors.
     */
    private suspend fun writeValues(storage: StorageService, step: () -> Unit) {
        val moved = GIVES.map { it.record }.filter { it.virtual > 0 }.map { it.player to it.crate } +
            VALUES.receipts.filter { it.key == KeyType.Virtual && (it.keys ?: 0) > 0 }.map { it.player to it.crate }
        check(VALUES.virtualKeys.keys.containsAll(moved)) { "a balance that a give or an opening moves is not named" }
        val contentHashes = shippedCrates().associate { it.removeSuffix(".yml") to CrateContentHash.of(shipped("${UpgradeSnapshot.CRATES}/$it")) }

        GIVES.forEach { step(); writeGive(storage, it) }
        OPENINGS.forEach { writeOpening(storage, it, contentHashes.getValue(it.receipt.crate), step) }
        VALUES.virtualKeys.forEach { (key, amount) -> step(); storage.setVirtualKeys(key.first, key.second, amount) }
        VALUES.pity.forEach { (key, count) -> repeat(count) { step(); storage.incrementPityCount(key.first, key.second) } }
        VALUES.cooldowns.forEach { (key, at) -> step(); storage.setCooldown(key.first, key.second, at) }
        VALUES.anchors.forEach { step(); storage.upsertCrateAnchor(it.crateId, it.worldKey, it.x, it.y, it.z) }
    }

    /**
     * Writes [give] as the plugin records it: a queued give with its record, a store give with the record of its
     * delivery, and any other give as its record alone.
     */
    private suspend fun writeGive(storage: StorageService, give: Give) {
        val written = give.record
        val record = KeyGiveRecord(
            uuid = written.player,
            playerName = written.name,
            crateId = written.crate,
            keyType = written.key,
            amount = written.amount,
            source = KeyGiveSource.of(written.source),
            transactionId = written.transaction,
            placed = written.placed,
            dropped = written.dropped,
            droppedAt = written.droppedAt,
            virtual = written.virtual,
            queued = written.queued,
            serverId = written.server,
        )
        val delivery = written.transaction?.let { KeyDelivery(it, written.player, written.crate, written.amount, written.key) }
        when {
            written.queued > 0 -> {
                val queued = QueuedKeyGive(written.player, checkNotNull(written.name), written.crate, written.queued, give.silent, written.transaction)
                check(storage.queueKeyGive(queued, delivery, record)) { "the give $written was not queued" }
            }

            delivery != null -> {
                require(written.key == KeyType.Virtual && written.virtual == written.amount) { "a store give here credits its keys" }
                check(storage.recordKeyDelivery(delivery, creditVirtualKeys = true, give = record)) { "the give $written was not recorded" }
            }

            else -> storage.recordKeyGive(record)
        }
    }

    /**
     * Writes [opening] as the opening pipeline moves its receipt, on the crate file whose hash is [contentHash]: refused
     * when it is [OpenOperationState.FAILED], or else taken with its key, a physical key from
     * [OpenOperationState.CREATED], then with its prize selected and its open log row, then delivered or recoverable
     * with its pending prize.
     */
    private suspend fun writeOpening(storage: StorageService, opening: Opening, contentHash: String, step: () -> Unit) {
        val receipt = opening.receipt
        val operationId = receipt.operation
        fun create(state: OpenOperationState, first: String, errorMessage: String? = null) = OpenOperationCreate(
            operationId = operationId,
            requestId = checkNotNull(receipt.request) { "this build writes every receipt with a request id" },
            uuid = receipt.player,
            playerName = checkNotNull(receipt.name),
            crateId = receipt.crate,
            keyType = receipt.key,
            contentHash = contentHash,
            selectorVersion = ProbabilityEngine.SELECTOR_VERSION,
            keysDebited = checkNotNull(receipt.keys),
            limitReservations = emptyList(),
            state = state,
            step = first,
            errorMessage = errorMessage,
            serverId = receipt.server,
        )

        step()
        if (receipt.state == OpenOperationState.FAILED) {
            val reason = checkNotNull(receipt.error)
            storage.recordOpenOperation(create(OpenOperationState.FAILED, reason, reason), debitVirtualKeys = false)
            return
        }
        when (receipt.key) {
            KeyType.Virtual -> checkNotNull(
                storage.recordOpenOperation(create(OpenOperationState.KEY_CONSUMED, "key consumed"), debitVirtualKeys = true),
            ) { "the balance of ${receipt.player} on ${receipt.crate} holds fewer than ${receipt.keys} keys" }

            KeyType.Physical -> {
                storage.recordOpenOperation(create(OpenOperationState.CREATED, "physical key removal started"), debitVirtualKeys = false)
                step()
                storage.advanceOpenOperation(
                    operationId,
                    setOf(OpenOperationState.CREATED),
                    OpenTransition(OpenOperationState.KEY_CONSUMED, "physical key removed"),
                )
            }
        }
        if (receipt.state == OpenOperationState.KEY_CONSUMED) return

        val prize = checkNotNull(receipt.prize)
        step()
        storage.advanceOpenOperation(
            operationId,
            setOf(OpenOperationState.KEY_CONSUMED),
            OpenTransition(
                OpenOperationState.PRIZE_SELECTED,
                "prize selected",
                prizeId = prize,
                update = OpenReceiptUpdate(
                    rollValue = ROLL_VALUE,
                    rollSeed = ROLL_SEED,
                    effectiveChance = EFFECTIVE_CHANCE,
                    deliverySteps = receipt.deliverySteps.map { it.copy(status = DeliveryStepStatus.PLANNED) },
                    prizeSnapshot = receipt.prizeSnapshot,
                ),
                openLog = OpenLogEntry(prize, checkNotNull(opening.prizeName), receipt.key),
            ),
        )
        val lastStep = opening.lastStep ?: when {
            receipt.state == OpenOperationState.DELIVERED -> "prize delivered"
            opening.pending != null -> "delivery incomplete, rest queued pending"
            else -> "delivery incomplete"
        }
        require(receipt.state == OpenOperationState.DELIVERED || receipt.state == OpenOperationState.RECOVERABLE) {
            "this build writes no receipt left in ${receipt.state}"
        }
        step()
        storage.advanceOpenOperation(
            operationId,
            setOf(OpenOperationState.PRIZE_SELECTED),
            OpenTransition(
                receipt.state,
                lastStep,
                prizeId = prize,
                errorMessage = receipt.error,
                update = OpenReceiptUpdate(deliverySteps = receipt.deliverySteps),
                pending = opening.pending,
            ),
        )
    }

    /** A receipt of this build that names the server [SERVER] and the name of [player]. */
    private fun receipt(
        operation: String,
        request: String,
        player: UUID,
        crate: String,
        key: KeyType,
        state: OpenOperationState,
        keys: Int,
        prize: String? = null,
        error: String? = null,
        deliverySteps: List<DeliveryStep> = emptyList(),
        prizeSnapshot: PrizeSnapshot? = null,
    ) = WrittenReceipt(
        operation = operation,
        request = request,
        player = player,
        crate = crate,
        key = key,
        state = state,
        prize = prize,
        error = error,
        name = NAMES.getValue(player),
        keys = keys,
        server = SERVER,
        deliverySteps = deliverySteps,
        prizeSnapshot = prizeSnapshot,
    )

    private fun confirmed(type: String, detail: String) = DeliveryStep(type, DeliveryStepStatus.CONFIRMED, detail)

    private fun item(material: String, amount: Int) = SnapshotItem.Unbuilt(PrizeItem(material, amount))

    /** A clock that reads the same time until [step] moves it one second on. */
    private class SteppedClock(@Volatile private var now: Instant) : Clock() {
        fun step() {
            now = now.plusSeconds(1)
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now
    }
}

/**
 * Writes the upgrade snapshot of this build into the empty folder named by the first argument, labelled with the
 * version given as the second, starting a PostgreSQL, a MySQL and a MariaDB server in Docker containers for it.
 */
fun main(args: Array<String>) {
    require(args.size == 2) { "Expected the folder to write the snapshot into and the version of this build" }
    val folder = Path.of(args[0])
    Files.createDirectories(folder)
    require(Files.list(folder).use { it.findFirst().isEmpty }) { "$folder is not empty" }
    val servers = mapOf(
        Dialect.POSTGRES to DatabaseImages.postgres(),
        Dialect.MYSQL to DatabaseImages.mysql(),
        Dialect.MARIADB to DatabaseImages.mariadb(),
    )
    Startables.deepStart(servers.values).join()
    try {
        runBlocking { UpgradeSnapshotWriter.write(folder, args[1], servers) }
    } finally {
        servers.values.forEach { it.stop() }
    }
    println("Wrote the upgrade snapshot of Slate ${args[1]} to $folder")
}
