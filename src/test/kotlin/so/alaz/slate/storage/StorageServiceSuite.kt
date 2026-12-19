package so.alaz.slate.storage

import com.mojang.brigadier.CommandDispatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.papermc.paper.command.brigadier.CommandSourceStack
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.bukkit.command.CommandSender
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.SlatePlugin
import so.alaz.slate.admin.AdminActions
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.SlateCommands
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.key.KeyServiceImpl
import so.alaz.slate.key.KeyType
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.prize.StorageBackedPityTracker
import so.alaz.taffy.platform.DiagnosticReport
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.storage.Dialect
import so.alaz.taffy.storage.StorageSettings
import so.alaz.taffy.test.RaceRunner

/** The [TaffyStorage] suite, run by a subclass on the database its [databases] make, one new database per test. */
@Tag("database")
abstract class StorageServiceSuite {
    @TempDir
    lateinit var dataPath: Path

    private lateinit var database: TestDatabase

    protected abstract fun databases(): TestDatabaseSource

    @BeforeEach
    fun createDatabase() {
        database = databases().create(dataPath)
    }

    @Test
    fun `a fresh start creates every table`() = runTest {
        withStorage { }

        assertTrue(database.tables().containsAll(SLATE_TABLES)) { database.tables().toString() }
    }

    @Test
    fun `storage persists state across restart`() = runTest {
        val playerId = UUID.randomUUID()
        val crateId = "legendary"
        val openAt = Instant.parse("2026-01-01T00:00:00Z")

        withStorage { storage ->
            storage.setVirtualKeys(playerId, crateId, 9)
            storage.setPityCount(playerId, crateId, 3)
            storage.setCooldown(playerId, crateId, openAt)
            storage.addPendingPrize(playerId, crateId, "diamond_pack")
            storage.logOpen(playerId, crateId, "diamond_pack", "Diamond Pack", KeyType.Virtual)
            storage.upsertCrateAnchor(crateId = crateId, worldKey = "minecraft:world", x = 10, y = 64, z = 10)
        }

        withStorage { storage ->
            assertEquals(9, storage.getVirtualKeys(playerId, crateId))
            assertEquals(3, storage.getPityCount(playerId, crateId))
            assertEquals(openAt, storage.getCooldown(playerId, crateId))
            assertEquals(1, storage.countOpens(playerId, crateId))
            val pending = storage.getPendingPrizes(playerId)
            assertEquals(1, pending.size)
            assertEquals("diamond_pack", pending.single().prizeId)
            val anchor = storage.getCrateAnchor(worldKey = "minecraft:world", x = 10, y = 64, z = 10)
            assertNotNull(anchor)
            assertEquals(crateId, anchor!!.crateId)
        }
    }

    @Test
    fun `add and clear pending prizes`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            storage.addPendingPrize(playerId, "rare", "prize_a")
            storage.addPendingPrize(playerId, "rare", "prize_b")
            assertEquals(listOf("prize_a", "prize_b"), storage.getPendingPrizes(playerId).map { it.prizeId })
            storage.clearPendingPrizes(playerId)
            assertTrue(storage.getPendingPrizes(playerId).isEmpty())
        }
    }

    @Test
    fun `upsert and remove crate anchors`() = runTest {
        withStorage { storage ->
            storage.upsertCrateAnchor(crateId = "alpha", worldKey = "minecraft:world", x = 1, y = 2, z = 3)
            storage.upsertCrateAnchor(crateId = "beta", worldKey = "minecraft:world", x = 1, y = 2, z = 3)
            storage.upsertCrateAnchor(crateId = "beta", worldKey = "minecraft:world", x = 1, y = 2, z = 3)
            val anchor = storage.getCrateAnchor(worldKey = "minecraft:world", x = 1, y = 2, z = 3)
            assertNotNull(anchor)
            assertEquals("beta", anchor!!.crateId)
            assertEquals(1, storage.listCrateAnchors().size)
            assertTrue(storage.removeCrateAnchor(worldKey = "minecraft:world", x = 1, y = 2, z = 3))
            assertFalse(storage.removeCrateAnchor(worldKey = "minecraft:world", x = 1, y = 2, z = 3))
            assertEquals(0, storage.listCrateAnchors().size)
        }
    }

    @Test
    fun `tryConsumeVirtualKeys consumes atomically when balance is sufficient`() = runTest {
        val playerId = UUID.randomUUID()
        val crateId = "legendary"
        withStorage { storage ->
            storage.setVirtualKeys(playerId, crateId, 5)

            assertTrue(storage.tryConsumeVirtualKeys(playerId, crateId, 3))
            assertEquals(2, storage.getVirtualKeys(playerId, crateId))

            assertFalse(storage.tryConsumeVirtualKeys(playerId, crateId, 3))
            assertEquals(2, storage.getVirtualKeys(playerId, crateId))

            assertTrue(storage.tryConsumeVirtualKeys(playerId, crateId, 2))
            assertEquals(0, storage.getVirtualKeys(playerId, crateId))
            assertFalse(storage.tryConsumeVirtualKeys(playerId, "unknown", 1))
            assertTrue(storage.tryConsumeVirtualKeys(playerId, "unknown", 0))
        }
    }

    @Test
    fun `addVirtualKeys adds to the stored balance and keeps it between zero and the largest int`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            storage.addVirtualKeys(playerId, "alpha", 4)
            storage.addVirtualKeys(playerId, "alpha", 3)
            assertEquals(7, storage.getVirtualKeys(playerId, "alpha"))

            storage.addVirtualKeys(playerId, "alpha", -10)
            assertEquals(0, storage.getVirtualKeys(playerId, "alpha"))

            storage.addVirtualKeys(playerId, "beta", -2)
            assertEquals(0, storage.getVirtualKeys(playerId, "beta"))

            storage.addVirtualKeys(playerId, "gamma", Int.MAX_VALUE)
            storage.addVirtualKeys(playerId, "gamma", Int.MAX_VALUE)
            assertEquals(Int.MAX_VALUE, storage.getVirtualKeys(playerId, "gamma"))
        }
    }

    @Test
    fun `takeVirtualKeys takes from the stored balance and leaves zero when it holds fewer`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            storage.setVirtualKeys(playerId, "alpha", 7)
            storage.takeVirtualKeys(playerId, "alpha", 3)
            assertEquals(4, storage.getVirtualKeys(playerId, "alpha"))

            storage.takeVirtualKeys(playerId, "alpha", 0)
            storage.takeVirtualKeys(playerId, "alpha", -2)
            assertEquals(4, storage.getVirtualKeys(playerId, "alpha"))

            storage.takeVirtualKeys(playerId, "alpha", 10)
            assertEquals(0, storage.getVirtualKeys(playerId, "alpha"))

            storage.takeVirtualKeys(playerId, "beta", 1)
            assertEquals(0, storage.getVirtualKeys(playerId, "beta"))
        }
    }

    @Test
    fun `incrementPityCount counts up from zero and stops at the largest int`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            assertEquals(1, storage.incrementPityCount(playerId, "alpha"))
            assertEquals(2, storage.incrementPityCount(playerId, "alpha"))
            assertEquals(2, storage.getPityCount(playerId, "alpha"))

            storage.setPityCount(playerId, "alpha", 0)
            assertEquals(1, storage.incrementPityCount(playerId, "alpha"))

            storage.setPityCount(playerId, "beta", Int.MAX_VALUE)
            assertEquals(Int.MAX_VALUE, storage.incrementPityCount(playerId, "beta"))
            assertEquals(0, storage.getPityCount(playerId, "gamma"))
        }
    }

    @Test
    fun `concurrent gives, takes and opens of one balance end at the exact total`() = runTest {
        val playerId = UUID.randomUUID()
        val crateId = "legendary"
        withStorage { storage ->
            val keys = KeyServiceImpl(mockk<CrateManager>(), storage, mockk<Dispatcher>())
            val pity = StorageBackedPityTracker(storage)
            keys.setVirtualKeys(playerId, crateId, RACE_START)

            val pityCounts = RaceRunner.race(RACE_CONTENDERS * 3) { index ->
                runBlocking {
                    when (index % 3) {
                        0 -> {
                            keys.giveVirtualKeys(playerId, crateId, RACE_GIVE)
                            null
                        }
                        1 -> {
                            keys.takeVirtualKeys(playerId, crateId, RACE_TAKE)
                            null
                        }
                        else -> {
                            assertTrue(storage.tryConsumeVirtualKeys(playerId, crateId, 1))
                            pity.increment(playerId, crateId)
                        }
                    }
                }
            }.filterNotNull()

            val expected = RACE_START + RACE_CONTENDERS * (RACE_GIVE - RACE_TAKE - 1)
            assertEquals(expected, keys.getVirtualKeys(playerId, crateId))
            assertEquals(RACE_CONTENDERS, pity.current(playerId, crateId))
            assertEquals((1..RACE_CONTENDERS).toList(), pityCounts.sorted())
        }
    }

    @Test
    fun `concurrent gives to a balance that has no row yet lose no key`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            val keys = KeyServiceImpl(mockk<CrateManager>(), storage, mockk<Dispatcher>())

            RaceRunner.race(RACE_CONTENDERS) { runBlocking { keys.giveVirtualKeys(playerId, "fresh", RACE_GIVE) } }

            assertEquals(RACE_CONTENDERS * RACE_GIVE, keys.getVirtualKeys(playerId, "fresh"))
        }
    }

    @Test
    fun `a take never restores a key that an open consumed at the same time`() = runTest {
        val playerId = UUID.randomUUID()
        val crateId = "legendary"
        val start = RACE_CONTENDERS / 2
        withStorage { storage ->
            val keys = KeyServiceImpl(mockk<CrateManager>(), storage, mockk<Dispatcher>())
            keys.setVirtualKeys(playerId, crateId, start)

            val opened = RaceRunner.race(RACE_CONTENDERS * 2) { index ->
                runBlocking {
                    if (index % 2 == 0) {
                        storage.tryConsumeVirtualKeys(playerId, crateId, 1)
                    } else {
                        keys.takeVirtualKeys(playerId, crateId, 1)
                        false
                    }
                }
            }.count { it }

            assertEquals(0, keys.getVirtualKeys(playerId, crateId))
            assertTrue(opened <= start) { "$opened opens consumed keys from a balance of $start" }
        }
    }

    @Test
    fun `writing the value a row already holds keeps it`() = runTest {
        val playerId = UUID.randomUUID()
        val crateId = "legendary"
        val openAt = Instant.parse("2026-02-03T04:05:06.007Z")
        withStorage { storage ->
            repeat(2) {
                storage.setVirtualKeys(playerId, crateId, 6)
                storage.setPityCount(playerId, crateId, 2)
                storage.setCooldown(playerId, crateId, openAt)
            }
            storage.setVirtualKeys(playerId, crateId, -1)

            assertEquals(0, storage.getVirtualKeys(playerId, crateId))
            assertEquals(2, storage.getPityCount(playerId, crateId))
            assertEquals(openAt, storage.getCooldown(playerId, crateId))
            assertNull(storage.getCooldown(playerId, "other"))
            assertEquals(0, storage.getPityCount(playerId, "other"))
        }
    }

    @Test
    fun `createOrGetOpenOperation reuses request id for idempotency`() = runTest {
        val playerId = UUID.randomUUID()
        val crateId = "legendary"
        withStorage { storage ->
            val first = storage.createOrGetOpenOperation(
                OpenOperationCreate(
                    operationId = "op-1",
                    requestId = "req-1",
                    uuid = playerId,
                    crateId = crateId,
                    keyType = KeyType.Virtual,
                ),
            )
            val second = storage.createOrGetOpenOperation(
                OpenOperationCreate(
                    operationId = "op-2",
                    requestId = "req-1",
                    uuid = playerId,
                    crateId = crateId,
                    keyType = KeyType.Virtual,
                ),
            )
            assertEquals(first.operationId, second.operationId)
            assertEquals(OpenOperationState.CREATED, second.state)
            assertEquals(1, storage.listRecentOpenOperations(10).size)
        }
    }

    @Test
    fun `createOrGetOpenOperation returns the operation that already has the operation id`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            val first = storage.createOrGetOpenOperation(
                OpenOperationCreate("op-1", null, playerId, "legendary", KeyType.Physical),
            )
            storage.updateOpenOperation("op-1", OpenOperationState.DELIVERED, prizeId = "p1")

            val again = storage.createOrGetOpenOperation(
                OpenOperationCreate("op-1", null, playerId, "legendary", KeyType.Physical),
            )

            assertEquals(first.createdAt, again.createdAt)
            assertEquals(OpenOperationState.DELIVERED, again.state)
            assertEquals("p1", again.prizeId)
            assertEquals(KeyType.Physical, again.keyType)
            assertEquals(1, storage.listRecentOpenOperations(10).size)
        }
    }

    @Test
    fun `createOrGetOpenOperation accepts interaction request ids longer than legacy operation id limit`() = runTest {
        val playerId = UUID.randomUUID()
        val crateId = "slate"
        val requestId = "interact:$playerId:$crateId:12345678901234567890"
        assertTrue(requestId.length > 64)
        withStorage { storage ->
            val operation = storage.createOrGetOpenOperation(
                OpenOperationCreate(
                    operationId = requestId,
                    requestId = requestId,
                    uuid = playerId,
                    crateId = crateId,
                    keyType = KeyType.Physical,
                ),
            )
            storage.appendOpenOperationStep(operation.operationId, OpenOperationState.KEY_CONSUMED, "key consumed")

            assertEquals(requestId, operation.operationId)
            assertEquals(requestId, operation.requestId)
            val found = storage.findOpenOperationByRequest(requestId, playerId, crateId)
            assertEquals(operation, found)
            assertNull(storage.findOpenOperationByRequest(requestId, UUID.randomUUID(), crateId))
        }
    }

    @Test
    fun `open operation updates and audit list work`() = runTest {
        val playerId = UUID.randomUUID()
        val crateId = "legendary"
        withStorage { storage ->
            val created = storage.createOrGetOpenOperation(
                OpenOperationCreate(
                    operationId = "op-10",
                    requestId = null,
                    uuid = playerId,
                    crateId = crateId,
                    keyType = KeyType.Virtual,
                ),
            )
            val updated = storage.updateOpenOperation(
                operationId = created.operationId,
                state = OpenOperationState.DELIVERED,
                prizeId = "p1",
                errorMessage = null,
            )
            storage.appendOpenOperationStep(created.operationId, OpenOperationState.DELIVERED, "done")

            assertEquals(OpenOperationState.DELIVERED, updated.state)
            assertEquals("p1", updated.prizeId)
            assertEquals(created.createdAt, updated.createdAt)
            val recent = storage.listRecentOpenOperations(5)
            assertEquals(listOf(updated), recent)

            val failed = storage.updateOpenOperation(created.operationId, OpenOperationState.FAILED, errorMessage = "boom")
            assertEquals(OpenOperationState.FAILED, failed.state)
            assertNull(failed.prizeId)
            assertEquals("boom", failed.errorMessage)
            assertThrows<NoSuchElementException> {
                storage.updateOpenOperation("missing", OpenOperationState.FAILED)
            }
        }
    }

    @Test
    fun `latest open and aggregate counters are queryable`() = runTest {
        val alpha = UUID.randomUUID()
        val beta = UUID.randomUUID()
        withStorage { storage ->
            storage.logOpen(alpha, "astral", "p1", "Astral Blade", KeyType.Virtual)
            storage.logOpen(beta, "astral", "p2", "Astral Crown", KeyType.Physical)
            storage.logOpen(alpha, "nebula", "p3", "Nebula Dust", KeyType.Virtual)

            val latestAstral = storage.getLatestOpen("astral")
            assertNotNull(latestAstral)
            assertEquals(beta, latestAstral!!.uuid)
            assertEquals("Astral Crown", latestAstral.prizeName)
            assertEquals(KeyType.Physical, latestAstral.keyType)

            val latestAlphaAstral = storage.getLatestOpen(alpha, "astral")
            assertNotNull(latestAlphaAstral)
            assertEquals("Astral Blade", latestAlphaAstral!!.prizeName)
            assertNull(storage.getLatestOpen(beta, "nebula"))
            assertNull(storage.getLatestOpen("void"))

            assertEquals(2, storage.countTotalOpens(alpha))
            assertEquals(2, storage.countTotalOpens("astral"))
            assertEquals(0, storage.countTotalOpens("void"))

            val winners = storage.listRecentWinners("astral", 5)
            assertEquals(listOf(beta, alpha), winners.map { it.uuid })

            val history = storage.listOpenHistory(alpha, 10)
            assertEquals(listOf("p3", "p1"), history.map { it.prizeId })
            assertEquals(listOf("p3"), storage.listOpenHistory(alpha, 1).map { it.prizeId })
        }
    }

    @Test
    fun `diagnostics give the database, its pools and the driver of its connections, and no server value`() = runTest {
        val expectedDriver = database.connect().use { "${it.metaData.driverName} ${it.metaData.driverVersion}" }
        val storage = TaffyStorage(storagePlugin(dataPath), ErrorReports(), database.settings)
        storage.initialize()
        val lines = try {
            storage.diagnosticsOnceDriverRead()
        } finally {
            storage.shutdown()
        }

        val pools = if (database.dialect == Dialect.SQLITE) listOf("Write pool", "Read pool") else listOf("Pool")
        assertEquals(listOf("Database", "State") + pools + "Driver", lines.map { it.label() })
        assertEquals(DATABASE_NAMES.getValue(database.dialect), lines[0].value())
        assertEquals("open", lines[1].value())
        assertEquals(expectedDriver, lines.last().value())
        assertHoldsNoServerValue(lines, database.settings)
        val closed = storage.diagnostics()
        assertEquals("closed", closed[1].value())
        assertEquals(expectedDriver, closed.last().value())
    }

    @Test
    fun `a start the database refuses gives the failed-to-start line and no server value`() = runTest {
        val refused = refusedSettings()
        val storage = TaffyStorage(storagePlugin(dataPath), ErrorReports(), refused)

        val failure = assertThrows<Exception> { storage.initialize() }

        assertTrue(TaffyStorage.isDatabaseFailure(failure)) { failure.stackTraceToString() }
        val lines = storage.diagnostics()
        assertEquals(1, lines.size) { lines.toString() }
        assertTrue(lines.single().plain().startsWith("State: failed to start: ")) { lines.toString() }
        assertHoldsNoServerValue(lines, refused)
        storage.shutdown()
    }

    @Test
    fun `slate backup copies a SQLite database, and on a database server names the server's own tools`() = runTest {
        withStorage { storage ->
            storage.setVirtualKeys(UUID.randomUUID(), "alpha", 3)

            val (sender, messages) = runSlateCommand("slate backup", storage)

            if (database.dialect == Dialect.SQLITE) {
                val copies = dataPath.resolve("backups").listDirectoryEntries()
                assertEquals(1, copies.size) { copies.toString() }
                assertTrue(copies.single().name.matches(Regex("""manual-admin-\d{8}-\d{6}\.db"""))) { copies.toString() }
                verify { messages.send(sender, MessageKeys.BACKUP_CREATED, mapOf("file" to copies.single().fileName)) }
            } else {
                val name = DATABASE_NAMES.getValue(database.dialect)
                verify { messages.send(sender, MessageKeys.BACKUP_SERVER_DATABASE, mapOf("database" to name)) }
                assertFalse(Files.exists(dataPath.resolve("backups")))
            }
        }
    }

    @Test
    fun `slate restore restores a SQLite backup, and on a database server names the server's own tools`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            storage.setVirtualKeys(playerId, "alpha", 9)
            val copy = if (database.dialect == Dialect.SQLITE) storage.backup(AdminActions.BACKUP_LABEL) else null
            storage.setVirtualKeys(playerId, "alpha", 2)
            val name = copy?.name ?: "slate-1765793700.db.bak"

            val (sender, messages) = runSlateCommand("slate restore $name", storage)

            if (copy != null) {
                verify { messages.send(sender, MessageKeys.RESTORE_STARTED, mapOf("file" to name)) }
                verify { messages.send(sender, MessageKeys.RESTORE_RESTORED, match { it["file"] == name }) }
                assertEquals(9, storage.getVirtualKeys(playerId, "alpha"))
            } else {
                val serverName = DATABASE_NAMES.getValue(database.dialect)
                verify { messages.send(sender, MessageKeys.RESTORE_SERVER_DATABASE, mapOf("database" to serverName)) }
                assertEquals(2, storage.getVirtualKeys(playerId, "alpha"))
            }
        }
    }

    /**
     * Runs [command] through Slate's command tree as a sender with every permission, with [storage] as the storage of
     * the enabled Slate, and waits for the coroutines the command launched. Returns the sender and the messages Slate
     * sent through.
     */
    private suspend fun runSlateCommand(command: String, storage: TaffyStorage): Pair<CommandSender, SlateMessages> {
        val messages = mockk<SlateMessages>(relaxed = true)
        val plugin = mockk<SlatePlugin>()
        every { plugin.storageService } returns storage
        val sender = mockk<CommandSender>()
        every { sender.hasPermission(any<String>()) } returns true
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        val launched = SupervisorJob()
        mockkObject(SlateAPI)
        try {
            every { SlateAPI.plugin() } returns plugin
            every { SlateAPI.messages() } returns messages
            every { SlateAPI.pluginScope() } returns CoroutineScope(launched + Dispatchers.IO)
            every { SlateAPI.anchorService() } returns null
            every { SlateAPI.displayService() } returns null
            val dispatcher = CommandDispatcher<CommandSourceStack>()
            dispatcher.root.addChild(SlateCommands.adminRoot())
            dispatcher.execute(command, source)
            launched.children.toList().forEach { it.join() }
        } finally {
            unmockkObject(SlateAPI)
        }
        return sender to messages
    }

    /** Settings the database refuses: on SQLite a database file that is a folder, on a server a wrong password. */
    private fun refusedSettings(): StorageSettings {
        val server = database.settings.server()
        if (server == null) {
            Files.createDirectories(dataPath.resolve(SQLITE_FILE))
            return database.settings
        }
        return StorageSettings.server(
            database.dialect,
            StorageSettings.Server.of(
                server.host(),
                server.port(),
                server.database(),
                server.user(),
                "not-the-password-${UUID.randomUUID()}",
                StorageSettings.SslMode.DISABLE,
            ),
        )
    }

    /** Checks that no line names the server's host, user or password, or the path of a SQLite database. */
    private fun assertHoldsNoServerValue(lines: List<DiagnosticReport.Line>, settings: StorageSettings) {
        val text = lines.joinToString("\n") { it.plain() }
        val server = settings.server()
        if (server == null) {
            assertFalse(text.contains(dataPath.toAbsolutePath().toString())) { text }
            assertFalse(text.contains(SQLITE_FILE)) { text }
            return
        }
        assertFalse(text.contains(server.host(), ignoreCase = true)) { text }
        assertFalse(text.contains(server.user())) { text }
        assertFalse(text.contains(server.password())) { text }
    }

    private suspend fun withStorage(block: suspend (TaffyStorage) -> Unit) {
        val storage = TaffyStorage(storagePlugin(dataPath), ErrorReports(), database.settings)
        try {
            storage.initialize()
            block(storage)
        } finally {
            storage.shutdown()
        }
    }

    private companion object {
        const val RACE_CONTENDERS = 100
        const val RACE_START = 1_000
        const val RACE_GIVE = 5
        const val RACE_TAKE = 2

        val DATABASE_NAMES = mapOf(
            Dialect.SQLITE to "SQLite",
            Dialect.MYSQL to "MySQL",
            Dialect.MARIADB to "MariaDB",
            Dialect.POSTGRES to "PostgreSQL",
        )

        val SLATE_TABLES = setOf(
            "virtual_keys",
            "pity",
            "cooldowns",
            "open_log",
            "pending_prizes",
            "crate_anchors",
            "open_operations",
            "open_operation_steps",
            "slate_currencies",
            "slate_currency_balances",
            "slate_currency_transactions",
        )
    }
}
