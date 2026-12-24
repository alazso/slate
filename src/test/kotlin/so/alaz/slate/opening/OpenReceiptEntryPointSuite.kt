package so.alaz.slate.opening

import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.math.BigDecimal
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger
import kotlin.random.Random
import kotlinx.coroutines.test.runTest
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.bukkit.plugin.PluginManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.crate.CrateContentHash
import so.alaz.slate.crate.CrateCost
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.CrateType
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.PityConfig
import so.alaz.slate.crate.Prize
import so.alaz.slate.crate.PrizeGrant
import so.alaz.slate.crate.PrizeTier
import so.alaz.slate.key.KeyService
import so.alaz.slate.key.KeyServiceImpl
import so.alaz.slate.key.KeyType
import so.alaz.slate.prize.PrizeEngineImpl
import so.alaz.slate.prize.StorageBackedPityTracker
import so.alaz.slate.probability.ProbabilityEngine
import so.alaz.slate.probability.SelectionDefinition
import so.alaz.slate.probability.SelectionMode
import so.alaz.slate.probability.SelectionStructure
import so.alaz.slate.storage.DeliveryStep
import so.alaz.slate.storage.DeliveryStepStatus
import so.alaz.slate.storage.LimitReservation
import so.alaz.slate.storage.OpenOperation
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.TaffyStorage
import so.alaz.slate.storage.TestDatabase
import so.alaz.slate.storage.TestDatabaseSource
import so.alaz.slate.storage.storagePlugin
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.ErrorReports

/**
 * The receipt each entry point of an opening writes, on a new database [databases] makes for each test. `/slate open`
 * and the open button of the crate menu both call [OpenService.openById] with the amount 1, so one test of that call
 * covers both. A bulk open, from the command or the bulk confirm menu, calls it with a larger amount. A click on an
 * anchor without a key and a click with a held key open through [OpenService.openFromInteraction].
 */
@Tag("database")
abstract class OpenReceiptEntryPointSuite {
    @TempDir
    lateinit var dataPath: Path

    protected abstract fun databases(): TestDatabaseSource

    private lateinit var database: TestDatabase
    private lateinit var storage: TaffyStorage
    private lateinit var openService: OpenService
    private lateinit var player: Player
    private val dispatcher = SplitDispatcher()
    private val economy = FakeVaultEconomy(dispatcher)
    private val physicalKeys = AtomicInteger(0)
    private val keyItem = mockk<ItemStack>()
    private val crate = receiptCrate()

    @BeforeEach
    fun setUp() = runTest {
        LogUtil.init(Logger.getAnonymousLogger().apply { useParentHandlers = false }, ErrorReports())
        player = mockPlayer()
        mockkStatic(Bukkit::class)
        val pluginManager = mockk<PluginManager>(relaxed = true)
        val server = mockk<Server>(relaxed = true)
        every { Bukkit.getPluginManager() } returns pluginManager
        every { Bukkit.getServer() } returns server
        every { server.pluginManager } returns pluginManager
        val playerId = player.uniqueId
        every { Bukkit.getPlayer(playerId) } returns player
        every { Bukkit.getConsoleSender() } returns mockk<ConsoleCommandSender>(relaxed = true)
        every { Bukkit.dispatchCommand(any(), any()) } returns true

        database = databases().create(dataPath)
        storage = TaffyStorage(storagePlugin(dataPath), ErrorReports(), database.settings)
        storage.initialize()
        val crateManager = mockk<CrateManager>()
        every { crateManager.byId(crate.id) } returns crate
        val keys = keyService(KeyServiceImpl(crateManager, storage, dispatcher))
        val pipeline = OpeningPipeline(
            keys,
            PrizeEngineImpl(Random(41)),
            StorageBackedPityTracker(storage),
            storage,
            dispatcher,
            CrateEligibilityService(),
            economy = { economy },
        )
        openService = OpenService(crateManager, keys, pipeline)
    }

    @AfterEach
    fun tearDown() = runTest {
        storage.shutdown()
        unmockkStatic(Bukkit::class)
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports())
        clearAllMocks()
    }

    @Test
    fun `a single open from slate open or the crate menu writes a full receipt of a virtual key opening`() = runTest {
        storage.setVirtualKeys(player.uniqueId, crate.id, 2)

        val result = openService.openById(player, crate.id, 1) as OpenBatchResult.Executed

        assertEquals(1, result.opened)
        assertReceipt(receipts().single(), KeyType.Virtual, "cmd:", pulls = 0, pityBefore = 0, pityAfter = 1)
        assertEquals(1, storage.getVirtualKeys(player.uniqueId, crate.id))
    }

    @Test
    fun `a click on an anchor writes a full receipt of a virtual key opening`() = runTest {
        storage.setVirtualKeys(player.uniqueId, crate.id, 1)

        val result = openService.openFromInteraction(player, crate, null)

        assertTrue(result is OpeningResult.Success) { result.toString() }
        assertReceipt(receipts().single(), KeyType.Virtual, "interact:", pulls = 0, pityBefore = 0, pityAfter = 1)
        assertEquals(0, storage.getVirtualKeys(player.uniqueId, crate.id))
    }

    @Test
    fun `a click with a held key writes a full receipt whose first steps bracket the key removal`() = runTest {
        physicalKeys.set(2)

        val result = openService.openFromInteraction(player, crate, keyItem)

        assertTrue(result is OpeningResult.Success) { result.toString() }
        val receipt = receipts().single()
        assertReceipt(receipt, KeyType.Physical, "interact:", pulls = 0, pityBefore = 0, pityAfter = 1)
        assertEquals(1, physicalKeys.get())
        assertEquals(
            listOf("CREATED physical key removal started", "KEY_CONSUMED physical key removed"),
            steps(receipt.operationId).take(2),
        )
    }

    @Test
    fun `a bulk open writes a full receipt for each opening, the last one guaranteed by pity`() = runTest {
        storage.setVirtualKeys(player.uniqueId, crate.id, 3)

        val result = openService.openById(player, crate.id, 3) as OpenBatchResult.Executed

        assertEquals(3, result.opened)
        val receipts = receipts().sortedBy { it.limitReservations.single().used }
        assertEquals(3, receipts.size)
        assertReceipt(receipts[0], KeyType.Virtual, "cmd:", pulls = 0, pityBefore = 0, pityAfter = 1)
        assertReceipt(receipts[1], KeyType.Virtual, "cmd:", pulls = 1, pityBefore = 1, pityAfter = 2)
        assertReceipt(receipts[2], KeyType.Virtual, "cmd:", pulls = 2, pityBefore = 2, pityAfter = 0)
        assertEquals("rare", receipts[2].prizeId)
        assertEquals(3, receipts.map { it.requestId }.toSet().size)
        assertEquals(1, receipts.map { it.requestId!!.split(":")[3] }.toSet().size, "one batch id")
        assertEquals(0, storage.getVirtualKeys(player.uniqueId, crate.id))
        assertEquals(0, storage.getPityCount(player.uniqueId, crate.id))
        assertEquals(List(3) { BigDecimal("12.50") }, economy.withdraws)
    }

    /** Checks every field of [receipt], a delivered opening of [crate] by [player] with one key and the cost charged. */
    private fun assertReceipt(
        receipt: OpenOperation,
        keyType: KeyType,
        requestPrefix: String,
        pulls: Int,
        pityBefore: Int,
        pityAfter: Int,
    ) {
        assertEquals(OpenOperationState.DELIVERED, receipt.state)
        assertEquals(receipt.operationId, UUID.fromString(receipt.operationId).toString())
        assertTrue(receipt.requestId!!.startsWith("$requestPrefix${player.uniqueId}:${crate.id}:")) { receipt.requestId }
        assertNotEquals(receipt.operationId, receipt.requestId)
        assertEquals(player.uniqueId, receipt.uuid)
        assertEquals("Alex", receipt.playerName)
        assertEquals(crate.id, receipt.crateId)
        assertEquals(keyType, receipt.keyType)
        assertEquals(crate.contentHash, receipt.contentHash)
        assertEquals(ProbabilityEngine.SELECTOR_VERSION, receipt.selectorVersion)
        assertEquals(1, receipt.keysDebited)
        assertEquals(BigDecimal("12.5000"), receipt.amountCharged)
        assertEquals(pityBefore, receipt.pityBefore)
        assertEquals(pityAfter, receipt.pityAfter)
        assertEquals(listOf(LimitReservation(LimitReservation.MAX_PULLS, pulls, MAX_PULLS)), receipt.limitReservations)
        val rollValue = receipt.rollValue!!
        assertTrue(rollValue >= 0.0 && rollValue < 1.0) { "roll value $rollValue" }
        assertEquals(rollValue, Random(receipt.rollSeed!!).nextDouble(), "the seed draws the roll value first")
        assertEquals(CHANCES.getValue(receipt.prizeId!!), receipt.effectiveChance)
        assertEquals(
            listOf(
                DeliveryStep(DeliveryStep.CURRENCY_GRANT, DeliveryStepStatus.CONFIRMED, "5"),
                DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.CONFIRMED, "reward %player%"),
            ),
            receipt.deliverySteps,
        )
        assertNull(receipt.errorMessage)
        val firstStep = if (keyType == KeyType.Virtual) "KEY_CONSUMED key consumed" else "CREATED physical key removal started"
        assertEquals(firstStep, steps(receipt.operationId).first())
    }

    private suspend fun receipts(): List<OpenOperation> = storage.listRecentOpenOperations(500)

    /** The steps of the receipt [operationId], oldest first, each as its state and message. */
    private fun steps(operationId: String): List<String> =
        database.connect().use { connection ->
            connection.prepareStatement("SELECT state, message FROM open_operation_steps WHERE operation_id = ? ORDER BY id")
                .use { statement ->
                    statement.setString(1, operationId)
                    statement.executeQuery().use { result ->
                        buildList { while (result.next()) add("${result.getString(1)} ${result.getString(2)}") }
                    }
                }
        }

    /** [virtual] for virtual keys, and the count [physicalKeys] for physical keys of [crate], held as [keyItem]. */
    private fun keyService(virtual: KeyService): KeyService = object : KeyService by virtual {
        override suspend fun countKeys(player: Player, crate: CrateDefinition, type: KeyType): Int =
            if (type == KeyType.Physical) physicalKeys.get() else virtual.countKeys(player, crate, type)

        override suspend fun consumeKey(player: Player, crate: CrateDefinition, type: KeyType): Boolean {
            if (type == KeyType.Virtual) return virtual.consumeKey(player, crate, type)
            return physicalKeys.getAndUpdate { if (it >= crate.requiredKeys) it - crate.requiredKeys else it } >= crate.requiredKeys
        }

        override fun isKey(item: ItemStack): Boolean = item === keyItem

        override fun getCrateForKey(item: ItemStack): CrateDefinition? = if (item === keyItem) crate else null
    }

    private fun mockPlayer(): Player {
        val world = mockk<World>()
        every { world.name } returns "world"
        every { world.key } returns NamespacedKey.minecraft("overworld")
        every { world.environment } returns World.Environment.NORMAL
        val inventory = mockk<PlayerInventory>(relaxed = true)
        val player = mockk<Player>(relaxed = true)
        val playerId = UUID.randomUUID()
        every { player.uniqueId } returns playerId
        every { player.name } returns "Alex"
        every { player.world } returns world
        every { player.inventory } returns inventory
        every { player.hasPermission(any<String>()) } returns true
        return player
    }

    private companion object {
        const val MAX_PULLS = 10

        /** The chance each prize has in the draw that chooses it: the rare one is reached only through pity. */
        val CHANCES = mapOf("common-a" to 0.25, "common-b" to 0.75, "rare" to 1.0)

        fun receiptCrate(): CrateDefinition {
            fun prize(id: String, tier: String, weight: Int) = Prize(
                id = id,
                name = id,
                tier = tier,
                weight = weight,
                broadcast = false,
                broadcastMessage = "",
                items = emptyList(),
                commands = listOf("reward %player%"),
                messages = emptyList(),
                grants = listOf(PrizeGrant.CurrencyGrant(BigDecimal("5"), setting = "prizes.$id.grants[0].amount")),
            )
            return CrateDefinition(
                id = "astral",
                name = "Astral",
                type = CrateType.Unknown,
                requiredKeys = 1,
                maxPulls = MAX_PULLS,
                keyDefinition = KeyDefinition("Key", emptyList(), Material.TRIPWIRE_HOOK, emptyList(), null, KeyProvider.Vanilla, null, false),
                costs = listOf(CrateCost.CurrencyCost(BigDecimal("12.50"), setting = "costs[0].amount")),
                pityConfig = PityConfig(enabled = true, opensRequired = 3, guaranteedTier = "rare"),
                prizes = listOf(prize("common-a", "common", 1), prize("common-b", "common", 3), prize("rare", "rare", 1)),
                tiers = mapOf("common" to PrizeTier("common", "Common", 1), "rare" to PrizeTier("rare", "Rare", 0)),
                selection = SelectionDefinition(mode = SelectionMode.WEIGHTED, structure = SelectionStructure.TIERS),
                contentHash = CrateContentHash.of("name: Astral\n".toByteArray()),
            )
        }
    }
}
