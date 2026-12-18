package so.alaz.slate.key

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerJoinEvent
import org.junit.jupiter.api.AfterEach
import org.bukkit.Material
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import so.alaz.slate.crate.CrateConfigException
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.CustomItemPlugin
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.ErrorReports

class HeldKeyGivesTest {
    private val playerId = UUID.randomUUID()
    private val player = mockk<Player> {
        every { uniqueId } returns playerId
        every { name } returns "Steve"
    }
    private val crate = mockk<CrateDefinition> {
        every { id } returns "alpha"
        every { keyDefinition } returns key(KeyProvider.Nexo)
    }
    private val keyService = mockk<KeyService>()
    private val records = CopyOnWriteArrayList<LogRecord>()

    @Volatile
    private var nexoLoading = true

    @Volatile
    private var online: Player? = player

    @Volatile
    private var crateLoaded = true

    @BeforeEach
    fun captureLog() {
        val logger = Logger.getAnonymousLogger().apply {
            useParentHandlers = false
            addHandler(object : Handler() {
                override fun publish(record: LogRecord) {
                    records += record
                }

                override fun flush() = Unit

                override fun close() = Unit
            })
        }
        LogUtil.init(logger, ErrorReports())
    }

    @AfterEach
    fun resetLog() {
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports().apply { clear() })
    }

    @Test
    fun `a give that arrives while the key plugin is loading is held and given once the plugin has loaded`() = runTest {
        coEvery { keyService.givePhysicalKeys(player, crate, 3) } throws loadingNexo() andThen 3
        val gives = heldKeyGives()

        val result = gives.give(player, crate, 3)
        gives.deliverReady()
        testScheduler.advanceUntilIdle()

        assertEquals(PhysicalKeyGive.Held(CustomItemPlugin.NEXO), result)
        assertEquals(listOf(HeldKeyGive(playerId, "Steve", "alpha", 3, CustomItemPlugin.NEXO)), gives.held())
        coVerify(exactly = 1) { keyService.givePhysicalKeys(player, crate, 3) }

        nexoLoading = false
        gives.deliverReady()
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 2) { keyService.givePhysicalKeys(player, crate, 3) }
        assertEquals(emptyList<HeldKeyGive>(), gives.held())
        assertTrue(records.any { it.message.startsWith("Gave 3/3 held physical key(s) of crate 'alpha' to Steve") })
    }

    @Test
    fun `a held give whose player is offline is given when the player joins`() = runTest {
        coEvery { keyService.givePhysicalKeys(player, crate, 2) } throws loadingNexo() andThen 2
        val gives = heldKeyGives()
        gives.give(player, crate, 2)
        online = null
        nexoLoading = false

        gives.deliverReady()
        testScheduler.advanceUntilIdle()
        assertEquals(1, gives.held().size)

        online = player
        gives.onJoin(mockk<PlayerJoinEvent> { every { player } returns this@HeldKeyGivesTest.player })
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 2) { keyService.givePhysicalKeys(player, crate, 2) }
        assertEquals(emptyList<HeldKeyGive>(), gives.held())
    }

    @Test
    fun `a held give whose plugin is loading again at delivery stays held`() = runTest {
        coEvery { keyService.givePhysicalKeys(player, crate, 1) } throws loadingNexo()
        val gives = heldKeyGives()
        gives.give(player, crate, 1)
        nexoLoading = false

        gives.deliverReady()
        testScheduler.advanceUntilIdle()

        assertEquals(listOf(HeldKeyGive(playerId, "Steve", "alpha", 1, CustomItemPlugin.NEXO)), gives.held())
    }

    @Test
    fun `a held give whose player's thread takes no task stays held and is given at the next delivery`() = runTest {
        coEvery { keyService.givePhysicalKeys(player, crate, 2) } throws loadingNexo() andThenThrows
            EntityUnavailableException(playerId) andThen 2
        val gives = heldKeyGives()
        gives.give(player, crate, 2)
        nexoLoading = false

        gives.deliverReady()
        testScheduler.advanceUntilIdle()

        assertEquals(listOf(HeldKeyGive(playerId, "Steve", "alpha", 2, CustomItemPlugin.NEXO)), gives.held())
        coVerify(exactly = 2) { keyService.givePhysicalKeys(player, crate, 2) }

        gives.deliverReady()
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 3) { keyService.givePhysicalKeys(player, crate, 2) }
        assertEquals(emptyList<HeldKeyGive>(), gives.held())
        assertTrue(records.any { it.message.startsWith("Gave 2/2 held physical key(s) of crate 'alpha' to Steve") })
        assertEquals(emptyList<LogRecord>(), records.filter { it.level == Level.WARNING })
    }

    @Test
    fun `a give to an offline player while the key plugin is loading is held and given when the player joins`() = runTest {
        coEvery { keyService.givePhysicalKeys(player, crate, 5) } returns 5
        online = null
        val gives = heldKeyGives()

        val result = gives.holdForOffline(playerId, "Steve", crate, 5)
        nexoLoading = false
        gives.deliverReady()
        testScheduler.advanceUntilIdle()

        assertEquals(PhysicalKeyGive.Held(CustomItemPlugin.NEXO), result)
        assertEquals(listOf(HeldKeyGive(playerId, "Steve", "alpha", 5, CustomItemPlugin.NEXO)), gives.held())
        coVerify(exactly = 0) { keyService.givePhysicalKeys(any(), any(), any()) }

        online = player
        gives.onJoin(mockk<PlayerJoinEvent> { every { player } returns this@HeldKeyGivesTest.player })
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 1) { keyService.givePhysicalKeys(player, crate, 5) }
        assertEquals(emptyList<HeldKeyGive>(), gives.held())
    }

    @Test
    fun `a give to an offline player is not held when the key plugin is not loading or no plugin builds the key`() = runTest {
        online = null
        nexoLoading = false
        val vanilla = mockk<CrateDefinition> {
            every { id } returns "beta"
            every { keyDefinition } returns key(KeyProvider.Vanilla)
        }
        val gives = heldKeyGives()

        assertNull(gives.holdForOffline(playerId, "Steve", crate, 1))
        nexoLoading = true
        assertNull(gives.holdForOffline(playerId, "Steve", vanilla, 1))

        assertEquals(emptyList<HeldKeyGive>(), gives.held())
    }

    @Test
    fun `a give whose key id is wrong is refused and not held`() = runTest {
        coEvery { keyService.givePhysicalKeys(player, crate, 1) } throws
            CrateConfigException("key.providerItemId of crate 'alpha': nexo:nope was not built")
        val gives = heldKeyGives()

        assertThrows<CrateConfigException> { gives.give(player, crate, 1) }

        assertEquals(emptyList<HeldKeyGive>(), gives.held())
    }

    @Test
    fun `a held give whose crate is no longer loaded is logged with the command that gives it again`() = runTest {
        coEvery { keyService.givePhysicalKeys(player, crate, 2) } throws loadingNexo()
        val gives = heldKeyGives()
        gives.give(player, crate, 2)
        crateLoaded = false
        nexoLoading = false

        gives.deliverReady()
        testScheduler.advanceUntilIdle()

        assertEquals(emptyList<HeldKeyGive>(), gives.held())
        coVerify(exactly = 1) { keyService.givePhysicalKeys(player, crate, 2) }
        assertEquals(
            listOf(
                "2 held physical key(s) of crate 'alpha' were not given to Steve ($playerId): the crate is no longer " +
                    "loaded; give them again with /slate key give Steve alpha 2 --physical",
            ),
            records.filter { it.level == Level.WARNING }.map { it.message },
        )
    }

    @Test
    fun `a held give whose key is refused at delivery is logged with the command that gives it again`() = runTest {
        coEvery { keyService.givePhysicalKeys(player, crate, 1) } throws loadingNexo() andThenThrows
            CrateConfigException("key.providerItemId of crate 'alpha': nexo:ruby_key was not built")
        val gives = heldKeyGives()
        gives.give(player, crate, 1)
        nexoLoading = false

        gives.deliverReady()
        testScheduler.advanceUntilIdle()

        assertEquals(emptyList<HeldKeyGive>(), gives.held())
        assertEquals(
            listOf(
                "1 held physical key(s) of crate 'alpha' were not given to Steve ($playerId): key.providerItemId of " +
                    "crate 'alpha': nexo:ruby_key was not built; give them again with " +
                    "/slate key give Steve alpha 1 --physical",
            ),
            records.filter { it.level == Level.WARNING }.map { it.message },
        )
    }

    @Test
    fun `close logs each held give with the command that gives it again, and a later give at once`() = runTest {
        coEvery { keyService.givePhysicalKeys(player, crate, any()) } throws loadingNexo()
        val gives = heldKeyGives()
        gives.give(player, crate, 3)

        val left = gives.close()
        gives.give(player, crate, 4)

        assertEquals(listOf(HeldKeyGive(playerId, "Steve", "alpha", 3, CustomItemPlugin.NEXO)), left)
        assertEquals(emptyList<HeldKeyGive>(), gives.held())
        assertEquals(
            listOf(
                "3 held physical key(s) of crate 'alpha' were not given to Steve ($playerId): Nexo had not loaded " +
                    "its items; give them again with /slate key give Steve alpha 3 --physical",
                "4 held physical key(s) of crate 'alpha' were not given to Steve ($playerId): Nexo had not loaded " +
                    "its items; give them again with /slate key give Steve alpha 4 --physical",
            ),
            records.filter { it.level == Level.WARNING }.map { it.message },
        )
    }

    private fun TestScope.heldKeyGives() = HeldKeyGives(
        scope = this,
        keyService = keyService,
        crates = { id -> crate.takeIf { id == "alpha" && crateLoaded } },
        onlinePlayer = { id -> online?.takeIf { it.uniqueId == id } },
        loading = { plugin -> plugin == CustomItemPlugin.NEXO && nexoLoading },
    )

    private fun key(provider: KeyProvider) = KeyDefinition(
        name = "Key",
        lore = emptyList(),
        material = Material.TRIPWIRE_HOOK,
        customModelData = emptyList(),
        customItemId = null,
        provider = provider,
        providerItemId = "ruby_key".takeIf { provider.plugin != null },
        glowing = false,
    )

    private fun loadingNexo() = ItemPluginLoadingException(
        CustomItemPlugin.NEXO,
        "key.providerItemId of crate 'alpha': nexo:ruby_key was not built: Nexo is still loading its items (NOT_READY)",
    )
}
