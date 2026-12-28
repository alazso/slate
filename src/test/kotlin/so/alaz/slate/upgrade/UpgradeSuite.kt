package so.alaz.slate.upgrade

import io.mockk.every
import io.mockk.mockk
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import java.util.logging.Logger
import kotlin.io.path.isRegularFile
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.testcontainers.containers.JdbcDatabaseContainer
import so.alaz.slate.SlatePlugin
import so.alaz.slate.config.ConfigManager
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.crate.CrateAmountUnits
import so.alaz.slate.crate.CrateFileUpgrades
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.ReloadSummary
import so.alaz.slate.key.KeyType
import so.alaz.slate.message.LocaleSources
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.storage.AutomaticBackups
import so.alaz.slate.storage.DeliveryStep
import so.alaz.slate.storage.DeliveryStepStatus
import so.alaz.slate.storage.KeyDelivery
import so.alaz.slate.storage.KeyGiveRecord
import so.alaz.slate.storage.KeyGiveSource
import so.alaz.slate.storage.OpenHistoryEntry
import so.alaz.slate.storage.OpenOperation
import so.alaz.slate.storage.OpenOperationCreate
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.PendingPrize
import so.alaz.slate.storage.PrizeSnapshot
import so.alaz.slate.storage.QueuedKeyGive
import so.alaz.slate.storage.ReceiptFilter
import so.alaz.slate.storage.ReceiptStep
import so.alaz.slate.storage.SQLITE_FILE
import so.alaz.slate.storage.ServerDumps
import so.alaz.slate.storage.ServerIdentity
import so.alaz.slate.storage.ServerTestDatabases
import so.alaz.slate.storage.SqliteTestDatabases
import so.alaz.slate.storage.TaffyStorage
import so.alaz.slate.storage.TestDatabase
import so.alaz.slate.storage.rows
import so.alaz.slate.storage.storagePlugin
import so.alaz.slate.storage.toStorageSettings
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.Text
import so.alaz.taffy.storage.Dialect

/**
 * This build started on each upgrade snapshot that holds a database of [dialect]: every snapshot stored under
 * `upgrade/` of the test resources, oldest first, and last the snapshot [UpgradeSnapshotWriter] writes for this build.
 * Each test copies the data folder of the snapshot into a new folder, restores its database into a new database and
 * starts this build on them as [SlatePlugin.onEnable] does, up to the load of the crate files.
 */
@Tag("database")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class UpgradeSuite {
    /** The database the suite runs on. */
    protected abstract val dialect: Dialect

    /** The server that holds the databases of the suite, or null on SQLite. */
    protected abstract val server: JdbcDatabaseContainer<*>?

    private lateinit var thisBuild: UpgradeSnapshot

    @BeforeAll
    fun writeThisBuild(@TempDir folder: Path) {
        val servers = server?.let { mapOf(dialect to it) }.orEmpty()
        runBlocking { UpgradeSnapshotWriter.write(folder, THIS_BUILD, servers) }
        thisBuild = UpgradeSnapshot.at(folder)
    }

    /** The snapshots the suite starts on. */
    fun snapshots(): List<UpgradeSnapshot> = UpgradeSnapshot.stored().filter { dialect in it.databases } + thisBuild

    @ParameterizedTest(name = "{0}")
    @MethodSource("snapshots")
    fun `the start upgrades config yml and the crate files, keeping a copy of each as it was, and loads every crate`(
        snapshot: UpgradeSnapshot,
        @TempDir dataPath: Path,
    ) = runTest {
        val database = prepare(snapshot, dataPath)
        val shippedVersion = yaml(checkNotNull(shipped(UpgradeSnapshot.CONFIG)).use { it.readBytes() }).getInt(VERSION_KEY)
        val storedConfig = checkNotNull(snapshot.dataFile(UpgradeSnapshot.CONFIG))
        val stored = snapshot.crateFiles.associateWith { checkNotNull(snapshot.dataFile(crate(it))) }
        val upgrades = yaml(storedConfig).getInt(VERSION_KEY) < shippedVersion ||
            stored.values.any { CrateFileUpgrades.version(yaml(it).get(VERSION_KEY)) < CrateFileUpgrades.CURRENT_VERSION }

        start(dataPath, database) { started ->
            val config = yaml(Files.readAllBytes(dataPath.resolve(UpgradeSnapshot.CONFIG)))
            assertEquals(shippedVersion, config.getInt(VERSION_KEY))
            assertEquals(shippedVersion, started.config.current.configVersion)
            if (upgrades) {
                val copy = checkNotNull(started.upgrade?.copy) { "the start took no copy before it upgraded" }
                assertArrayEquals(storedConfig, Files.readAllBytes(copy.resolve(UpgradeSnapshot.CONFIG)))
                stored.forEach { (name, bytes) ->
                    assertArrayEquals(bytes, Files.readAllBytes(copy.resolve(crate(name))), name)
                }
            } else {
                assertNull(started.upgrade)
            }

            assertEquals(0, started.summary.filesFailed, started.summary.fileOutcomes.toString())
            assertEquals(0, started.summary.cratesFailed, started.summary.cratePerFileResults.toString())
            assertEquals(stored.size, started.summary.cratesLoaded)
            stored.forEach { (name, bytes) ->
                val before = yaml(bytes)
                val after = yaml(Files.readAllBytes(dataPath.resolve(crate(name))))
                assertEquals(CrateFileUpgrades.CURRENT_VERSION, after.getInt(VERSION_KEY), name)
                val values = before.getKeys(true).filterNot {
                    before.isConfigurationSection(it) || it == VERSION_KEY || it == PREVIOUS_VERSION_KEY
                }
                for (path in values) {
                    val current = CrateFileUpgrades.currentName(path)
                    assertEquals(withItemKeysRenamed(before.get(path)), after.get(current), "$name $path")
                }
                val loaded = checkNotNull(started.crates.byId(crateId(name, bytes))) { name }
                val prizes = before.getConfigurationSection("prizes")?.getKeys(false)
                assertEquals(prizes, loaded.prizes.map { it.id }.toSet(), name)
            }

            val locale = dataPath.resolve("${UpgradeSnapshot.LOCALES}/en.yml")
            val messages = YamlConfiguration.loadConfiguration(locale.toFile())
            assertEquals(emptyList<String>(), LocaleSources.messageKeysInCode().filterNot { messages.isString(it) })
            snapshot.dataFile("${UpgradeSnapshot.LOCALES}/en.yml")?.let { before ->
                val text = Files.readString(locale)
                assertTrue(text.startsWith(String(before, Charsets.UTF_8)), "the owner's lines stay as they were")
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("snapshots")
    fun `the start keeps every key balance, pity count and cooldown`(
        snapshot: UpgradeSnapshot,
        @TempDir dataPath: Path,
    ) = runTest {
        val database = prepare(snapshot, dataPath)
        val values = snapshot.values

        start(dataPath, database) { started ->
            val storage = started.storage
            values.virtualKeys.forEach { (key, amount) ->
                assertEquals(amount, storage.getVirtualKeys(key.first, key.second), "$key")
            }
            values.pity.forEach { (key, count) -> assertEquals(count, storage.getPityCount(key.first, key.second), "$key") }
            values.cooldowns.forEach { (key, at) -> assertEquals(at, storage.getCooldown(key.first, key.second), "$key") }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("snapshots")
    fun `the start keeps every pending prize, each naming a prize its crate file still holds`(
        snapshot: UpgradeSnapshot,
        @TempDir dataPath: Path,
    ) = runTest {
        val database = prepare(snapshot, dataPath)
        val values = snapshot.values
        val createdAt = database.times("SELECT crate_id, prize_id, created_at FROM pending_prizes")
        val crateIds = snapshot.crateFiles.map { crateId(it, checkNotNull(snapshot.dataFile(crate(it)))) }

        val owedHere = values.pendingPrizes.filter { it.crate in crateIds }
        if (snapshot.version !in PENDING_CRATES_ELSEWHERE) {
            assertEquals(values.pendingPrizes, owedHere, "every pending prize names a crate of the data folder")
        }

        start(dataPath, database) { started ->
            for (player in values.players) {
                val expected = values.pendingPrizes.filter { it.player == player }.map {
                    PendingPrize(
                        crateId = it.crate,
                        prizeId = it.prize,
                        createdAt = createdAt.getValue(listOf(it.crate, it.prize)),
                        snapshot = it.snapshot,
                        operationId = it.operation,
                    )
                }
                assertEquals(expected, started.storage.getPendingPrizes(player).map { it.copy(id = 0) }, "$player")
            }
            owedHere.forEach { owed ->
                val crate = checkNotNull(started.crates.byId(owed.crate)) { owed.crate }
                assertNotNull(crate.prizes.firstOrNull { it.id == owed.prize }, "$owed")
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("snapshots")
    fun `the start keeps every receipt with its steps, and the open history`(
        snapshot: UpgradeSnapshot,
        @TempDir dataPath: Path,
    ) = runTest {
        val database = prepare(snapshot, dataPath)
        val values = snapshot.values
        val createdAt = database.times("SELECT operation_id, created_at FROM open_operations")
        val updatedAt = database.times("SELECT operation_id, updated_at FROM open_operations")
        val steps = database.steps()
        val openedAt = database.times("SELECT crate_id, prize_id, opened_at FROM open_log")
        fun read(receipt: WrittenReceipt) = ReadReceipt(
            operationId = receipt.operation,
            requestId = requestIdRead(receipt),
            uuid = receipt.player,
            crateId = receipt.crate,
            keyType = receipt.key,
            state = receipt.state,
            prizeId = receipt.prize,
            errorMessage = receipt.error,
            createdAt = createdAt.getValue(listOf(receipt.operation)),
            updatedAt = updatedAt.getValue(listOf(receipt.operation)),
            playerName = receipt.name,
            keysDebited = receipt.keys,
            serverId = receipt.server,
            deliverySteps = receipt.deliverySteps,
            prizeSnapshot = receipt.prizeSnapshot,
        )

        start(dataPath, database) { started ->
            val storage = started.storage
            val page = storage.listReceipts(ReceiptFilter(), 0, 100)
            assertEquals(values.receipts.size, page.total)
            assertEquals(values.receipts.reversed().map(::read), page.receipts.map { it.fields() })
            values.receipts.forEach { receipt ->
                val expected = read(receipt)
                assertEquals(listOf(expected), storage.findReceipts(receipt.operation, 10).map { it.fields() })
                val byRequest = storage.findOpenOperationByRequest(requestIdRead(receipt), receipt.player, receipt.crate)
                assertEquals(expected, byRequest?.fields())
                val stepsRead = storage.listReceiptSteps(receipt.operation, 100)
                assertEquals(steps[receipt.operation].orEmpty(), stepsRead, receipt.operation)
            }
            assertEquals(
                values.receipts.filter(::listedForStaff).map { it.operation }.toSet(),
                storage.listUnknownOpenOperations(100).map { it.operationId }.toSet(),
            )
            snapshot.dataFile(ServerIdentity.FILE_NAME)?.let { stored ->
                assertEquals(stored.decodeToString().trim(), started.identity.serverId, "the start keeps the server id")
            }

            for (player in values.players) {
                val opened = values.opens.filter { it.player == player }.reversed().map {
                    OpenHistoryEntry(it.crate, it.prize, it.name, it.key, openedAt.getValue(listOf(it.crate, it.prize)))
                }
                assertEquals(opened, storage.listOpenHistory(player, 200), "$player")
                assertEquals(opened.size, storage.countTotalOpens(player), "$player")
            }
            values.opens.map { it.crate }.distinct().forEach { crate ->
                val winners = values.opens.filter { it.crate == crate }.reversed().map { it.player to it.prize }
                assertEquals(winners, storage.listRecentWinners(crate, 10).map { it.uuid to it.prizeId }, crate)
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("snapshots")
    fun `the start keeps every key give, queued key give and store delivery`(
        snapshot: UpgradeSnapshot,
        @TempDir dataPath: Path,
    ) = runTest {
        val database = prepare(snapshot, dataPath)
        val values = snapshot.values
        // The tables of key gives and queued key gives exist only in a database of Slate 0.8.0 or later.
        val givenAt = if (values.keyGives.isEmpty()) emptyList() else database.instants("SELECT created_at FROM key_gives ORDER BY id")
        val queuedAt = if (values.queuedGives.isEmpty()) emptyList() else database.instants("SELECT created_at FROM queued_key_gives ORDER BY id")
        assertEquals(values.keyGives.size, givenAt.size, "key gives")
        assertEquals(values.queuedGives.size, queuedAt.size, "queued key gives")

        start(dataPath, database) { started ->
            val storage = started.storage
            val gives = values.keyGives.zip(givenAt) { give, at -> give.read(at) }
            val page = storage.listKeyGives(ReceiptFilter(), 0, 100)
            assertEquals(gives.size, page.total)
            assertEquals(gives.reversed(), page.gives.map { it.copy(id = 0) })
            values.keyGives.mapNotNull { it.delivery() }.forEach { delivery ->
                assertFalse(storage.recordKeyDelivery(delivery, creditVirtualKeys = false), "$delivery is recorded")
            }

            val queued = values.queuedGives.zip(queuedAt) { give, at ->
                QueuedKeyGive(give.player, give.name, give.crate, give.amount, give.silent, give.transaction, at)
            }
            for (player in values.players) {
                val owed = queued.filter { it.uuid == player }
                assertEquals(owed.isNotEmpty(), storage.hasQueuedKeyGives(player), "$player")
                val taken = storage.takeQueuedKeyGives(player, "$CHECK_SERVER:run:$player", CHECK_SERVER)
                assertEquals(owed, taken.map { it.copy(id = 0, heldBy = null, heldSince = null) }, "$player")
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("snapshots")
    fun `the start keeps every anchor`(snapshot: UpgradeSnapshot, @TempDir dataPath: Path) = runTest {
        val database = prepare(snapshot, dataPath)
        val anchors = snapshot.values.anchors

        start(dataPath, database) { started ->
            assertEquals(anchors, started.storage.listCrateAnchors())
            anchors.forEach { assertEquals(it, started.storage.getCrateAnchor(it.worldKey, it.x, it.y, it.z)) }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("snapshots")
    fun `keys, claims, receipts and anchors written after the start are read by the next start`(
        snapshot: UpgradeSnapshot,
        @TempDir dataPath: Path,
    ) = runTest {
        val database = prepare(snapshot, dataPath)
        val values = snapshot.values
        val (holder, balance) = values.virtualKeys.entries.first { it.value >= 3 }.toPair()
        val (player, crateId) = holder
        val claimed = values.pendingPrizes.first()
        val anchor = values.anchors.first().copy(x = 99, y = 64, z = 99)

        start(dataPath, database) { started ->
            val storage = started.storage
            assertTrue(storage.tryConsumeVirtualKeys(player, crateId, 2))
            val owed = storage.getPendingPrizes(claimed.player).first()
            storage.takePendingPrizes(claimed.player, listOf(owed.id), "$CHECK_SERVER:run:claim", CHECK_SERVER)
            assertNotNull(storage.recordOpenOperation(newReceipt(player, crateId), debitVirtualKeys = true))
            storage.upsertCrateAnchor(anchor.crateId, anchor.worldKey, anchor.x, anchor.y, anchor.z)
        }

        start(dataPath, database) { started ->
            val storage = started.storage
            assertEquals(balance - 3, storage.getVirtualKeys(player, crateId))
            assertEquals(
                values.pendingPrizes.filter { it.player == claimed.player }.drop(1).map { it.crate to it.prize },
                storage.getPendingPrizes(claimed.player).map { it.crateId to it.prizeId },
            )
            val receipt = storage.findReceipts(NEW_RECEIPT, 10).single()
            assertEquals(OpenOperationState.KEY_CONSUMED, receipt.state)
            assertEquals(1, receipt.keysDebited)
            assertEquals(CHECK_SERVER, receipt.serverId)
            assertEquals(values.receipts.size + 1, storage.listReceipts(ReceiptFilter(), 0, 100).total)
            assertEquals(values.anchors + anchor, storage.listCrateAnchors())
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("snapshots")
    fun `a second start changes no row and no file`(snapshot: UpgradeSnapshot, @TempDir dataPath: Path) = runTest {
        val database = prepare(snapshot, dataPath)
        start(dataPath, database)
        val rows = database.rows()
        val files = dataFiles(dataPath)

        start(dataPath, database)

        assertEquals(rows, database.rows())
        assertEquals(files, dataFiles(dataPath))
    }

    /** What one [start] did, up to the load of the crate files, with its storage still running. */
    protected class Started(
        val upgrade: AutomaticBackups.Upgrade?,
        val identity: ServerIdentity,
        val config: ConfigManager,
        val storage: TaffyStorage,
        val crates: CrateManager,
        val summary: ReloadSummary,
    )

    /** Copies the data folder of [snapshot] into [dataPath] and restores its database into a new database. */
    private fun prepare(snapshot: UpgradeSnapshot, dataPath: Path): TestDatabase {
        snapshot.copyDataFolder(dataPath)
        val container = server ?: run {
            Files.copy(snapshot.databaseFile(Dialect.SQLITE), dataPath.resolve(SQLITE_FILE))
            return SqliteTestDatabases.create(dataPath)
        }
        val database = ServerTestDatabases(dialect, container).create(dataPath)
        ServerDumps.restore(container, database, Files.readString(snapshot.databaseFile(dialect)))
        return database
    }

    /**
     * Starts this build on the data folder [dataPath] and [database], in the order of [SlatePlugin.onEnable]: the copy
     * before an upgrade, the conversion of crate currency amounts, the server id, `config.yml`, the locale files,
     * storage and the copies after its start, and the crate files. Then runs [block] and closes storage. On SQLite
     * storage starts with the settings of `config.yml`, and on a server with those of [database].
     */
    private suspend fun start(dataPath: Path, database: TestDatabase, block: suspend (Started) -> Unit = {}) {
        val plugin = slatePlugin(dataPath)
        val automatic = AutomaticBackups(dataPath)
        val upgrade = automatic.beforeConfigUpgrade { shipped(UpgradeSnapshot.CONFIG) }
        val units = CrateAmountUnits.start(dataPath)
        val identity = ServerIdentity.load(dataPath)
        val config = ConfigManager(plugin, ConfigValidator())
        val loaded = config.load()
        assertTrue(loaded.isValid, loaded.errors.toString())
        val messages = SlateMessages.load(
            dataPath,
            { shipped("${UpgradeSnapshot.LOCALES}/en.yml") },
            LOGGER,
            Text(LOGGER),
            { config.current },
        ) { _, task -> task() }
        if (config.current.addMissingLocaleKeys) messages.addMissingKeys()
        val settings = if (dialect == Dialect.SQLITE) {
            config.startup.database.toStorageSettings(config.startup.backups.automaticCopies)
        } else {
            database.settings
        }
        val storage = TaffyStorage(storagePlugin(dataPath), ErrorReports(), settings)
        val layoutCopies = automatic.layoutCopies()
        storage.initialize()
        try {
            automatic.afterStart(storage, upgrade, automatic.layoutCopySince(layoutCopies))
            val crates = CrateManager(plugin, ConfigValidator(), units) { config.current }
            val summary = crates.load()
            block(Started(upgrade, identity, config, storage, crates, summary))
        } finally {
            storage.shutdown()
        }
    }

    private fun slatePlugin(dataPath: Path): SlatePlugin {
        val folder = dataPath.toFile()
        return mockk {
            every { dataFolder } returns folder
            every { logger } returns LOGGER
            every { getResource(UpgradeSnapshot.CONFIG) } answers { shipped(UpgradeSnapshot.CONFIG) }
        }
    }

    /** The fields of a receipt that [WrittenReceipt] names, as this build reads them. */
    private data class ReadReceipt(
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
        val playerName: String?,
        val keysDebited: Int?,
        val serverId: String?,
        val deliverySteps: List<DeliveryStep>,
        val prizeSnapshot: PrizeSnapshot?,
    )

    private companion object {
        val LOGGER: Logger = Logger.getLogger("SlateUpgradeTest")

        /** The label of the snapshot of this build. */
        const val THIS_BUILD = "this build"

        const val VERSION_KEY = CrateFileUpgrades.VERSION_KEY

        /** The key that held the layout version of a crate file before Slate 0.7.0. */
        const val PREVIOUS_VERSION_KEY = "crate-version"

        /** The keys of an item map of a prize that the upgrade of a crate file renames. */
        val ITEM_KEYS = mapOf("adapter" to "provider", "itemId" to "item-id", "customModelData" to "custom-model-data")

        const val CHECK_SERVER = "upgrade-check"

        /**
         * The snapshots whose pending prizes name crates their data folder does not hold: the database of 0.6.0 names
         * the crates `legendary` and `common`, and its data folder holds the crate files 0.6.0 shipped.
         */
        val PENDING_CRATES_ELSEWHERE = setOf("0.6.0")

        const val NEW_RECEIPT = "f0e1d2c3-b4a5-4968-8776-655443322110"

        fun newReceipt(player: UUID, crateId: String) = OpenOperationCreate(
            operationId = NEW_RECEIPT,
            requestId = "cmd:$player:$crateId:upgrade:0",
            uuid = player,
            playerName = "Upgrader",
            crateId = crateId,
            keyType = KeyType.Virtual,
            contentHash = null,
            selectorVersion = 1,
            keysDebited = 1,
            limitReservations = emptyList(),
            state = OpenOperationState.KEY_CONSUMED,
            step = "key taken",
            serverId = CHECK_SERVER,
        )

        fun crate(name: String): String = "${UpgradeSnapshot.CRATES}/$name"

        /** The id of the crate the crate file [name] holds, read from its [bytes]. */
        fun crateId(name: String, bytes: ByteArray): String = yaml(bytes).getString("id") ?: name.removeSuffix(".yml")

        /**
         * The request id this build reads for [receipt]: the one it was written with, or `legacy:` and its operation id
         * for a receipt written without one.
         */
        fun requestIdRead(receipt: WrittenReceipt): String = receipt.request ?: "legacy:${receipt.operation}"

        fun OpenOperation.fields() = ReadReceipt(
            operationId,
            requestId,
            uuid,
            crateId,
            keyType,
            state,
            prizeId,
            errorMessage,
            createdAt,
            updatedAt,
            playerName,
            keysDebited,
            serverId,
            deliverySteps,
            prizeSnapshot,
        )

        /**
         * Whether `/slate audit` lists [receipt] for staff to check, as [TaffyStorage.listUnknownOpenOperations] picks
         * them with no stale time: in [OpenOperationState.UNKNOWN], out of [OpenOperationState.PRIZE_SELECTED] with
         * an attempted delivery step, or left unfinished by no named server.
         */
        fun listedForStaff(receipt: WrittenReceipt): Boolean =
            receipt.state == OpenOperationState.UNKNOWN ||
                (receipt.state != OpenOperationState.PRIZE_SELECTED &&
                    receipt.deliverySteps.any { it.status == DeliveryStepStatus.ATTEMPTED }) ||
                (receipt.state in OpenOperationState.UNFINISHED && receipt.server == null)

        /** [this] give as this build reads it, written at [at]. */
        fun WrittenKeyGive.read(at: Instant) = KeyGiveRecord(
            uuid = player,
            playerName = name,
            crateId = crate,
            keyType = key,
            amount = amount,
            source = KeyGiveSource.of(source),
            transactionId = transaction,
            placed = placed,
            dropped = dropped,
            droppedAt = droppedAt,
            virtual = virtual,
            queued = queued,
            serverId = server,
            createdAt = at,
            storedSource = source.takeIf { KeyGiveSource.of(it) == KeyGiveSource.UNKNOWN },
        )

        /** The store delivery recorded with [this] give, or null for a give without a transaction id. */
        fun WrittenKeyGive.delivery(): KeyDelivery? = transaction?.let { KeyDelivery(it, player, crate, amount, key) }

        fun shipped(path: String): InputStream? = UpgradeSuite::class.java.classLoader.getResourceAsStream(path)

        fun yaml(bytes: ByteArray): YamlConfiguration =
            YamlConfiguration().apply { loadFromString(String(bytes, Charsets.UTF_8)) }

        fun withItemKeysRenamed(value: Any?): Any? {
            if (value !is List<*>) return value
            return value.map { item ->
                if (item !is Map<*, *>) return@map item
                item.entries.associate { (key, entry) -> (ITEM_KEYS[key] ?: key) to entry }
            }
        }

        /** The SHA-256 of each file under [dataPath] but the SQLite database, by its path relative to [dataPath]. */
        fun dataFiles(dataPath: Path): Map<String, String> = Files.walk(dataPath).use { paths ->
            paths.filter { it.isRegularFile() && !it.fileName.toString().startsWith(SQLITE_FILE) }
                .toList()
                .associate { file ->
                    val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))
                    dataPath.relativize(file).toString().replace('\\', '/') to HexFormat.of().formatHex(digest)
                }
                .toSortedMap()
        }

        /**
         * The time in milliseconds since the epoch in the last column of each row [sql] selects, by the text of the
         * columns before it.
         */
        fun TestDatabase.times(sql: String): Map<List<String>, Instant> = connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { result ->
                    val last = result.metaData.columnCount
                    buildMap {
                        while (result.next()) {
                            put((1 until last).map { result.getString(it) }, Instant.ofEpochMilli(result.getLong(last)))
                        }
                    }
                }
            }
        }

        /** The time in milliseconds since the epoch in the one column of each row [sql] selects, in its order. */
        fun TestDatabase.instants(sql: String): List<Instant> = connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { result ->
                    buildList { while (result.next()) add(Instant.ofEpochMilli(result.getLong(1))) }
                }
            }
        }

        /** The steps of every receipt, oldest first, by operation id. */
        fun TestDatabase.steps(): Map<String, List<ReceiptStep>> = connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT operation_id, state, message, created_at FROM open_operation_steps ORDER BY created_at, id",
                ).use { result ->
                    buildList {
                        while (result.next()) {
                            val step = ReceiptStep(result.getString(2), result.getString(3), Instant.ofEpochMilli(result.getLong(4)))
                            add(result.getString(1) to step)
                        }
                    }.groupBy({ it.first }, { it.second })
                }
            }
        }
    }
}
