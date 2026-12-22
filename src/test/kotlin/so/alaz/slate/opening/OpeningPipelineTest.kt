package so.alaz.slate.opening

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.papermc.paper.threadedregions.scheduler.EntityScheduler
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.function.Consumer
import java.util.logging.Logger
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import net.kyori.adventure.audience.Audience
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginManager
import org.bukkit.inventory.PlayerInventory
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.message.fakePlaceholderApi
import so.alaz.slate.crate.CrateCost
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.CrateLifecycleConfig
import so.alaz.slate.crate.CratePermissionRequirements
import so.alaz.slate.crate.CrateRequirements
import so.alaz.slate.crate.CrateState
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.CrateType
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.PityConfig
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.Prize
import so.alaz.slate.crate.PrizeGrant
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.event.CrateOpenPreEvent
import so.alaz.slate.key.KeyService
import so.alaz.slate.key.KeyType
import so.alaz.slate.prize.PityTracker
import so.alaz.slate.prize.PrizeEngine
import so.alaz.slate.storage.OpenOperation
import so.alaz.slate.player.ClaimService
import so.alaz.slate.player.ClaimSummary
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.PrizeSnapshot
import so.alaz.slate.storage.SnapshotItem
import so.alaz.slate.storage.SnapshotJson
import so.alaz.slate.storage.PendingPrize
import so.alaz.slate.storage.DeliveryStep
import so.alaz.slate.storage.DeliveryStepStatus
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.ItemUtil
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.EconomyResult
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.Scheduler
import so.alaz.taffy.platform.ThreadTag
import java.time.Instant

class OpeningPipelineTest {
    @TempDir
    lateinit var dataFolder: java.nio.file.Path

    private lateinit var player: Player
    private lateinit var inventory: PlayerInventory
    private lateinit var pluginManager: PluginManager
    private lateinit var slots: InventorySlots
    private val reported = CopyOnWriteArrayList<Pair<String, Throwable>>()

    @BeforeEach
    fun setup() {
        val reports = ErrorReports()
        reports.install({ source, error -> reported += source to error }, { source, error -> reported += source to error })
        LogUtil.init(Logger.getAnonymousLogger().apply { useParentHandlers = false }, reports)
        mockkStatic(Bukkit::class)
        mockkObject(ItemUtil)
        FakeItemCodec.install()

        val world = mockk<World>()
        every { world.name } returns "world"
        every { world.key } returns NamespacedKey.minecraft("overworld")
        every { world.environment } returns World.Environment.NORMAL

        inventory = mockk(relaxed = true)
        player = mockk(relaxed = true)
        every { player.uniqueId } returns UUID.randomUUID()
        every { player.world } returns world
        every { player.name } returns "TestPlayer"
        every { player.inventory } returns inventory
        every { player.hasPermission(any<String>()) } returns true
        every { Bukkit.getPlayer(player.uniqueId) } returns player

        pluginManager = mockk(relaxed = true)
        val server = mockk<Server>(relaxed = true)
        every { Bukkit.getPluginManager() } returns pluginManager
        every { Bukkit.getServer() } returns server
        every { server.pluginManager } returns pluginManager
        every { Bukkit.getConsoleSender() } returns mockk<ConsoleCommandSender>(relaxed = true)
        every { Bukkit.dispatchCommand(any(), any()) } returns true
        slots = InventorySlots(STORAGE_SLOTS)
        slots.install(inventory)
        every { inventory.maxStackSize } returns 99
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(Bukkit::class)
        unmockkObject(ItemUtil)
        FakeItemCodec.uninstall()
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports().apply { clear() })
    }

    @Test
    fun `no key returns failure before bukkit calls`() = runTest {
        val keyService = mockk<KeyService>()
        val prizeEngine = mockk<PrizeEngine>()
        val pityTracker = mockk<PityTracker>()
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        val crate = testCrate()
        coEvery { keyService.countKeys(player, crate, KeyType.Virtual) } returns 0
        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)

        val pipeline = OpeningPipeline(keyService, prizeEngine, pityTracker, storage, dispatcher, CrateEligibilityService())
        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.NO_KEY, requiredKeys = 1, availableKeys = 0), result)
        assertEquals(0, pipeline.completedOpenings())
    }

    @Test
    fun `insufficient keys returns amount-aware failure`() = runTest {
        val keyService = mockk<KeyService>()
        val prizeEngine = mockk<PrizeEngine>()
        val pityTracker = mockk<PityTracker>()
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        val crate = testCrate(allowedWorlds = emptySet()).copy(requiredKeys = 3)

        coEvery { keyService.countKeys(player, crate, KeyType.Virtual) } returns 1
        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)

        val pipeline = OpeningPipeline(keyService, prizeEngine, pityTracker, storage, dispatcher, CrateEligibilityService())
        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(
            OpeningResult.Failure(FailureReason.INSUFFICIENT_KEYS, requiredKeys = 3, availableKeys = 1),
            result,
        )
    }

    @Test
    fun `item delivery success logs open and cooldown`() = runTest {
        val keyService = mockk<KeyService>()
        val prizeEngine = mockk<PrizeEngine>()
        val pityTracker = mockk<PityTracker>()
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        val crate = testCrate(
            prize = Prize(
                id = "p-item",
                name = "Item Prize",
                tier = null,
                weight = 1,
                broadcast = false,
                broadcastMessage = "",
                items = listOf(so.alaz.slate.crate.PrizeItem("DIAMOND", amount = 3)),
                commands = emptyList(),
                messages = emptyList(),
            ),
        )
        val prize = crate.prizes.single()
        val playerId = player.uniqueId

        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        coEvery { keyService.countKeys(player, crate, KeyType.Virtual) } returns crate.requiredKeys
        coEvery { keyService.consumeKey(player, crate, KeyType.Virtual) } returns true
        coEvery { prizeEngine.select(crate, null, 0) } returns selection(prize)
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(mockk<ItemStack>(relaxed = true))
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)

        val pipeline = OpeningPipeline(keyService, prizeEngine, pityTracker, storage, dispatcher, CrateEligibilityService())
        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Success(prize.id), result)
        coVerify(exactly = 1) { storage.logOpen(playerId, crate.id, prize.id, prize.name, KeyType.Virtual) }
        coVerify(exactly = 1) { storage.setCooldown(playerId, crate.id, any()) }
        coVerify(exactly = 0) { storage.addPendingSnapshot(any(), any(), any(), any(), any()) }
        assertEquals(1, pipeline.completedOpenings())
    }

    @Test
    fun `an empty roll counts as one completed opening and a replayed delivered request counts none`() = runTest {
        val keyService = mockk<KeyService>()
        val prizeEngine = mockk<PrizeEngine>()
        val pityTracker = mockk<PityTracker>()
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        val crate = testCrate()

        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        coEvery { keyService.countKeys(player, crate, KeyType.Virtual) } returns crate.requiredKeys
        coEvery { keyService.consumeKey(player, crate, KeyType.Virtual) } returns true
        coEvery { prizeEngine.select(crate, null, 0) } returns selection(null)
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)

        val pipeline = OpeningPipeline(keyService, prizeEngine, pityTracker, storage, dispatcher, CrateEligibilityService())

        assertEquals(OpeningResult.Success("__empty__"), pipeline.execute(player, crate, KeyType.Virtual))
        assertEquals(1, pipeline.completedOpenings())

        coEvery { storage.findOpenOperationByRequest("replayed", player.uniqueId, crate.id) } answers {
            OpenOperation(
                operationId = "replayed-operation",
                requestId = "replayed",
                uuid = player.uniqueId,
                crateId = crate.id,
                keyType = KeyType.Virtual,
                state = OpenOperationState.DELIVERED,
                prizeId = "__empty__",
                errorMessage = null,
                createdAt = Instant.EPOCH,
                updatedAt = Instant.EPOCH,
            )
        }

        assertEquals(OpeningResult.Success("__empty__"), pipeline.execute(player, crate, KeyType.Virtual, requestId = "replayed"))
        assertEquals(1, pipeline.completedOpenings())
    }

    @Test
    fun `cooldown check can be skipped for batch follow-up attempts`() = runTest {
        val keyService = mockk<KeyService>()
        val prizeEngine = mockk<PrizeEngine>()
        val pityTracker = mockk<PityTracker>()
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        val crate = testCrate()
        val prize = crate.prizes.single()

        coEvery { storage.getCooldown(any(), any()) } returns Instant.now()
        coEvery { storage.countOpens(any(), any()) } returns 0
        coEvery { keyService.countKeys(player, crate, KeyType.Virtual) } returns crate.requiredKeys
        coEvery { keyService.consumeKey(player, crate, KeyType.Virtual) } returns true
        coEvery { prizeEngine.select(crate, null, 0) } returns selection(prize)
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)

        val pipeline = OpeningPipeline(keyService, prizeEngine, pityTracker, storage, dispatcher, CrateEligibilityService())
        val result = pipeline.execute(player, crate, KeyType.Virtual, checkCooldown = false)

        assertEquals(OpeningResult.Success(prize.id), result)
    }

    @Test
    fun `cooldown write can be disabled for batch-managed command opens`() = runTest {
        val keyService = mockk<KeyService>()
        val prizeEngine = mockk<PrizeEngine>()
        val pityTracker = mockk<PityTracker>()
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        val crate = testCrate()
        val prize = crate.prizes.single()

        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        coEvery { keyService.countKeys(player, crate, KeyType.Virtual) } returns crate.requiredKeys
        coEvery { keyService.consumeKey(player, crate, KeyType.Virtual) } returns true
        coEvery { prizeEngine.select(crate, null, 0) } returns selection(prize)
        coEvery { storage.setCooldown(any(), any(), any()) } throws AssertionError("setCooldown should not be called when writeCooldown=false")
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)

        val pipeline = OpeningPipeline(keyService, prizeEngine, pityTracker, storage, dispatcher, CrateEligibilityService())
        val result = pipeline.execute(player, crate, KeyType.Virtual, writeCooldown = false)

        assertTrue(result is OpeningResult.Success)
    }

    @Test
    fun `a crate without pity enabled counts and resets no pity`() = runTest {
        listOf(testCrate(), testCrate().copy(pityConfig = PityConfig(enabled = false, opensRequired = 1, guaranteedTier = "rare"))).forEach { crate ->
            val pityTracker = mockk<PityTracker>()
            val prize = crate.prizes.single()
            val pipeline = pityPipeline(crate, pityTracker) { coEvery { select(crate, null, 0) } returns selection(prize) }

            assertEquals(OpeningResult.Success(prize.id), pipeline.execute(player, crate, KeyType.Virtual))
            coVerify(exactly = 0) { pityTracker.increment(any(), any()) }
            coVerify(exactly = 0) { pityTracker.reset(any(), any()) }
        }
    }

    @Test
    fun `a pity crate counts each opening once and selects without the guarantee below the threshold`() = runTest {
        val crate = pityCrate(opensRequired = 3)
        val playerId = player.uniqueId
        val pityTracker = mockk<PityTracker>()
        coEvery { pityTracker.increment(playerId, crate.id) } returns 2
        val pipeline = pityPipeline(crate, pityTracker) { coEvery { select(crate, null, 2) } returns selection(crate.prizes.first()) }

        assertEquals(OpeningResult.Success("common"), pipeline.execute(player, crate, KeyType.Virtual))
        coVerify(exactly = 1) { pityTracker.increment(playerId, crate.id) }
        coVerify(exactly = 0) { pityTracker.reset(any(), any()) }
    }

    @Test
    fun `a pity crate at the threshold selects from the guaranteed tier and resets the count`() = runTest {
        val crate = pityCrate(opensRequired = 3)
        val playerId = player.uniqueId
        val pityTracker = mockk<PityTracker>()
        coEvery { pityTracker.increment(playerId, crate.id) } returns 3
        coEvery { pityTracker.reset(playerId, crate.id) } returns Unit
        val pipeline = pityPipeline(crate, pityTracker) { coEvery { select(crate, "rare", 3) } returns selection(crate.prizes.last()) }

        assertEquals(OpeningResult.Success("rare"), pipeline.execute(player, crate, KeyType.Virtual))
        coVerify(exactly = 1) { pityTracker.increment(playerId, crate.id) }
        coVerify(exactly = 1) { pityTracker.reset(playerId, crate.id) }
    }

    @Test
    fun `a guaranteed tier won before the threshold resets the count`() = runTest {
        val crate = pityCrate(opensRequired = 3)
        val playerId = player.uniqueId
        val pityTracker = mockk<PityTracker>()
        coEvery { pityTracker.increment(playerId, crate.id) } returns 1
        coEvery { pityTracker.reset(playerId, crate.id) } returns Unit
        val pipeline = pityPipeline(crate, pityTracker) { coEvery { select(crate, null, 1) } returns selection(crate.prizes.last()) }

        assertEquals(OpeningResult.Success("rare"), pipeline.execute(player, crate, KeyType.Virtual))
        coVerify(exactly = 1) { pityTracker.reset(playerId, crate.id) }
    }

    @Test
    fun `allowed worlds accepts configured world name when bukkit key is overworld`() = runTest {
        val keyService = mockk<KeyService>()
        val prizeEngine = mockk<PrizeEngine>()
        val pityTracker = mockk<PityTracker>()
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        val crate = testCrate(allowedWorlds = setOf("world"))
        val prize = crate.prizes.single()

        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        coEvery { keyService.countKeys(player, crate, KeyType.Virtual) } returns crate.requiredKeys
        coEvery { keyService.consumeKey(player, crate, KeyType.Virtual) } returns true
        coEvery { prizeEngine.select(crate, null, 0) } returns selection(prize)
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)

        val pipeline = OpeningPipeline(keyService, prizeEngine, pityTracker, storage, dispatcher, CrateEligibilityService())
        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Success(prize.id), result)
    }

    @Test
    fun `allowed worlds accepts overworld alias for custom named normal world`() = runTest {
        val customWorld = mockk<World>()
        every { customWorld.name } returns "site"
        every { customWorld.key } returns NamespacedKey.minecraft("site")
        every { customWorld.environment } returns World.Environment.NORMAL
        every { player.world } returns customWorld

        val keyService = mockk<KeyService>()
        val prizeEngine = mockk<PrizeEngine>()
        val pityTracker = mockk<PityTracker>()
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        val crate = testCrate(allowedWorlds = setOf("minecraft:overworld"))
        val prize = crate.prizes.single()

        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        coEvery { keyService.countKeys(player, crate, KeyType.Virtual) } returns crate.requiredKeys
        coEvery { keyService.consumeKey(player, crate, KeyType.Virtual) } returns true
        coEvery { prizeEngine.select(crate, null, 0) } returns selection(prize)
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)

        val pipeline = OpeningPipeline(keyService, prizeEngine, pityTracker, storage, dispatcher, CrateEligibilityService())
        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Success(prize.id), result)
    }

    @Test
    fun `command delivery failure writes pending prize`() = runTest {
        val keyService = mockk<KeyService>()
        val prizeEngine = mockk<PrizeEngine>()
        val pityTracker = mockk<PityTracker>()
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        val crate = testCrate(
            prize = Prize(
                id = "p-cmd",
                name = "Command Prize",
                tier = null,
                weight = 1,
                broadcast = false,
                broadcastMessage = "",
                items = emptyList(),
                commands = listOf("invalid %player%"),
                messages = emptyList(),
            ),
        )
        val prize = crate.prizes.single()
        val playerId = player.uniqueId

        every { Bukkit.dispatchCommand(any(), any()) } returns false
        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        coEvery { keyService.countKeys(player, crate, KeyType.Virtual) } returns crate.requiredKeys
        coEvery { keyService.consumeKey(player, crate, KeyType.Virtual) } returns true
        coEvery { prizeEngine.select(crate, null, 0) } returns selection(prize)
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)

        val pipeline = OpeningPipeline(keyService, prizeEngine, pityTracker, storage, dispatcher, CrateEligibilityService())
        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_FAILED), result)
        coVerify(exactly = 1) { storage.addPendingSnapshot(playerId, crate.id, prize.id, PrizeSnapshot(commands = listOf("invalid %player%")), any()) }
        coVerify(exactly = 1) { storage.logOpen(any(), crate.id, crate.prizes.single().id, crate.prizes.single().name, KeyType.Virtual) }
        assertEquals(1, pipeline.completedOpenings())
        assertEquals(listOf("opening"), reported.map { it.first })
        assertEquals("Command delivery failed for 'invalid %player%'", reported.single().second.message)
    }

    @Test
    fun `a failing receipt write of an incomplete delivery stores no pending prize and leaves the receipt to startup recovery`() = runTest {
        val keyService = mockk<KeyService>()
        val prizeEngine = mockk<PrizeEngine>()
        val pityTracker = mockk<PityTracker>()
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        val crate = testCrate(
            prize = Prize(
                id = "p-cmd",
                name = "Command Prize",
                tier = null,
                weight = 1,
                broadcast = false,
                broadcastMessage = "",
                items = emptyList(),
                commands = listOf("invalid %player%"),
                messages = emptyList(),
            ),
        )
        val prize = crate.prizes.single()
        val playerId = player.uniqueId

        every { Bukkit.dispatchCommand(any(), any()) } returns false
        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        coEvery { keyService.countKeys(player, crate, KeyType.Virtual) } returns crate.requiredKeys
        coEvery { keyService.consumeKey(player, crate, KeyType.Virtual) } returns true
        coEvery { prizeEngine.select(crate, null, 0) } returns selection(prize)
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)
        coEvery {
            storage.advanceOpenOperation(any(), any(), match { it.to == OpenOperationState.RECOVERABLE })
        } throws IllegalStateException("lock wait timeout")

        val pipeline = OpeningPipeline(keyService, prizeEngine, pityTracker, storage, dispatcher, CrateEligibilityService())
        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_INCOMPLETE), result)
        coVerify(exactly = 0) { storage.addPendingSnapshot(any(), any(), any(), any(), any()) }
        assertEquals(1, pipeline.completedOpenings())
    }

    @Test
    fun `disabled crate fails before key consumption`() = runTest {
        val keyService = mockk<KeyService>(relaxed = true)
        val prizeEngine = mockk<PrizeEngine>(relaxed = true)
        val pityTracker = mockk<PityTracker>(relaxed = true)
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        val crate = testCrate().copy(lifecycle = CrateLifecycleConfig(state = CrateState.DISABLED))
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)

        val pipeline = OpeningPipeline(keyService, prizeEngine, pityTracker, storage, dispatcher, CrateEligibilityService())
        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.CRATE_DISABLED), result)
        coVerify(exactly = 0) { keyService.consumeKey(any(), any(), any()) }
        coVerify(exactly = 0) { storage.recordOpenOperation(match { it.state == OpenOperationState.KEY_CONSUMED }, any()) }
    }

    @Test
    fun `missing additive open permission fails eligibility`() = runTest {
        val keyService = mockk<KeyService>(relaxed = true)
        val prizeEngine = mockk<PrizeEngine>(relaxed = true)
        val pityTracker = mockk<PityTracker>(relaxed = true)
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        val crate = testCrate().copy(
            requirements = CrateRequirements(
                permissions = CratePermissionRequirements(open = setOf("slate.crate.basic.special")),
            ),
        )
        every { player.hasPermission("slate.crate.basic.special") } returns false
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)

        val pipeline = OpeningPipeline(keyService, prizeEngine, pityTracker, storage, dispatcher, CrateEligibilityService())
        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.MISSING_PERMISSION), result)
        coVerify(exactly = 0) { keyService.consumeKey(any(), any(), any()) }
        coVerify(exactly = 0) { storage.recordOpenOperation(match { it.state == OpenOperationState.KEY_CONSUMED }, any()) }
    }

    @Test
    fun `items that do not fit at all are kept pending in full`() = runTest {
        val keyService = mockk<KeyService>()
        val prizeEngine = mockk<PrizeEngine>()
        val pityTracker = mockk<PityTracker>()
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        val crate = testCrate(
            prize = Prize(
                id = "p-overflow",
                name = "Overflow Prize",
                tier = null,
                weight = 1,
                broadcast = false,
                broadcastMessage = "",
                items = listOf(so.alaz.slate.crate.PrizeItem("DIAMOND", amount = 1)),
                commands = emptyList(),
                messages = emptyList(),
            ),
        )
        val prize = crate.prizes.single()
        val playerId = player.uniqueId

        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(oneItem())
        fillInventory()
        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        coEvery { keyService.countKeys(player, crate, KeyType.Virtual) } returns crate.requiredKeys
        coEvery { keyService.consumeKey(player, crate, KeyType.Virtual) } returns true
        coEvery { prizeEngine.select(crate, null, 0) } returns selection(prize)
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)

        val pipeline = OpeningPipeline(keyService, prizeEngine, pityTracker, storage, dispatcher, CrateEligibilityService())
        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_FAILED), result)
        coVerify(exactly = 1) { storage.addPendingSnapshot(playerId, crate.id, prize.id, oneDiamondPending(), any()) }
        assertEquals(emptyMap<Material, Int>(), slots.given)
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `items left over when added keep only the leftover pending and the commands still run`() = runTest {
        val crate = testCrate(prize = itemPrize().copy(commands = listOf("reward %player%")))
        val prize = crate.prizes.single()
        val playerId = player.uniqueId
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, FakeDispatcher()) {}
        every { inventory.addItem(*anyVararg()) } returns hashMapOf(0 to oneItem())

        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_FAILED), result)
        coVerify(exactly = 1) { storage.addPendingSnapshot(playerId, crate.id, prize.id, oneDiamondPending(), any()) }
        coVerify(exactly = 1) { storage.logOpen(any(), crate.id, crate.prizes.single().id, crate.prizes.single().name, KeyType.Virtual) }
        coVerify(exactly = 1) {
            storage.advanceOpenOperation(
                any(),
                setOf(OpenOperationState.PRIZE_SELECTED),
                match { transition ->
                    transition.to == OpenOperationState.RECOVERABLE && transition.prizeId == prize.id &&
                        transition.step == "delivery incomplete, rest queued pending" &&
                        transition.pending == oneDiamondPending() &&
                        transition.update.deliverySteps.orEmpty().any { it.status == DeliveryStepStatus.PENDING }
                },
            )
        }
        io.mockk.verify(exactly = 1) { inventory.addItem(*anyVararg()) }
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), "reward TestPlayer") }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `a pending prize that cannot be stored is logged with what it owes and leaves the receipt to startup recovery`() = runTest {
        val errors = CopyOnWriteArrayList<String>()
        val reports = ErrorReports()
        reports.install({ source, error -> reported += source to error }, { source, error -> reported += source to error })
        LogUtil.init(
            Logger.getAnonymousLogger().apply {
                useParentHandlers = false
                addHandler(object : java.util.logging.Handler() {
                    override fun publish(record: java.util.logging.LogRecord) {
                        if (record.level == java.util.logging.Level.SEVERE) errors += record.message
                    }

                    override fun flush() = Unit

                    override fun close() = Unit
                })
            },
            reports,
        )
        val crate = testCrate(prize = itemPrize().copy(commands = listOf("reward %player%")))
        val prize = crate.prizes.single()
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, FakeDispatcher()) {}
        every { inventory.addItem(*anyVararg()) } returns hashMapOf(0 to oneItem())
        coEvery { storage.addPendingSnapshot(any(), any(), any(), any(), any()) } throws IllegalStateException("database gone")

        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_INCOMPLETE), result)
        val playerId = player.uniqueId
        coVerify(exactly = 1) { storage.addPendingSnapshot(playerId, crate.id, prize.id, oneDiamondPending(), any()) }
        assertEquals(listOf("database gone"), reported.map { it.second.message })
        val logged = errors.single { it.startsWith("Could not keep prize") }
        assertTrue(SnapshotJson.write(oneDiamondPending())!! in logged, logged)
        assertTrue("TestPlayer" in logged && "'${prize.id}'" in logged, logged)
    }

    @Test
    fun `a reward command that does not run is kept pending with the commands after it and not the ones that ran`() = runTest {
        val crate = testCrate(prize = commandPrize())
        val prize = crate.prizes.single()
        val playerId = player.uniqueId
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, FakeDispatcher()) {}
        val receipts = stubReceipts(storage)
        every { Bukkit.dispatchCommand(any(), "second TestPlayer") } returns false

        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_FAILED), result)
        coVerify(exactly = 1) { storage.addPendingSnapshot(playerId, crate.id, prize.id, PrizeSnapshot(commands = listOf("second %player%", "third %player%")), any()) }
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), "first TestPlayer") }
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), "second TestPlayer") }
        io.mockk.verify(exactly = 0) { Bukkit.dispatchCommand(any(), "third TestPlayer") }
        assertEquals(
            listOf(
                DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.CONFIRMED, "first %player%"),
                DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.PENDING, "second %player%"),
                DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.PENDING, "third %player%"),
            ),
            receipts.values.single().deliverySteps,
        )
        assertEquals("Command delivery failed for 'second %player%'", reported.single().second.message)
    }

    @Test
    fun `a reward command that throws stays attempted and is not queued while the commands after it are`() = runTest {
        val crate = testCrate(prize = commandPrize())
        val prize = crate.prizes.single()
        val playerId = player.uniqueId
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, FakeDispatcher()) {}
        val receipts = stubReceipts(storage)
        every { Bukkit.dispatchCommand(any(), "second TestPlayer") } throws IllegalStateException("command broke")

        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_FAILED), result)
        coVerify(exactly = 1) { storage.addPendingSnapshot(playerId, crate.id, prize.id, PrizeSnapshot(commands = listOf("third %player%")), any()) }
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), "second TestPlayer") }
        io.mockk.verify(exactly = 0) { Bukkit.dispatchCommand(any(), "third TestPlayer") }
        assertEquals(
            listOf(
                DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.CONFIRMED, "first %player%"),
                DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.ATTEMPTED, "second %player%"),
                DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.PENDING, "third %player%"),
            ),
            receipts.values.single().deliverySteps,
        )
        assertEquals("command broke", reported.single().second.message)
    }

    @Test
    fun `a last reward command that throws queues nothing and the opening reports an incomplete delivery`() = runTest {
        val crate = testCrate(prize = commandPrize())
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, FakeDispatcher()) {}
        val receipts = stubReceipts(storage)
        every { Bukkit.dispatchCommand(any(), "third TestPlayer") } throws IllegalStateException("command broke")

        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_INCOMPLETE), result)
        coVerify(exactly = 0) { storage.addPendingSnapshot(any(), any(), any(), any(), any()) }
        assertEquals(
            listOf(DeliveryStepStatus.CONFIRMED, DeliveryStepStatus.CONFIRMED, DeliveryStepStatus.ATTEMPTED),
            receipts.values.single().deliverySteps.map { it.status },
        )
        assertEquals(OpenOperationState.RECOVERABLE, receipts.values.single().state)
        assertEquals("command 3 outcome unknown", receipts.values.single().errorMessage)
    }

    @Test
    fun `openings whose prize is kept pending for a full inventory count toward max pulls`() = runTest {
        val crate = testCrate(prize = itemPrize()).copy(maxPulls = 2)
        val prize = crate.prizes.single()
        val playerId = player.uniqueId
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, FakeDispatcher()) {}
        val debits = java.util.concurrent.atomic.AtomicInteger()
        val receipts = stubReceipts(storage) { debits.incrementAndGet() }
        val logged = CopyOnWriteArrayList<String>()
        coEvery { storage.logOpen(playerId, crate.id, any(), any(), any()) } answers { logged += thirdArg<String>() }
        coEvery { storage.countOpens(playerId, crate.id) } answers { logged.size }
        fillInventory()

        val opened = mutableListOf<OpenOperation>()
        val results = List(3) {
            val before = receipts.keys.toSet()
            pipeline.execute(player, crate, KeyType.Virtual).also {
                opened += receipts.filterKeys { id -> id !in before }.values.single()
            }
        }

        assertEquals(
            listOf(
                OpeningResult.Failure(FailureReason.DELIVERY_FAILED),
                OpeningResult.Failure(FailureReason.DELIVERY_FAILED),
                OpeningResult.Failure(FailureReason.MAX_PULLS_REACHED),
            ),
            results,
        )
        assertEquals(2, debits.get())
        assertEquals(listOf(prize.id, prize.id), logged.toList())
        coVerify(exactly = 2) { storage.addPendingSnapshot(playerId, crate.id, prize.id, oneDiamondPending(), any()) }
        assertEquals(2L, pipeline.completedOpenings())
        assertEquals(
            listOf(listOf(0), listOf(1), listOf(2)),
            opened.map { receipt -> receipt.limitReservations.map { it.used } },
        )
        assertEquals(
            listOf(OpenOperationState.RECOVERABLE, OpenOperationState.RECOVERABLE, OpenOperationState.FAILED),
            opened.map { receipts.getValue(it.operationId).state },
        )
    }

    @Test
    fun `items whose adding to the inventory throws stay attempted, are not queued and the commands still run`() = runTest {
        val crate = testCrate(prize = itemPrize().copy(commands = listOf("reward %player%")))
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, FakeDispatcher()) {}
        val receipts = stubReceipts(storage)
        every { inventory.addItem(*anyVararg()) } throws IllegalStateException("inventory broke")

        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_INCOMPLETE), result)
        coVerify(exactly = 0) { storage.addPendingSnapshot(any(), any(), any(), any(), any()) }
        coVerify(exactly = 1) { storage.logOpen(any(), crate.id, crate.prizes.single().id, crate.prizes.single().name, KeyType.Virtual) }
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), "reward TestPlayer") }
        assertEquals(
            listOf(
                DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.ATTEMPTED, "item 1: DIAMOND"),
                DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.CONFIRMED, "reward %player%"),
            ),
            receipts.values.single().deliverySteps,
        )
        assertEquals("item 1 outcome unknown", receipts.values.single().errorMessage)
        assertEquals("inventory broke", reported.single().second.message)
    }

    @Test
    fun `an overflowing prize delivers each item exactly once across the opening and the claims`() = runTest {
        val crate = testCrate(
            prize = itemPrize().copy(
                items = listOf(PrizeItem("DIAMOND", amount = 64), PrizeItem("EMERALD", amount = 128)),
                commands = listOf("reward %player%"),
            ),
        )
        val prize = crate.prizes.single()
        val playerId = player.uniqueId
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, FakeDispatcher()) {}
        val receipts = stubReceipts(storage)
        every { ItemUtil.expandPrizeItem(match { it.material == "DIAMOND" }, any()) } answers {
            listOf(InventorySlots.stack(Material.DIAMOND, 64))
        }
        every { ItemUtil.expandPrizeItem(match { it.material == "EMERALD" }, any()) } answers {
            listOf(InventorySlots.stack(Material.EMERALD, 64), InventorySlots.stack(Material.EMERALD, 64))
        }
        val written = CopyOnWriteArrayList<PrizeSnapshot>()
        coEvery { storage.addPendingSnapshot(playerId, crate.id, prize.id, capture(written), any()) } returns Unit
        coEvery { storage.getPendingPrizes(playerId) } answers {
            listOf(PendingPrize(crate.id, prize.id, Instant.now(), snapshot = written.last()))
        }
        coEvery { storage.settleClaim(playerId, any(), any(), any(), any()) } answers {
            arg<List<PendingPrize>>(3).forEach { written += requireNotNull(it.snapshot) }
        }
        // Two empty slots and 30 room on a stack of emeralds: the diamonds and 94 emeralds fit.
        fillInventory(emptySlots = 2)
        slots.put(0, Material.EMERALD, 34)

        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_FAILED), result)
        assertEquals(mapOf(Material.DIAMOND to 64, Material.EMERALD to 94), slots.given)
        assertEquals(listOf(emeraldsPending(34)), written.toList())
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), "reward TestPlayer") }
        coVerify(exactly = 1) { storage.logOpen(any(), crate.id, crate.prizes.single().id, crate.prizes.single().name, KeyType.Virtual) }
        assertEquals(
            listOf(
                DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.CONFIRMED, "item 1: DIAMOND x64"),
                DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.CONFIRMED, "item 2: EMERALD x94"),
                DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.PENDING, "item 2: EMERALD x34"),
                DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.CONFIRMED, "reward %player%"),
            ),
            receipts.values.single().deliverySteps,
        )

        val crateManager = mockk<CrateManager>()
        every { crateManager.byId(crate.id) } returns crate
        val claims = ClaimService(storage, crateManager, FakeDispatcher())
        // Room for 10 more emeralds only.
        fillInventory()
        slots.put(0, Material.EMERALD, 54)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), claims.claimPending(player))
        assertEquals(mapOf(Material.DIAMOND to 64, Material.EMERALD to 104), slots.given)
        assertEquals(emeraldsPending(24), written.last())

        slots.clear()

        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), claims.claimPending(player))
        assertEquals(mapOf(Material.DIAMOND to 64, Material.EMERALD to 128), slots.given)
        assertEquals(2, written.size)
        coVerify(exactly = 2) { storage.takePendingPrizes(playerId, any(), any(), any()) }
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), any()) }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `a pending prize still delivers what was won after the prize is edited`() = runTest {
        val edited = itemPrize().copy(items = listOf(PrizeItem("STONE", amount = 5)), commands = listOf("other %player%"))
        assertPendingSurvives { crate -> crate.copy(prizes = listOf(edited)) }
    }

    @Test
    fun `a pending prize still delivers what was won after the prize is deleted`() = runTest {
        assertPendingSurvives { crate -> crate.copy(prizes = listOf(defaultPrize())) }
    }

    @Test
    fun `a pending prize still delivers what was won after its crate is deleted`() = runTest {
        assertPendingSurvives { null }
    }

    /**
     * Opens a crate whose prize gives 3 diamonds and runs a reward command into a full inventory with a command that
     * does not run, so the items and the command are kept pending, then claims them while the crate manager gives
     * what [change] makes of the crate, and checks that the claim gives the 3 diamonds and runs the command as won.
     */
    private suspend fun kotlinx.coroutines.test.TestScope.assertPendingSurvives(change: (CrateDefinition) -> CrateDefinition?) {
        val crate = testCrate(prize = itemPrize().copy(items = listOf(PrizeItem("DIAMOND", amount = 3)), commands = listOf("reward %player%")))
        val prize = crate.prizes.single()
        val playerId = player.uniqueId
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, FakeDispatcher()) {}
        every { ItemUtil.expandPrizeItem(match { it.material == "DIAMOND" }, any()) } answers {
            listOf(InventorySlots.stack(Material.DIAMOND, 3))
        }
        val written = CopyOnWriteArrayList<PrizeSnapshot>()
        coEvery { storage.addPendingSnapshot(playerId, crate.id, prize.id, capture(written), any()) } returns Unit
        every { Bukkit.dispatchCommand(any(), "reward TestPlayer") } returns false
        fillInventory()

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_FAILED), pipeline.execute(player, crate, KeyType.Virtual))
        assertEquals(
            listOf(
                PrizeSnapshot(
                    items = listOf(SnapshotItem.Stack(FakeItemCodec.encoded(Material.DIAMOND), 3, filled = true)),
                    commands = listOf("reward %player%"),
                ),
            ),
            written.toList(),
        )

        every { ItemUtil.expandPrizeItem(any(), any()) } throws IllegalStateException("the claim builds no prize item")
        every { Bukkit.dispatchCommand(any(), any()) } returns true
        val crateManager = mockk<CrateManager>()
        every { crateManager.byId(crate.id) } returns change(crate)
        coEvery { storage.getPendingPrizes(playerId) } returns
            listOf(PendingPrize(crate.id, prize.id, Instant.now(), snapshot = written.single()))
        slots.clear()

        val summary = ClaimService(storage, crateManager, FakeDispatcher()).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), summary)
        assertEquals(mapOf(Material.DIAMOND to 3), slots.given)
        io.mockk.verify(exactly = 2) { Bukkit.dispatchCommand(any(), "reward TestPlayer") }
        io.mockk.verify(exactly = 0) { Bukkit.dispatchCommand(any(), "other TestPlayer") }
        coVerify(exactly = 1) { storage.takePendingPrizes(playerId, any(), any(), any()) }
        assertEquals(listOf("opening"), reported.map { it.first })
    }

    @Test
    fun `an opening waiting for delivery fails and keeps the prize pending when the queued task is refused`() = runTest {
        val dispatcher = FakeDispatcher()
        val crate = testCrate(prize = itemPrize())
        val prize = crate.prizes.single()
        val playerId = player.uniqueId
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, dispatcher) { dispatcher.hold() }

        val opening = async { pipeline.execute(player, crate, KeyType.Virtual) }
        testScheduler.runCurrent()
        assertEquals(1, dispatcher.held())
        assertFalse(opening.isCompleted)

        dispatcher.refuse()

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_FAILED), opening.await())
        coVerify(exactly = 1) { storage.addPendingSnapshot(playerId, crate.id, prize.id, unbuiltPending(prize), any()) }
        io.mockk.verify(exactly = 0) { inventory.addItem(*anyVararg()) }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `messages the player's thread does not send are kept pending under the receipt of the opening`() = runTest {
        val dispatcher = FakeDispatcher()
        val crate = testCrate(prize = defaultPrize())
        val prize = crate.prizes.single()
        val playerId = player.uniqueId
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, dispatcher) { dispatcher.refuse() }
        val receipts = stubReceipts(storage)

        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_FAILED), result)
        val receipt = receipts.values.single()
        coVerify(exactly = 1) {
            storage.addPendingSnapshot(playerId, crate.id, prize.id, PrizeSnapshot(messages = listOf("<green>win</green>")), receipt.operationId)
        }
        assertEquals(listOf(DeliveryStep(DeliveryStep.MESSAGES, DeliveryStepStatus.PENDING, "1 message(s)")), receipt.deliverySteps)
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `a nickname holding a command fragment and a click tag takes no effect in a broadcast, a message or a command`() = runTest {
        val nickname = "<click:run_command:'/op Mallory'>Mallory</click> ; op Mallory"
        val playerId = UUID.fromString("0f8c2f4e-6a51-4c1e-9a43-0d2a8b7d1e55")
        every { player.uniqueId } returns playerId
        every { Bukkit.getPlayer(playerId) } returns player
        val prize = defaultPrize().copy(
            broadcast = true,
            broadcastMessage = "<gold>%player%</gold> (%essentials_nickname%) won <aqua>the prize</aqua>",
            messages = listOf("<green>Well played, %essentials_nickname%</green>"),
            commands = listOf("lp user %player_uuid% parent add vip", "say <player> won %crate%", "nick %essentials_nickname% set"),
        )
        val crate = testCrate(prize = prize)
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, FakeDispatcher()) {}
        val receipts = stubReceipts(storage)
        val chat = CopyOnWriteArrayList<Component>()
        every { player.sendMessage(any<Component>()) } answers { chat += firstArg<Component>() }
        val broadcasts = CopyOnWriteArrayList<Component>()
        val everyone = object : Audience {
            override fun sendMessage(message: Component) {
                broadcasts += message
            }
        }
        val logger = Logger.getAnonymousLogger().apply { useParentHandlers = false }
        val messages = SlateMessages.load(
            dataFolder,
            { javaClass.classLoader.getResourceAsStream("locales/en.yml") },
            logger,
            fakePlaceholderApi(logger, mapOf("%essentials_nickname%" to nickname)),
            { PluginConfig() },
            { everyone },
        ) { _, task -> task() }
        mockkObject(so.alaz.slate.api.SlateAPI)
        try {
            every { so.alaz.slate.api.SlateAPI.messages() } returns messages

            assertEquals(OpeningResult.Success(prize.id), pipeline.execute(player, crate, KeyType.Virtual))
        } finally {
            unmockkObject(so.alaz.slate.api.SlateAPI)
        }

        val plain = PlainTextComponentSerializer.plainText()
        assertEquals(listOf("[Slate] TestPlayer ($nickname) won the prize"), broadcasts.map(plain::serialize))
        assertEquals(listOf("Well played, $nickname"), chat.map(plain::serialize))
        assertFalse((broadcasts + chat).any(::hasClick))
        io.mockk.verifyOrder {
            Bukkit.dispatchCommand(any(), "lp user 0f8c2f4e-6a51-4c1e-9a43-0d2a8b7d1e55 parent add vip")
            Bukkit.dispatchCommand(any(), "say TestPlayer won basic")
            Bukkit.dispatchCommand(any(), "nick MalloryopMallory set")
        }
        io.mockk.verify(exactly = 3) { Bukkit.dispatchCommand(any(), any()) }
        assertEquals(
            listOf(
                DeliveryStep(DeliveryStep.MESSAGES, DeliveryStepStatus.CONFIRMED, "1 message(s)"),
                DeliveryStep(DeliveryStep.BROADCAST, DeliveryStepStatus.CONFIRMED, "broadcast"),
                DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.CONFIRMED, prize.commands[0]),
                DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.CONFIRMED, prize.commands[1]),
                DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.CONFIRMED, prize.commands[2]),
            ),
            receipts.values.single().deliverySteps,
        )
        assertEquals(prize.broadcastMessage, receipts.values.single().prizeSnapshot?.broadcast)
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `a broadcast the player's thread does not send is kept pending and a claim sends it once`() = runTest {
        val dispatcher = FakeDispatcher()
        val prize = defaultPrize().copy(messages = emptyList(), broadcast = true, broadcastMessage = "<gold>%player%</gold> won")
        val crate = testCrate(prize = prize)
        val playerId = player.uniqueId
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, dispatcher) { dispatcher.refuse() }
        val receipts = stubReceipts(storage)
        val written = CopyOnWriteArrayList<PrizeSnapshot>()
        coEvery { storage.addPendingSnapshot(playerId, crate.id, prize.id, capture(written), any()) } returns Unit

        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_FAILED), result)
        assertEquals(listOf(PrizeSnapshot(broadcast = "<gold>%player%</gold> won")), written.toList())
        assertEquals(listOf(DeliveryStep(DeliveryStep.BROADCAST, DeliveryStepStatus.PENDING, "broadcast")), receipts.values.single().deliverySteps)

        val entry = PendingPrize(crate.id, prize.id, Instant.now(), snapshot = written.single(), id = 7)
        coEvery { storage.getPendingPrizes(playerId) } returnsMany listOf(listOf(entry), emptyList())
        val sent = CopyOnWriteArrayList<Pair<String, RewardWinner>>()
        val claims = ClaimService(storage, mockk(), FakeDispatcher(), sendBroadcast = { _, broadcast, winner -> sent += broadcast to winner }) { _, _, _ -> }

        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), claims.claimPending(player))
        assertEquals(ClaimSummary(total = 0, delivered = 0, remaining = 0), claims.claimPending(player))
        assertEquals(listOf("<gold>%player%</gold> won" to RewardWinner(playerId, "TestPlayer", crate.id)), sent.toList())
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `a broadcast whose sending throws is failed and not kept pending`() = runTest {
        val prize = defaultPrize().copy(messages = emptyList(), broadcast = true, broadcastMessage = "<gold>won")
        val crate = testCrate(prize = prize)
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, FakeDispatcher()) {}
        val receipts = stubReceipts(storage)
        val messages = mockk<SlateMessages>()
        every { messages.broadcast(any(), any(), any()) } throws IllegalStateException("chat broke")
        mockkObject(so.alaz.slate.api.SlateAPI)
        try {
            every { so.alaz.slate.api.SlateAPI.messages() } returns messages

            assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_INCOMPLETE), pipeline.execute(player, crate, KeyType.Virtual))
        } finally {
            unmockkObject(so.alaz.slate.api.SlateAPI)
        }
        coVerify(exactly = 0) { storage.addPendingSnapshot(any(), any(), any(), any(), any()) }
        assertEquals(
            listOf(DeliveryStep(DeliveryStep.BROADCAST, DeliveryStepStatus.FAILED, "broadcast")),
            receipts.values.single().deliverySteps,
        )
        assertEquals(listOf("chat broke"), reported.map { it.second.message })
    }

    @Test
    fun `a prize with broadcast on and no broadcast message plans no broadcast`() = runTest {
        val prize = defaultPrize().copy(broadcast = true, broadcastMessage = " ")
        val crate = testCrate(prize = prize)
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, FakeDispatcher()) {}
        val receipts = stubReceipts(storage)

        assertEquals(OpeningResult.Success(prize.id), pipeline.execute(player, crate, KeyType.Virtual))

        assertEquals(listOf(DeliveryStep.MESSAGES), receipts.values.single().deliverySteps.map { it.type })
    }

    @Test
    fun `messages whose sending throws are failed and not kept pending`() = runTest {
        val crate = testCrate(prize = defaultPrize())
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, FakeDispatcher()) {}
        val receipts = stubReceipts(storage)
        val messages = mockk<so.alaz.slate.message.SlateMessages>()
        every { messages.sendTemplate(any(), any(), any(), any()) } throws IllegalStateException("chat broke")
        mockkObject(so.alaz.slate.api.SlateAPI)
        try {
            every { so.alaz.slate.api.SlateAPI.messages() } returns messages

            val result = pipeline.execute(player, crate, KeyType.Virtual)

            assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_INCOMPLETE), result)
        } finally {
            unmockkObject(so.alaz.slate.api.SlateAPI)
        }
        coVerify(exactly = 0) { storage.addPendingSnapshot(any(), any(), any(), any(), any()) }
        assertEquals(
            listOf(DeliveryStep(DeliveryStep.MESSAGES, DeliveryStepStatus.FAILED, "1 message(s)")),
            receipts.values.single().deliverySteps,
        )
        assertEquals(listOf("chat broke"), reported.map { it.second.message })
    }

    @Test
    fun `closing the scheduler fails an opening waiting on the player's thread and keeps the prize pending`() = runTest {
        val crate = testCrate(prize = itemPrize())
        val prize = crate.prizes.single()
        val playerId = player.uniqueId
        val storage = mockk<StorageService>(relaxed = true)
        val plugin = mockk<Plugin>(relaxed = true)
        val server = mockk<Server>(relaxed = true)
        val entityScheduler = mockk<EntityScheduler>()
        var runAtOnce = true
        every { plugin.server } returns server
        every { plugin.isEnabled } returns true
        every { server.getPlayer(playerId) } returns player
        every { player.scheduler } returns entityScheduler
        every { entityScheduler.run(plugin, any(), any()) } answers {
            if (runAtOnce) {
                secondArg<Consumer<ScheduledTask>>().accept(mockk(relaxed = true))
            }
            mockk(relaxed = true)
        }
        val scheduler = Scheduler(plugin, ErrorReports().apply { clear() })
        val pipeline = pipelineHoldingAtDelivery(storage, crate, scheduler) { runAtOnce = false }

        val opening = async { pipeline.execute(player, crate, KeyType.Virtual) }
        testScheduler.runCurrent()
        assertFalse(opening.isCompleted)

        scheduler.close()

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_FAILED), opening.await())
        coVerify(exactly = 1) { storage.addPendingSnapshot(playerId, crate.id, prize.id, unbuiltPending(prize), any()) }
        io.mockk.verify(exactly = 0) { inventory.addItem(*anyVararg()) }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `an opening whose player is unavailable before the key is consumed throws without consuming it`() = runTest {
        val keyService = mockk<KeyService>()
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        dispatcher.refuse()
        val crate = testCrate()
        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        coEvery { keyService.countKeys(player, crate, KeyType.Virtual) } returns crate.requiredKeys
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)

        val pipeline = OpeningPipeline(keyService, mockk(), mockk(), storage, dispatcher, CrateEligibilityService())
        val failure = runCatching { pipeline.execute(player, crate, KeyType.Virtual) }.exceptionOrNull()

        assertTrue(failure is EntityUnavailableException, "the opening failed with $failure")
        coVerify(exactly = 0) { keyService.consumeKey(any(), any(), any()) }
        coVerify(exactly = 0) { storage.recordOpenOperation(match { it.state == OpenOperationState.KEY_CONSUMED }, any()) }
        coVerify { storage.recordOpenOperation(match { it.state == OpenOperationState.FAILED && it.errorMessage == "player unavailable" }, false) }
        assertEquals(0, pipeline.close(java.time.Duration.ZERO))
    }

    @Test
    fun `an opening whose key the player's thread refuses throws without charging`() = runTest {
        val keyService = mockk<KeyService>()
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = SplitDispatcher()
        val economy = FakeVaultEconomy(dispatcher)
        val crate = testCrate().copy(costs = listOf(CrateCost.CurrencyCost(amount = java.math.BigDecimal("1.00"))))
        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        coEvery { keyService.countKeys(player, crate, KeyType.Physical) } returns crate.requiredKeys
        coEvery { keyService.consumeKey(player, crate, KeyType.Physical) } throws EntityUnavailableException(player.uniqueId)
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Physical)
        val pipeline = OpeningPipeline(keyService, mockk(), mockk(), storage, dispatcher, CrateEligibilityService(), { economy })

        val failure = runCatching { pipeline.execute(player, crate, KeyType.Physical) }.exceptionOrNull()

        assertTrue(failure is EntityUnavailableException, "the opening failed with $failure")
        assertEquals(1, economy.reads)
        assertEquals(emptyList<java.math.BigDecimal>(), economy.withdraws)
        assertEquals(emptyList<java.math.BigDecimal>(), economy.deposits)
        coVerify(exactly = 1) { storage.recordOpenOperation(any(), any()) }
        coVerify(exactly = 1) { storage.recordOpenOperation(match { it.state == OpenOperationState.CREATED }, false) }
        coVerify {
            storage.advanceOpenOperation(
                any(),
                setOf(OpenOperationState.CREATED),
                match { it.to == OpenOperationState.FAILED && it.errorMessage == "player unavailable" },
            )
        }
    }

    @Test
    fun `a physical key whose receipt write fails is given back and the failure thrown`() = runTest {
        val given = assertPhysicalKeyGivenBackWhenReceiptFails(fits = 2)

        coVerify(exactly = 1) { given.givePhysicalKeys(player, any(), 2) }
        coVerify(exactly = 0) { given.giveVirtualKeys(any(), any(), any(), any()) }
        io.mockk.verify(exactly = 2) { player.saveData() }
    }

    @Test
    fun `a physical key whose receipt write fails is given back as virtual keys where the inventory is full`() = runTest {
        val playerId = player.uniqueId
        val storage = mockk<StorageService>(relaxed = true)
        val given = assertPhysicalKeyGivenBackWhenReceiptFails(fits = 0, storage)

        coVerify(exactly = 1) { given.givePhysicalKeys(player, any(), 2) }
        coVerify(exactly = 0) { given.giveVirtualKeys(any(), any(), any(), any()) }
        coVerify(exactly = 1) { storage.addVirtualKeys(playerId, "basic", 2) }
    }

    /**
     * Opens a crate of two physical keys whose receipt write throws after the keys are removed and saved, with [fits]
     * of them fitting back in the inventory, and asserts that the failure is thrown, no prize is selected and the
     * receipt written before the removal ends failed through a refund. Returns the key service.
     */
    private suspend fun assertPhysicalKeyGivenBackWhenReceiptFails(
        fits: Int,
        storage: StorageService = mockk<StorageService>(relaxed = true),
    ): KeyService {
        val keyService = mockk<KeyService>(relaxed = true)
        val prizeEngine = mockk<PrizeEngine>()
        val crate = testCrate().copy(requiredKeys = 2)
        val storageFailure = IllegalStateException("the receipt could not be written")
        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        coEvery { keyService.countKeys(player, crate, KeyType.Physical) } returns 2
        coEvery { keyService.consumeKey(player, crate, KeyType.Physical) } returns true
        coEvery { keyService.givePhysicalKeys(player, crate, 2) } returns fits
        val receipts = stubReceipts(storage)
        coEvery {
            storage.advanceOpenOperation(any(), setOf(OpenOperationState.CREATED), match { it.to == OpenOperationState.KEY_CONSUMED })
        } throws storageFailure

        val pipeline = OpeningPipeline(keyService, prizeEngine, mockk(), storage, FakeDispatcher(), CrateEligibilityService())
        val failure = runCatching { pipeline.execute(player, crate, KeyType.Physical) }.exceptionOrNull()

        assertTrue(failure is IllegalStateException && failure.message == storageFailure.message, "the opening failed with $failure")
        coVerify(exactly = 1) {
            storage.recordOpenOperation(match { it.state == OpenOperationState.CREATED && it.keysDebited == 2 }, false)
        }
        coVerify(exactly = 0) { prizeEngine.select(any(), any(), any()) }
        val receipt = receipts.values.single()
        assertEquals(OpenOperationState.FAILED, receipt.state)
        assertEquals("physical key removal not recorded", receipt.errorMessage)
        assertEquals(0, pipeline.completedOpenings())
        return keyService
    }

    @Test
    fun `an opening reads the player only on the player's thread`() = runTest {
        val keyService = mockk<KeyService>()
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        val crate = testCrate(allowedWorlds = setOf("world"))
        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        coEvery { keyService.countKeys(player, crate, KeyType.Virtual) } returns crate.requiredKeys
        coEvery { keyService.consumeKey(any(), any(), any()) } returns true
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)
        dispatcher.hold()
        val pipeline = OpeningPipeline(keyService, mockk(), mockk(relaxed = true), storage, dispatcher, CrateEligibilityService())

        val opening = async { pipeline.execute(player, crate, KeyType.Virtual) }
        testScheduler.runCurrent()

        assertEquals(1, dispatcher.held())
        io.mockk.verify(exactly = 0) { player.world }
        io.mockk.verify(exactly = 0) { player.isPermissionSet(any<String>()) }
        io.mockk.verify(exactly = 0) { player.hasPermission(any<String>()) }
        dispatcher.runHeld()
        io.mockk.verify(atLeast = 1) { player.world }
        io.mockk.verify(atLeast = 1) { player.isPermissionSet(any<String>()) }
        opening.cancel()
        opening.join()
        assertEquals(listOf(ThreadTag.entity(player.uniqueId)), dispatcher.tags().distinct())
    }

    @Test
    fun `an opening runs its eligibility check, events and delivery on the player's thread`() = runTest {
        val crate = testCrate()
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        val pipeline = pipelineHoldingAtDelivery(storage, crate, dispatcher) {}

        assertEquals(OpeningResult.Success(crate.prizes.single().id), pipeline.execute(player, crate, KeyType.Virtual))

        val tags = dispatcher.tags()
        assertEquals(List(tags.size) { ThreadTag.entity(player.uniqueId) }, tags)
        assertEquals(6, tags.size, "eligibility, pre-open, key consume, delivery, post-open and prize win: $tags")
    }

    @Test
    fun `a player who quits mid-open can open the crate again after rejoining`() = runTest {
        val dispatcher = FakeDispatcher()
        val crate = testCrate()
        val prize = crate.prizes.single()
        val storage = mockk<StorageService>(relaxed = true)
        val keyService = mockk<KeyService>()
        val pityTracker = mockk<PityTracker>()
        val prizeEngine = mockk<PrizeEngine>()
        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        coEvery { keyService.countKeys(any(), crate, KeyType.Virtual) } returns crate.requiredKeys
        coEvery { keyService.consumeKey(any(), crate, KeyType.Virtual) } returns true
        coEvery { prizeEngine.select(crate, null, 0) } returns selection(prize)
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)
        val pipeline = OpeningPipeline(keyService, prizeEngine, pityTracker, storage, dispatcher, CrateEligibilityService())
        val crateManager = mockk<CrateManager>()
        every { crateManager.byId(crate.id) } returns crate
        val openService = OpenService(crateManager, keyService, pipeline)

        dispatcher.hold()
        val quitting = async { openService.openFromInteraction(player, crate, null) }
        testScheduler.runCurrent()
        assertEquals(1, dispatcher.held())
        every { Bukkit.getPlayer(player.uniqueId) } returns null
        dispatcher.refuse()

        assertEquals(OpeningResult.Failure(FailureReason.PLAYER_UNAVAILABLE), quitting.await())
        coVerify(exactly = 0) { keyService.consumeKey(any(), any(), any()) }
        coVerify(exactly = 0) { storage.recordOpenOperation(match { it.state == OpenOperationState.KEY_CONSUMED }, any()) }

        val rejoined = mockk<Player>(relaxed = true)
        every { rejoined.uniqueId } returns player.uniqueId
        every { rejoined.world } returns player.world
        every { rejoined.name } returns "TestPlayer"
        every { rejoined.hasPermission(any<String>()) } returns true
        every { Bukkit.getPlayer(player.uniqueId) } returns rejoined
        dispatcher.hold()
        dispatcher.runHeld()

        val reopened = withTimeout(5_000) { openService.openFromInteraction(rejoined, crate, null) }

        assertEquals(OpeningResult.Success(prize.id), reopened)
        coVerify(exactly = 1) { storage.recordOpenOperation(match { it.state == OpenOperationState.KEY_CONSUMED && it.keysDebited == 1 }, true) }
    }

    @Test
    fun `an opening cancelled after its pre-open event ran consumes no key`() = runTest {
        val keyService = mockk<KeyService>()
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        val crate = testCrate()
        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        coEvery { keyService.countKeys(player, crate, KeyType.Virtual) } returns crate.requiredKeys
        coEvery { keyService.consumeKey(any(), any(), any()) } returns true
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)
        dispatcher.hold()
        val pipeline = OpeningPipeline(keyService, mockk(), mockk(), storage, dispatcher, CrateEligibilityService())

        val opening = async { pipeline.execute(player, crate, KeyType.Virtual) }
        testScheduler.runCurrent()
        assertEquals(1, dispatcher.held())
        dispatcher.runHeld()
        dispatcher.hold()
        testScheduler.runCurrent()
        assertEquals(1, dispatcher.held())
        dispatcher.runHeld()
        opening.cancel()
        opening.join()

        io.mockk.verify(exactly = 1) { pluginManager.callEvent(any<CrateOpenPreEvent>()) }
        coVerify(exactly = 0) { keyService.consumeKey(any(), any(), any()) }
        coVerify(exactly = 0) { storage.recordOpenOperation(match { it.state == OpenOperationState.KEY_CONSUMED }, any()) }
    }

    @Test
    fun `a prize with only currency grants is paid when the player's thread is unavailable`() = runTest {
        val dispatcher = SplitDispatcher()
        val crate = testCrate(prize = grantPrize())
        val storage = mockk<StorageService>(relaxed = true)
        val economy = FakeVaultEconomy(dispatcher)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, dispatcher, economy) { dispatcher.players.refuse() }

        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Success(crate.prizes.single().id), result)
        assertEquals(listOf(java.math.BigDecimal("500")), economy.deposits)
        coVerify(exactly = 0) { storage.addPendingSnapshot(any(), any(), any(), any(), any()) }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `a prize kept pending pays its grants in the opening and not again when claimed`() = runTest {
        val dispatcher = SplitDispatcher()
        val crate = testCrate(prize = itemPrize().copy(grants = grantPrize().grants))
        val prize = crate.prizes.single()
        val playerId = player.uniqueId
        val storage = mockk<StorageService>(relaxed = true)
        val economy = FakeVaultEconomy(dispatcher)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, dispatcher, economy) { dispatcher.players.refuse() }

        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_FAILED), result)
        coVerify(exactly = 1) { storage.addPendingSnapshot(playerId, crate.id, prize.id, oneDiamondPending(filled = false), any()) }
        assertEquals(1, economy.deposits.size)
        io.mockk.verify(exactly = 0) { inventory.addItem(*anyVararg()) }

        val crateManager = mockk<CrateManager>()
        every { crateManager.byId(crate.id) } returns crate
        coEvery { storage.getPendingPrizes(playerId) } returns
            listOf(PendingPrize(crate.id, prize.id, Instant.now(), snapshot = oneDiamondPending(filled = false)))
        val summary = ClaimService(storage, crateManager, FakeDispatcher()).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), summary)
        io.mockk.verify(exactly = 1) { inventory.addItem(*anyVararg()) }
        assertEquals(1, economy.deposits.size)
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `a cancelled opening waiting for delivery pays its grants and keeps the items pending`() = runTest {
        val dispatcher = SplitDispatcher()
        val crate = testCrate(prize = itemPrize().copy(grants = grantPrize().grants))
        val prize = crate.prizes.single()
        val playerId = player.uniqueId
        val storage = mockk<StorageService>(relaxed = true)
        val economy = FakeVaultEconomy(dispatcher)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, dispatcher, economy) { dispatcher.players.hold() }

        val opening = async { pipeline.execute(player, crate, KeyType.Virtual) }
        testScheduler.runCurrent()
        opening.cancel()
        opening.join()

        assertEquals(listOf(java.math.BigDecimal("500")), economy.deposits)
        coVerify(exactly = 1) { storage.addPendingSnapshot(playerId, crate.id, prize.id, oneDiamondPending(filled = false), any()) }
        io.mockk.verify(exactly = 0) { inventory.addItem(*anyVararg()) }
    }

    @Test
    fun `a prize kept pending because its items do not fit pays each grant once and not again when claimed`() = runTest {
        assertKeptPendingPaysGrantsOnce(
            prize = itemPrize().copy(grants = twoGrants()),
            failPlayerStep = { fillInventory() },
            fixPlayerStep = { slots.clear() },
        )

        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `a prize kept pending because a reward command failed pays each grant once and not again when claimed`() = runTest {
        assertKeptPendingPaysGrantsOnce(
            prize = grantPrize().copy(commands = listOf("reward %player%"), grants = twoGrants()),
            failPlayerStep = { every { Bukkit.dispatchCommand(any(), any()) } returns false },
            fixPlayerStep = { every { Bukkit.dispatchCommand(any(), any()) } returns true },
        )

        assertEquals(listOf("opening"), reported.map { it.first })
        assertEquals("Command delivery failed for 'reward %player%'", reported.single().second.message)
    }

    @Test
    fun `a prize kept pending because a prize item is invalid pays each grant once and not again when claimed`() = runTest {
        assertKeptPendingPaysGrantsOnce(
            prize = itemPrize().copy(grants = twoGrants()),
            failPlayerStep = {
                every { ItemUtil.expandPrizeItem(any(), any()) } throws
                    IllegalStateException("Invalid prize item 'DIAMOND' in prize 'p-item'")
            },
            fixPlayerStep = { every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(oneItem()) },
        )

        assertEquals(listOf("opening"), reported.map { it.first })
        assertEquals("Invalid prize item 'DIAMOND' in prize 'p-item'", reported.single().second.message)
    }

    @Test
    fun `a grant that fails to deposit is failed and not queued while the items that do not fit are`() = runTest {
        val crate = testCrate(prize = itemPrize().copy(grants = twoGrants()))
        val prize = crate.prizes.single()
        val playerId = player.uniqueId
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = SplitDispatcher()
        val economy = FakeVaultEconomy(dispatcher)
        economy.depositAnswer = { _, amount ->
            if (amount.compareTo(java.math.BigDecimal("250")) == 0) EconomyResult.failed("deposit refused") else EconomyResult.ok()
        }
        val pipeline = pipelineHoldingAtDelivery(storage, crate, dispatcher, economy) {}
        val receipts = stubReceipts(storage)
        fillInventory()

        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_FAILED), result)
        coVerify(exactly = 1) { storage.addPendingSnapshot(playerId, crate.id, prize.id, oneDiamondPending(), any()) }
        coVerify(exactly = 1) {
            storage.advanceOpenOperation(
                any(),
                any(),
                match {
                    it.to == OpenOperationState.RECOVERABLE && it.prizeId == prize.id &&
                        it.errorMessage == "inventory full; currency grants not paid"
                },
            )
        }
        coVerify(exactly = 1) { storage.logOpen(any(), crate.id, crate.prizes.single().id, crate.prizes.single().name, KeyType.Virtual) }
        assertEquals(
            listOf(
                DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.PENDING, "item 1: DIAMOND x1"),
                DeliveryStep(DeliveryStep.CURRENCY_GRANT, DeliveryStepStatus.CONFIRMED, "500"),
                DeliveryStep(DeliveryStep.CURRENCY_GRANT, DeliveryStepStatus.FAILED, "250"),
            ),
            receipts.values.single().deliverySteps,
        )
        val (source, failure) = reported.single()
        assertEquals("opening", source)
        assertEquals("Currency reward grants not paid for prize p-item of crate ${crate.id}: prizes.p-item.grants[1].amount", failure.message)
    }

    @Test
    fun `a deposit that throws a linkage error still tries every grant and logs each one not paid`() = runTest {
        val errors = CopyOnWriteArrayList<String>()
        val logger = Logger.getAnonymousLogger().apply {
            useParentHandlers = false
            addHandler(object : java.util.logging.Handler() {
                override fun publish(record: java.util.logging.LogRecord) {
                    if (record.level == java.util.logging.Level.SEVERE) errors += record.message
                }

                override fun flush() = Unit

                override fun close() = Unit
            })
        }
        LogUtil.init(logger, ErrorReports().apply { install({ source, error -> reported += source to error }, { source, error -> reported += source to error }) })
        val crate = testCrate(prize = grantPrize().copy(grants = twoGrants()))
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = SplitDispatcher()
        val economy = FakeVaultEconomy(dispatcher)
        economy.depositAnswer = { _, amount ->
            if (amount.compareTo(java.math.BigDecimal("500")) == 0) throw NoSuchMethodError("depositPlayer") else EconomyResult.failed("deposit refused")
        }
        val pipeline = pipelineHoldingAtDelivery(storage, crate, dispatcher, economy) {}

        val result = pipeline.execute(player, crate, KeyType.Virtual)

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_INCOMPLETE), result)
        coVerify(exactly = 0) { storage.addPendingSnapshot(any(), any(), any(), any(), any()) }
        assertEquals(listOf(java.math.BigDecimal("500"), java.math.BigDecimal("250")), economy.deposits)
        val unpaid = errors.filter { it.startsWith("Could not pay") }
        assertEquals(2, unpaid.size, "each unpaid grant is logged: $errors")
        assertTrue(unpaid[0].contains("500 at prizes.p-item.grants[0].amount") && unpaid[0].contains("NoSuchMethodError: depositPlayer"))
        assertTrue(unpaid[1].contains("250 at prizes.p-item.grants[1].amount") && unpaid[1].contains("deposit refused"))
        assertTrue(unpaid.all { it.contains("TestPlayer") && it.endsWith("Pay it by hand") })
        val failure = reported.single().second
        assertEquals(
            "Currency reward grants not paid for prize p-grant of crate ${crate.id}: " +
                "prizes.p-item.grants[0].amount, prizes.p-item.grants[1].amount",
            failure.message,
        )
    }

    @Test
    fun `a cancelled opening waiting for delivery still records its prize as pending`() = runTest {
        val dispatcher = FakeDispatcher()
        val crate = testCrate(prize = itemPrize())
        val prize = crate.prizes.single()
        val playerId = player.uniqueId
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, dispatcher) { dispatcher.hold() }
        coEvery { storage.addPendingSnapshot(any(), any(), any(), any(), any()) } coAnswers { yield() }

        val opening = async { pipeline.execute(player, crate, KeyType.Virtual) }
        testScheduler.runCurrent()
        assertEquals(1, dispatcher.held())

        opening.cancel()
        opening.join()
        dispatcher.runHeld()

        coVerify(exactly = 1) { storage.addPendingSnapshot(playerId, crate.id, prize.id, unbuiltPending(prize), any()) }
        coVerify { storage.advanceOpenOperation(any(), any(), match { it.to == OpenOperationState.RECOVERABLE && it.prizeId == prize.id }) }
        coVerify(exactly = 1) { storage.logOpen(any(), crate.id, crate.prizes.single().id, crate.prizes.single().name, KeyType.Virtual) }
        io.mockk.verify(exactly = 0) { inventory.addItem(*anyVararg()) }
    }

    @Test
    fun `an opening cancelled after its delivery task ran records the prize as delivered`() = runTest {
        val dispatcher = FakeDispatcher()
        val crate = testCrate(prize = itemPrize())
        val prize = crate.prizes.single()
        val playerId = player.uniqueId
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, dispatcher) { dispatcher.hold() }
        coEvery { storage.logOpen(any(), any(), any(), any(), any()) } coAnswers { yield() }

        val opening = async { pipeline.execute(player, crate, KeyType.Virtual) }
        testScheduler.runCurrent()
        assertEquals(1, dispatcher.held())
        dispatcher.runHeld()
        io.mockk.verify(exactly = 1) { inventory.addItem(*anyVararg()) }

        opening.cancel()
        opening.join()

        coVerify(exactly = 1) { storage.logOpen(playerId, crate.id, prize.id, prize.name, KeyType.Virtual) }
        coVerify(exactly = 1) { storage.setCooldown(playerId, crate.id, any()) }
        coVerify {
            storage.advanceOpenOperation(
                any(),
                any(),
                match { it.to == OpenOperationState.DELIVERED && it.prizeId == prize.id && it.step == "prize delivered" },
            )
        }
        coVerify(exactly = 0) { storage.addPendingSnapshot(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { storage.advanceOpenOperation(any(), any(), match { it.to == OpenOperationState.RECOVERABLE }) }
        io.mockk.verify(exactly = 1) { inventory.addItem(*anyVararg()) }
    }

    @Test
    fun `closing the openings lets a running one record its prize and refuses a later one`() = runTest {
        val dispatcher = FakeDispatcher()
        val crate = testCrate(prize = itemPrize())
        val prize = crate.prizes.single()
        val playerId = player.uniqueId
        val storage = mockk<StorageService>(relaxed = true)
        val pipeline = pipelineHoldingAtDelivery(storage, crate, dispatcher) { dispatcher.hold() }

        val running = async { pipeline.execute(player, crate, KeyType.Virtual) }
        testScheduler.runCurrent()
        assertEquals(1, pipeline.close(java.time.Duration.ZERO))

        dispatcher.refuse()

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_FAILED), running.await())
        coVerify(exactly = 1) { storage.addPendingSnapshot(playerId, crate.id, prize.id, unbuiltPending(prize), any()) }
        assertEquals(0, pipeline.close(java.time.Duration.ZERO))

        assertEquals(OpeningResult.Failure(FailureReason.CANCELLED_BY_EVENT), pipeline.execute(player, crate, KeyType.Virtual))
        coVerify(exactly = 1) { storage.findOpenOperationByRequest(any(), any(), any()) }
    }

    /**
     * A pipeline that opens [crate] with a key the player holds and runs [beforeDelivery] once the prize is chosen,
     * before the delivery is dispatched.
     */
    private fun pipelineHoldingAtDelivery(
        storage: StorageService,
        crate: CrateDefinition,
        dispatcher: so.alaz.taffy.platform.Dispatcher,
        economy: FakeVaultEconomy? = null,
        beforeDelivery: () -> Unit,
    ): OpeningPipeline {
        val keyService = mockk<KeyService>()
        val prizeEngine = mockk<PrizeEngine>()
        val pityTracker = mockk<PityTracker>()
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(oneItem())
        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        coEvery { keyService.countKeys(player, crate, KeyType.Virtual) } returns crate.requiredKeys
        coEvery { keyService.consumeKey(player, crate, KeyType.Virtual) } returns true
        coEvery { prizeEngine.select(crate, null, 0) } answers {
            beforeDelivery()
            selection(crate.prizes.single())
        }
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)
        return OpeningPipeline(keyService, prizeEngine, pityTracker, storage, dispatcher, CrateEligibilityService(), { economy })
    }

    /** Fills every storage slot of [inventory] except the last [emptySlots] with a full stack of stone. */
    private fun fillInventory(emptySlots: Int = 0) = slots.fill(emptySlots)

    /** A stack of 64 diamonds. */
    private fun fullStack(): ItemStack = InventorySlots.stack(Material.DIAMOND, 64)

    /** A stack of 1 diamond. */
    private fun oneItem(): ItemStack = InventorySlots.stack(Material.DIAMOND, 1)

    /** A pending prize of one stored diamond, whose placeholders were filled in before it was stored when [filled]. */
    private fun oneDiamondPending(filled: Boolean = true) =
        PrizeSnapshot(items = listOf(SnapshotItem.Stack(FakeItemCodec.encoded(Material.DIAMOND), 1, filled)))

    /** A pending prize of [amount] stored emeralds left over from a delivery, with their placeholders filled in. */
    private fun emeraldsPending(amount: Int) =
        PrizeSnapshot(items = listOf(SnapshotItem.Stack(FakeItemCodec.encoded(Material.EMERALD), amount, filled = true)))

    /** A pending prize of the only item of [prize], kept as its definition since it was not built. */
    private fun unbuiltPending(prize: Prize) = PrizeSnapshot(items = listOf(SnapshotItem.Unbuilt(prize.items.single())))

    /**
     * Opens a crate whose only prize is [prize], with the player's step failing through [failPlayerStep], and checks
     * that the prize is kept pending and that each grant of [twoGrants] is deposited once in the opening.
     * Then makes the player's step succeed through [fixPlayerStep], claims what the opening kept pending and checks
     * that the claim gives it and deposits nothing.
     */
    private suspend fun assertKeptPendingPaysGrantsOnce(
        prize: Prize,
        failPlayerStep: () -> Unit,
        fixPlayerStep: () -> Unit,
    ) {
        val crate = testCrate(prize = prize)
        val playerId = player.uniqueId
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = SplitDispatcher()
        val economy = FakeVaultEconomy(dispatcher)
        val operationId = "grants-op"
        val pipeline = pipelineHoldingAtDelivery(storage, crate, dispatcher, economy) {}
        val written = CopyOnWriteArrayList<PrizeSnapshot>()
        coEvery { storage.addPendingSnapshot(playerId, crate.id, prize.id, capture(written), any()) } returns Unit
        failPlayerStep()

        val result = pipeline.execute(player, crate, KeyType.Virtual, requestId = operationId)

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_FAILED), result)
        assertEquals(1, written.size)
        coVerify(exactly = 1) { storage.advanceOpenOperation(any(), any(), match { it.to == OpenOperationState.RECOVERABLE && it.prizeId == prize.id }) }
        coVerify(exactly = 1) { storage.findOpenOperationByRequest(operationId, playerId, crate.id) }
        assertEquals(listOf(java.math.BigDecimal("500"), java.math.BigDecimal("250")), economy.deposits)

        fixPlayerStep()
        val crateManager = mockk<CrateManager>()
        every { crateManager.byId(crate.id) } returns crate
        coEvery { storage.getPendingPrizes(playerId) } returns
            listOf(PendingPrize(crate.id, prize.id, Instant.now(), snapshot = written.single()))
        val summary = ClaimService(storage, crateManager, FakeDispatcher()).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), summary)
        assertEquals(2, economy.deposits.size)
    }

    private fun twoGrants() = listOf(
        PrizeGrant.CurrencyGrant(java.math.BigDecimal("500"), setting = "prizes.p-item.grants[0].amount"),
        PrizeGrant.CurrencyGrant(java.math.BigDecimal("250"), setting = "prizes.p-item.grants[1].amount"),
    )

    private fun grantPrize() = Prize(
        id = "p-grant",
        name = "Grant Prize",
        tier = null,
        weight = 1,
        broadcast = false,
        broadcastMessage = "",
        items = emptyList(),
        commands = emptyList(),
        messages = emptyList(),
        grants = listOf(PrizeGrant.CurrencyGrant(java.math.BigDecimal("500"), setting = "prizes.p-grant.grants[0].amount")),
    )

    private fun commandPrize() = Prize(
        id = "p-commands",
        name = "Command Prize",
        tier = null,
        weight = 1,
        broadcast = false,
        broadcastMessage = "",
        items = emptyList(),
        commands = listOf("first %player%", "second %player%", "third %player%"),
        messages = emptyList(),
    )

    private fun itemPrize() = Prize(
        id = "p-item",
        name = "Item Prize",
        tier = null,
        weight = 1,
        broadcast = false,
        broadcastMessage = "",
        items = listOf(so.alaz.slate.crate.PrizeItem("DIAMOND", amount = 1)),
        commands = emptyList(),
        messages = emptyList(),
    )

    /** A crate with a common and a rare prize, in that order, whose pity guarantees the rare tier. */
    private fun pityCrate(opensRequired: Int) = testCrate().copy(
        prizes = listOf(defaultPrize().copy(id = "common", tier = "common"), defaultPrize().copy(id = "rare", tier = "rare")),
        pityConfig = PityConfig(enabled = true, opensRequired = opensRequired, guaranteedTier = "rare"),
    )

    /** A pipeline that opens [crate] with a key the player holds, counting pity through [pityTracker]. */
    private fun pityPipeline(
        crate: CrateDefinition,
        pityTracker: PityTracker,
        selection: PrizeEngine.() -> Unit,
    ): OpeningPipeline {
        val keyService = mockk<KeyService>()
        val prizeEngine = mockk<PrizeEngine>()
        val storage = mockk<StorageService>(relaxed = true)
        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        coEvery { keyService.countKeys(player, crate, KeyType.Virtual) } returns crate.requiredKeys
        coEvery { keyService.consumeKey(player, crate, KeyType.Virtual) } returns true
        prizeEngine.selection()
        stubCreatedOperation(storage, player.uniqueId, crate.id, KeyType.Virtual)
        return OpeningPipeline(keyService, prizeEngine, pityTracker, storage, FakeDispatcher(), CrateEligibilityService())
    }

    private fun testCrate(
        prize: Prize = defaultPrize(),
        allowedWorlds: Set<String> = emptySet(),
    ) = CrateDefinition(
        id = "basic",
        name = "Basic",
        type = CrateType.Unknown,
        keyDefinition = KeyDefinition("Key", emptyList(), Material.TRIPWIRE_HOOK, emptyList(), null, KeyProvider.Vanilla, null, false),
        prizes = listOf(prize),
        allowedWorlds = allowedWorlds,
    )

    private fun defaultPrize() = Prize(
        id = "p1",
        name = "Prize",
        tier = null,
        weight = 1,
        broadcast = false,
        broadcastMessage = "",
        items = emptyList(),
        commands = emptyList(),
        messages = listOf("<green>win</green>"),
    )

    private fun hasClick(component: Component): Boolean =
        component.clickEvent() != null || component.children().any(::hasClick)

    private fun stubCreatedOperation(storage: StorageService, playerId: UUID, crateId: String, keyType: KeyType) {
        stubReceipts(storage)
    }

    private companion object {
        const val STORAGE_SLOTS = 36
    }
}
