package so.alaz.slate.opening

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.bukkit.Bukkit
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.inventory.PlayerInventory
import org.bukkit.plugin.PluginManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.crate.CrateCost
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.CrateType
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.PityConfig
import so.alaz.slate.crate.Prize
import so.alaz.slate.key.KeyService
import so.alaz.slate.key.KeyType
import so.alaz.slate.prize.PityTracker
import so.alaz.slate.prize.PrizeEngine
import so.alaz.slate.storage.OpenOperation
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.PrizeSnapshot
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.EconomyResult
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.ThreadTag

class OpeningPipelineCurrencyTest {
    private val logged = CopyOnWriteArrayList<LogRecord>()
    private val player = mockPlayer()
    private val playerId = player.uniqueId
    private val keyService = mockk<KeyService>()
    private val prizeEngine = mockk<PrizeEngine>()
    private val pityTracker = mockk<PityTracker>()
    private val storage = mockk<StorageService>(relaxed = true)
    private val dispatcher = SplitDispatcher()
    private val economy = FakeVaultEconomy(dispatcher)
    private val crate = crateWithCosts(BigDecimal("25"))
    private val prize = crate.prizes.single()

    @BeforeEach
    fun setUp() {
        mockkStatic(Bukkit::class)
        every { Bukkit.getPluginManager() } returns mockk<PluginManager>(relaxed = true)
        every { Bukkit.getPlayer(playerId) } returns player
        val logger = Logger.getAnonymousLogger().apply {
            useParentHandlers = false
            addHandler(object : Handler() {
                override fun publish(record: LogRecord) {
                    logged += record
                }

                override fun flush() = Unit

                override fun close() = Unit
            })
        }
        LogUtil.init(logger, ErrorReports())
        stubReceipts(storage)
        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        coEvery { keyService.countKeys(player, any(), any()) } returns 1
        coEvery { keyService.consumeKey(player, any(), any()) } returns true
        coEvery { storage.addVirtualKeys(any(), any(), any()) } returns Unit
        coEvery { prizeEngine.select(any(), null, 0) } returns selection(prize)
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(Bukkit::class)
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports())
    }

    @Test
    fun `a paid opening consumes the key, records it, then withdraws on the economy's thread`() = runTest {
        val result = pipeline().execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Success(prize.id), result)
        assertEquals(listOf(BigDecimal("25")), economy.withdraws)
        assertEquals(0, BigDecimal("75").compareTo(economy.balanceOf(playerId)))
        assertEquals(emptyList<BigDecimal>(), economy.deposits)
        assertTrue(dispatcher.global.tags().all { it == ThreadTag.GLOBAL })
        coVerifyOrder {
            storage.recordOpenOperation(match { it.state == OpenOperationState.KEY_CONSUMED && it.keysDebited == 1 }, true)
            storage.advanceOpenOperation(
                any(),
                setOf(OpenOperationState.KEY_CONSUMED),
                match { it.to == OpenOperationState.CHARGING && it.step == "currency_withdraw started total=25" },
            )
            storage.advanceOpenOperation(
                any(),
                setOf(OpenOperationState.CHARGING),
                match {
                    it.to == OpenOperationState.KEY_CONSUMED && it.step == "currency_withdraw success count=1" &&
                        it.update.amountCharged?.compareTo(BigDecimal("25")) == 0
                },
            )
            storage.advanceOpenOperation(
                any(),
                setOf(OpenOperationState.KEY_CONSUMED),
                match { it.to == OpenOperationState.PRIZE_SELECTED && it.prizeId == prize.id },
            )
        }
    }

    @Test
    fun `a balance that does not cover the cost fails before the key is consumed`() = runTest {
        val poor = FakeVaultEconomy(dispatcher, BigDecimal("10"))

        val result = pipeline(poor).execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.INSUFFICIENT_CURRENCY), result)
        coVerify(exactly = 0) { keyService.consumeKey(any(), any(), any()) }
        coVerify(exactly = 0) { storage.recordOpenOperation(match { it.state == OpenOperationState.KEY_CONSUMED }, any()) }
        assertEquals(emptyList<BigDecimal>(), poor.withdraws)
    }

    @Test
    fun `a player without a key makes no economy call`() = runTest {
        coEvery { keyService.countKeys(player, any(), any()) } returns 0

        val result = pipeline().execute(player, crate, KeyType.Virtual)

        assertEquals(FailureReason.NO_KEY, (result as OpeningResult.Failure).reason)
        assertEquals(0, economy.reads)
        assertEquals(emptyList<ThreadTag>(), dispatcher.global.tags())
    }

    @Test
    fun `a cost with no economy registered with Vault fails before the key is consumed`() = runTest {
        val pipeline = OpeningPipeline(keyService, prizeEngine, pityTracker, storage, dispatcher, CrateEligibilityService())

        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.PAYMENT_FAILED), result)
        coVerify(exactly = 0) { keyService.consumeKey(any(), any(), any()) }
        coVerify(exactly = 0) { storage.recordOpenOperation(match { it.state == OpenOperationState.KEY_CONSUMED }, any()) }
    }

    @Test
    fun `a request replay does not charge twice`() = runTest {
        val delivered = openOperation(OpenOperationState.DELIVERED, requestId = "cmd:test").copy(prizeId = prize.id)
        coEvery { storage.findOpenOperationByRequest("cmd:test", playerId, crate.id) } returnsMany listOf(null, delivered)
        val pipeline = pipeline()

        assertEquals(OpeningResult.Success(prize.id), pipeline.execute(player, crate, KeyType.Virtual, requestId = "cmd:test"))
        assertEquals(OpeningResult.Success(prize.id), pipeline.execute(player, crate, KeyType.Virtual, requestId = "cmd:test"))

        assertEquals(listOf(BigDecimal("25")), economy.withdraws)
    }

    @Test
    fun `a withdraw the economy does not move refunds the key and logs the crate file and the setting`() = runTest {
        economy.withdrawAnswer = { _, _, start ->
            start.asBoolean
            EconomyResult.failed("account frozen")
        }

        val result = pipeline().execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.PAYMENT_FAILED), result)
        coVerify(exactly = 1) { storage.addVirtualKeys(playerId, crate.id, 1) }
        coVerify(exactly = 0) { prizeEngine.select(any(), any(), any()) }
        coVerify { storage.advanceOpenOperation(any(), any(), match { it.to == OpenOperationState.FAILED && it.errorMessage == "currency withdraw failed: FAILED account frozen" }) }
        assertEquals(BigDecimal("100.00"), economy.balanceOf(playerId))
        val warning = logged.single { it.level == Level.WARNING }.message
        assertTrue(warning.contains("crates/astral.yml"), warning)
        assertTrue(warning.contains("costs[0].amount"), warning)
    }

    @Test
    fun `a balance spent between the check and the withdraw refunds the key and reads insufficient currency`() = runTest {
        economy.withdrawAnswer = { _, _, _ -> EconomyResult.of(EconomyResult.Status.INSUFFICIENT) }

        val result = pipeline().execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.INSUFFICIENT_CURRENCY), result)
        coVerify(exactly = 1) { storage.addVirtualKeys(playerId, crate.id, 1) }
        val warning = logged.single { it.level == Level.WARNING }.message
        assertTrue(warning.contains("crates/astral.yml") && warning.contains("costs[0].amount"), warning)
    }

    @Test
    fun `a withdraw that throws a linkage error refunds the key`() = runTest {
        economy.withdrawAnswer = { _, _, _ -> throw NoClassDefFoundError("net/milkbowl/vault/economy/Economy") }

        val result = pipeline().execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.PAYMENT_FAILED), result)
        coVerify(exactly = 1) { storage.addVirtualKeys(playerId, crate.id, 1) }
        coVerify { storage.advanceOpenOperation(any(), any(), match { it.to == OpenOperationState.FAILED && it.errorMessage == "currency withdraw failed before it started" }) }
    }

    @Test
    fun `a charged opening whose withdraw cannot be recorded gives the money and the key back and selects no prize`() = runTest {
        coEvery {
            storage.advanceOpenOperation(any(), setOf(OpenOperationState.CHARGING), match { it.to == OpenOperationState.KEY_CONSUMED })
        } throws IllegalStateException("storage is not running")

        val result = pipeline().execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.PAYMENT_FAILED), result)
        assertEquals(listOf(BigDecimal("25")), economy.withdraws)
        assertEquals(listOf(BigDecimal("25")), economy.deposits)
        coVerify(exactly = 1) { storage.addVirtualKeys(playerId, crate.id, 1) }
        coVerify(exactly = 0) { prizeEngine.select(any(), any(), any()) }
        coVerify {
            storage.advanceOpenOperation(
                any(),
                setOf(OpenOperationState.REFUNDING),
                match { it.to == OpenOperationState.FAILED && it.errorMessage == "currency withdraw not recorded as done" },
            )
        }
        assertTrue(logged.any { it.level == Level.SEVERE }, "the failed write is logged")
    }

    @Test
    fun `a charged opening whose pity cannot be counted selects its prize without pity`() = runTest {
        val pityCrate = crate.copy(pityConfig = PityConfig(enabled = true, opensRequired = 1, guaranteedTier = "rare"))
        coEvery { pityTracker.increment(any(), any()) } throws IllegalStateException("storage is not running")
        coEvery { prizeEngine.select(pityCrate, null, 0) } returns selection(prize)

        val result = pipeline().execute(player, pityCrate, KeyType.Virtual)

        assertEquals(OpeningResult.Success(prize.id), result)
        coVerify(exactly = 1) { pityTracker.increment(playerId, pityCrate.id) }
        coVerify(exactly = 0) { storage.addVirtualKeys(any(), any(), any()) }
    }

    @Test
    fun `a charged opening whose prize selection fails refunds the key and the cost and logs the player, the crate and the amount charged`() = runTest {
        coEvery { prizeEngine.select(any(), any(), any()) } throws IllegalStateException("no prize table")

        val result = pipeline().execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_FAILED), result)
        assertEquals(listOf(BigDecimal("25")), economy.withdraws)
        val error = logged.single { it.level == Level.SEVERE }.message
        assertTrue(error.contains("CurrencyTester") && error.contains("astral") && error.contains("charging 25"), error)
        assertEquals(listOf(BigDecimal("25")), economy.deposits)
        coVerify(exactly = 1) { storage.addVirtualKeys(playerId, crate.id, 1) }
        coVerify {
            storage.advanceOpenOperation(
                any(),
                setOf(OpenOperationState.REFUNDING),
                match { it.to == OpenOperationState.FAILED && it.errorMessage == "prize selection failed" },
            )
        }
    }

    @Test
    fun `an amount the economy refuses refunds the key and logs the crate file and the setting`() = runTest {
        economy.withdrawAnswer = { _, amount, _ -> throw IllegalArgumentException("$amount has more than 2 decimals") }

        val result = pipeline().execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.PAYMENT_FAILED), result)
        coVerify(exactly = 1) { storage.addVirtualKeys(playerId, crate.id, 1) }
        coVerify { storage.advanceOpenOperation(any(), any(), match { it.to == OpenOperationState.FAILED && it.errorMessage == "currency withdraw refused the amount at costs[0].amount" }) }
        val warning = logged.single { it.level == Level.WARNING }.message
        assertTrue(warning.contains("crates/astral.yml") && warning.contains("costs[0].amount"), warning)
    }

    @Test
    fun `a withdraw that fails after it started refunds the key and asks staff to check the balance`() = runTest {
        economy.withdrawAnswer = { _, _, start ->
            start.asBoolean
            throw IllegalStateException("economy crashed")
        }

        val result = pipeline().execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.PAYMENT_FAILED), result)
        coVerify(exactly = 1) { storage.addVirtualKeys(playerId, crate.id, 1) }
        val error = logged.single { it.level == Level.SEVERE }.message
        assertTrue(error.contains("may have moved") && error.contains("Check the balance"), error)
    }

    @Test
    fun `a later cost that is not charged gives back the earlier ones in the same task`() = runTest {
        val twoCosts = crateWithCosts(BigDecimal("10"), BigDecimal("20"))
        economy.withdrawAnswer = { _, amount, start ->
            start.asBoolean
            if (amount.compareTo(BigDecimal("20")) == 0) EconomyResult.of(EconomyResult.Status.UNSUPPORTED) else EconomyResult.ok()
        }

        val result = pipeline().execute(player, twoCosts, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.PAYMENT_FAILED), result)
        assertEquals(listOf(BigDecimal("10"), BigDecimal("20")), economy.withdraws)
        assertEquals(listOf(BigDecimal("10")), economy.deposits)
        assertEquals(listOf(ThreadTag.GLOBAL, ThreadTag.GLOBAL), dispatcher.global.tags())
        coVerify(exactly = 1) { storage.addVirtualKeys(playerId, twoCosts.id, 1) }
    }

    @Test
    fun `slate disabling after the key is consumed refunds the key and moves no money`() = runTest {
        stubReceipts(storage) { dispatcher.refuse() }

        val result = pipeline().execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.PAYMENT_FAILED), result)
        assertEquals(emptyList<BigDecimal>(), economy.withdraws)
        assertEquals(BigDecimal("100.00"), economy.balanceOf(playerId))
        coVerify(exactly = 1) { storage.addVirtualKeys(playerId, crate.id, 1) }
        coVerify { storage.advanceOpenOperation(any(), any(), match { it.to == OpenOperationState.FAILED && it.errorMessage == "currency withdraw not run: the economy's thread took no task" }) }
        coVerify(exactly = 0) { prizeEngine.select(any(), any(), any()) }
        val warning = logged.single { it.level == Level.WARNING }.message
        assertTrue(warning.contains("crates/astral.yml") && warning.contains("costs[0].amount"), warning)
    }

    @Test
    fun `slate disabling after a physical key is consumed gives it back as a virtual key`() = runTest {
        coEvery { keyService.consumeKey(player, crate, KeyType.Physical) } answers {
            dispatcher.refuse()
            true
        }
        coEvery { keyService.givePhysicalKeys(player, crate, 1) } throws so.alaz.taffy.platform.EntityUnavailableException(player.uniqueId)

        val result = pipeline().execute(player, crate, KeyType.Physical)

        assertEquals(OpeningResult.Failure(FailureReason.PAYMENT_FAILED), result)
        assertEquals(emptyList<BigDecimal>(), economy.withdraws)
        coVerify(exactly = 1) { storage.addVirtualKeys(playerId, crate.id, 1) }
    }

    @Test
    fun `an opening cancelled while its balance is read consumes no key and moves no money`() = runTest {
        dispatcher.global.hold()
        val pipeline = pipeline()
        val opening = async { pipeline.execute(player, crate, KeyType.Virtual) }
        testScheduler.runCurrent()
        assertEquals(1, dispatcher.global.held())

        opening.cancel()
        opening.join()
        dispatcher.global.runHeld()

        coVerify(exactly = 0) { keyService.consumeKey(any(), any(), any()) }
        coVerify(exactly = 0) { storage.recordOpenOperation(match { it.state == OpenOperationState.KEY_CONSUMED }, any()) }
        assertEquals(emptyList<BigDecimal>(), economy.withdraws)
        coVerify {
            storage.recordOpenOperation(
                match { it.state == OpenOperationState.FAILED && it.errorMessage == "cancelled before the key was consumed" },
                false,
            )
        }
    }

    @Test
    fun `an opening cancelled while its withdraw waits is charged once and records its prize`() = runTest {
        stubReceipts(storage) { dispatcher.global.hold() }
        val pipeline = pipeline()
        val opening = async { pipeline.execute(player, crate, KeyType.Virtual) }
        testScheduler.runCurrent()
        assertEquals(1, dispatcher.global.held())

        opening.cancel()
        testScheduler.runCurrent()
        dispatcher.global.runHeld()
        opening.join()

        assertEquals(listOf(BigDecimal("25")), economy.withdraws)
        coVerify(exactly = 0) { storage.addVirtualKeys(any(), any(), any()) }
        coVerify { storage.advanceOpenOperation(any(), any(), match { it.to == OpenOperationState.DELIVERED && it.prizeId == prize.id }) }
    }

    @Test
    fun `an opening cancelled while its withdraw waits as slate disables refunds the key and moves no money`() = runTest {
        stubReceipts(storage) { dispatcher.global.hold() }
        val pipeline = pipeline()
        val opening = async { pipeline.execute(player, crate, KeyType.Virtual) }
        testScheduler.runCurrent()
        assertEquals(1, dispatcher.global.held())

        opening.cancel()
        dispatcher.refuse()
        opening.join()

        assertEquals(emptyList<BigDecimal>(), economy.withdraws)
        assertEquals(BigDecimal("100.00"), economy.balanceOf(playerId))
        coVerify(exactly = 1) { storage.addVirtualKeys(playerId, crate.id, 1) }
        coVerify { storage.advanceOpenOperation(any(), any(), match { it.to == OpenOperationState.FAILED && it.errorMessage == "currency withdraw not run: the economy's thread took no task" }) }
    }

    @Test
    fun `an opening cancelled after the charge keeps the money and the prize pending`() = runTest {
        val itemCrate = crate.copy(prizes = listOf(prize.copy(commands = listOf("say %player%"))))
        coEvery { prizeEngine.select(itemCrate, null, 0) } answers {
            dispatcher.players.hold()
            selection(itemCrate.prizes.single())
        }
        val pipeline = pipeline()
        val opening = async { pipeline.execute(player, itemCrate, KeyType.Virtual) }
        testScheduler.runCurrent()

        opening.cancel()
        opening.join()
        dispatcher.refuse()

        assertEquals(listOf(BigDecimal("25")), economy.withdraws)
        assertEquals(emptyList<BigDecimal>(), economy.deposits)
        coVerify(exactly = 0) { storage.addVirtualKeys(any(), any(), any()) }
        coVerify(exactly = 1) { storage.addPendingSnapshot(playerId, itemCrate.id, prize.id, PrizeSnapshot(commands = listOf("say %player%")), any()) }
    }

    @Test
    fun `the most a player can afford is the balance over the cost, bounded by the keys`() = runTest {
        coEvery { keyService.countKeys(player, any(), any()) } returns 10
        val pipeline = pipeline()

        assertEquals(4, pipeline.maxAffordable(player, crate, cap = 64))
        assertEquals(3, pipeline.maxAffordable(player, crate, cap = 3))
        coEvery { keyService.countKeys(player, any(), any()) } returns 2
        assertEquals(2, pipeline.maxAffordable(player, crate, cap = 64))
    }

    @Test
    fun `preflight reads payment failed when the economy's thread takes no task`() = runTest {
        dispatcher.global.refuse()

        val result = pipeline().preflight(player, crate)

        assertEquals(OpenPreflightResult.Blocked(FailureReason.PAYMENT_FAILED), result)
    }

    private fun pipeline(economy: FakeVaultEconomy = this.economy) = OpeningPipeline(
        keyService,
        prizeEngine,
        pityTracker,
        storage,
        dispatcher,
        CrateEligibilityService(),
        economy = { economy },
        crateFile = { "plugins/Slate/crates/$it.yml" },
    )

    private fun mockPlayer(): Player {
        val world = mockk<World>(relaxed = true)
        every { world.name } returns "world"
        val inventory = mockk<PlayerInventory>(relaxed = true)
        val player = mockk<Player>(relaxed = true)
        val playerId = UUID.randomUUID()
        every { player.uniqueId } returns playerId
        every { player.world } returns world
        every { player.name } returns "CurrencyTester"
        every { player.inventory } returns inventory
        every { player.hasPermission(any<String>()) } returns true
        every { inventory.addItem(*anyVararg()) } returns hashMapOf()
        return player
    }

    private fun openOperation(state: OpenOperationState, requestId: String? = null): OpenOperation =
        OpenOperation(
            operationId = UUID.randomUUID().toString(),
            requestId = requestId,
            uuid = player.uniqueId,
            crateId = "astral",
            keyType = KeyType.Virtual,
            state = state,
            prizeId = null,
            errorMessage = null,
            createdAt = Instant.now(),
            updatedAt = Instant.now(),
        )

    private fun crateWithCosts(vararg amounts: BigDecimal): CrateDefinition =
        CrateDefinition(
            id = "astral",
            name = "Astral",
            type = CrateType.Unknown,
            requiredKeys = 1,
            keyDefinition = KeyDefinition(
                name = "Astral Key",
                lore = emptyList(),
                material = org.bukkit.Material.TRIPWIRE_HOOK,
                customModelData = emptyList(),
                customItemId = null,
                provider = KeyProvider.Vanilla,
                providerItemId = null,
                glowing = false,
            ),
            costs = amounts.mapIndexed { index, amount ->
                CrateCost.CurrencyCost(amount = amount, setting = "costs[$index].amount")
            },
            prizes = listOf(
                Prize(
                    id = "p1",
                    name = "P1",
                    tier = null,
                    weight = 1,
                    broadcast = false,
                    broadcastMessage = "",
                    items = emptyList(),
                    commands = emptyList(),
                    messages = emptyList(),
                ),
            ),
        )
}
