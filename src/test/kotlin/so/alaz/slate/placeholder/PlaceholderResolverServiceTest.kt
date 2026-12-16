package so.alaz.slate.placeholder

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.bukkit.Material
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.key.KeyService
import so.alaz.slate.storage.StorageService
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.ThreadTag

class PlaceholderResolverServiceTest {
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.Unconfined)
    private val dispatcher = FakeDispatcher()
    private val warnings = CopyOnWriteArrayList<LogRecord>()
    private val logger = Logger.getAnonymousLogger().apply {
        useParentHandlers = false
        addHandler(
            object : Handler() {
                override fun publish(record: LogRecord) {
                    if (record.level == Level.WARNING) warnings += record
                }

                override fun flush() = Unit

                override fun close() = Unit
            },
        )
    }

    private val reported = CopyOnWriteArrayList<Pair<String, Throwable>>()
    private val errors = ErrorReports().apply { install { source, error -> reported += source to error } }

    private val crate = testCrate("astral")
    private val keys = mockk<KeyService>()
    private val storage = mockk<StorageService>()
    private val aliceId = UUID.randomUUID()
    private val bobId = UUID.randomUUID()
    private val alice = onlinePlayer(aliceId)
    private val bob = onlinePlayer(bobId)
    private val online = mapOf(aliceId to alice, bobId to bob)

    @AfterEach
    fun teardown() {
        job.cancel()
    }

    @Test
    fun `a first request is empty and the value arrives with one refresh`() {
        val read = CompletableDeferred<Int>()
        coEvery { storage.getPityCount(aliceId, "astral") } coAnswers { read.await() }
        val resolver = resolver()

        assertEquals("", resolver.resolve(alice, "pity:astral"))
        assertEquals("", resolver.resolve(alice, "pity:astral"))
        read.complete(2)

        assertEquals("2", resolver.resolve(alice, "pity:astral"))
        coVerify(exactly = 1) { storage.getPityCount(aliceId, "astral") }
    }

    @Test
    fun `counts physical keys on the thread that owns the player, never through countKeys`() {
        every { keys.countPhysicalKeys(alice, crate) } returns 3
        dispatcher.hold()
        val resolver = resolver()

        assertEquals("", resolver.resolve(alice, "physical_keys:astral"))
        assertEquals(listOf<ThreadTag>(ThreadTag.entity(aliceId)), dispatcher.tags())
        dispatcher.runHeld()

        assertEquals("3", resolver.resolve(alice, "physical_keys:astral"))
        coVerify(exactly = 0) { keys.countKeys(any(), any(), any()) }
    }

    @Test
    fun `eligibility_preview is false for a player whose slate preview node for the crate is false`() {
        every { alice.hasPermission("slate.player.preview") } returns true
        every { alice.isPermissionSet("slate.preview.astral") } returns true
        every { alice.hasPermission("slate.preview.astral") } returns false
        every { bob.hasPermission("slate.player.preview") } returns true
        every { bob.isPermissionSet("slate.preview.astral") } returns false
        dispatcher.hold()
        val resolver = resolver()

        assertEquals("", resolver.resolve(alice, "eligibility_preview:astral"))
        assertEquals("", resolver.resolve(bob, "eligibility_preview:astral"))
        assertEquals(listOf(ThreadTag.entity(aliceId), ThreadTag.entity(bobId)), dispatcher.tags())
        dispatcher.runHeld()

        assertEquals("false", resolver.resolve(alice, "eligibility_preview:astral"))
        assertEquals("true", resolver.resolve(bob, "eligibility_preview:astral"))
    }

    @Test
    fun `keeps answering the last value while a restore holds the next read`() {
        val held = CompletableDeferred<Int>()
        var reads = 0
        coEvery { storage.countTotalOpens("astral") } coAnswers {
            reads++
            if (reads == 1) 4 else held.await()
        }
        val resolver = resolver(timeToLive = Duration.ofNanos(1))

        assertEquals("4", resolver.resolve(alice, "crate_open_total:astral"))
        Thread.sleep(1)
        assertEquals("4", resolver.resolve(alice, "crate_open_total:astral"))
        assertEquals("4", resolver.resolve(bob, "crate_open_total:astral"))
        coVerify(exactly = 2) { storage.countTotalOpens("astral") }

        held.complete(5)
        assertEquals("5", resolver.resolve(alice, "crate_open_total:astral"))
    }

    @Test
    fun `forgetting a player drops that player's values only`() {
        coEvery { storage.getPityCount(any(), "astral") } returns 2
        coEvery { storage.countTotalOpens("astral") } returns 4
        val resolver = resolver()
        assertEquals("2", resolver.resolve(alice, "pity:astral"))
        assertEquals("2", resolver.resolve(bob, "pity:astral"))
        assertEquals("4", resolver.resolve(alice, "crate_open_total:astral"))

        resolver.forget(aliceId)

        assertEquals("2", resolver.resolve(alice, "pity:astral"))
        assertEquals("2", resolver.resolve(bob, "pity:astral"))
        assertEquals("4", resolver.resolve(alice, "crate_open_total:astral"))
        coVerify(exactly = 2) { storage.getPityCount(aliceId, "astral") }
        coVerify(exactly = 1) { storage.getPityCount(bobId, "astral") }
        coVerify(exactly = 1) { storage.countTotalOpens("astral") }
    }

    @Test
    fun `clearing drops every value`() {
        coEvery { storage.getPityCount(any(), "astral") } returns 2
        coEvery { storage.countTotalOpens("astral") } returns 4
        val resolver = resolver()
        resolver.resolve(alice, "pity:astral")
        resolver.resolve(alice, "crate_open_total:astral")

        resolver.clear()

        assertEquals("2", resolver.resolve(alice, "pity:astral"))
        assertEquals("4", resolver.resolve(alice, "crate_open_total:astral"))
        coVerify(exactly = 2) { storage.getPityCount(aliceId, "astral") }
        coVerify(exactly = 2) { storage.countTotalOpens("astral") }
    }

    @Test
    fun `a player gone before the refresh runs leaves no value and logs nothing`() {
        dispatcher.refuse()
        val resolver = resolver()

        assertEquals("", resolver.resolve(alice, "physical_keys:astral"))
        assertEquals(emptyList<LogRecord>(), warnings.toList())
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
        verify(exactly = 0) { keys.countPhysicalKeys(any(), any()) }
    }

    @Test
    fun `a failed read keeps the last value and is logged and reported`() {
        var reads = 0
        coEvery { storage.countTotalOpens("astral") } coAnswers {
            reads++
            if (reads == 1) 4 else error("database down")
        }
        val resolver = resolver(timeToLive = Duration.ofNanos(1))

        assertEquals("4", resolver.resolve(alice, "crate_open_total:astral"))
        Thread.sleep(1)
        assertEquals("4", resolver.resolve(alice, "crate_open_total:astral"))
        assertEquals(1, warnings.size)
        assertEquals(listOf("placeholder"), reported.map { it.first })
        assertEquals("database down", reported.single().second.message)
    }

    @Test
    fun `the cooldown counts down from the cached end on every request`() {
        val lastOpen = Instant.parse("2026-12-15T12:00:00Z")
        coEvery { storage.getCooldown(aliceId, "astral") } returns lastOpen
        var now = lastOpen.plusSeconds(30)
        val clock = object : Clock() {
            override fun getZone() = ZoneOffset.UTC

            override fun withZone(zone: java.time.ZoneId?) = this

            override fun instant(): Instant = now
        }
        val resolver = resolver(clock = clock, crate = testCrate("astral", cooldownMinutes = 2))

        assertEquals("1m 30s", resolver.resolve(alice, "cooldown:astral"))
        assertEquals("true", resolver.resolve(alice, "cooldown_active:astral"))
        now = lastOpen.plusSeconds(115)
        assertEquals("5s", resolver.resolve(alice, "cooldown_remaining:astral"))
        now = lastOpen.plusSeconds(120)
        assertEquals("ready", resolver.resolve(alice, "cooldown:astral"))
        assertEquals("false", resolver.resolve(alice, "cooldown_active:astral"))
        coVerify(exactly = 1) { storage.getCooldown(aliceId, "astral") }
    }

    @Test
    fun `answers from crate files at once`() {
        val resolver = resolver()

        assertEquals("Astral", resolver.resolve(null, "crate_name:astral"))
        assertEquals("0", resolver.resolve(null, "crate_prizes:astral"))
    }

    @Test
    fun `gives N A for an offline player or an unknown crate and null for no Slate placeholder`() {
        val resolver = resolver()

        assertNull(resolver.resolve(alice, "keys_astral"))
        assertNull(resolver.resolve(alice, "nothing:astral"))
        assertEquals("N/A", resolver.resolve(null, "keys:astral"))
        assertEquals("N/A", resolver.resolve(alice, "keys:unknown"))
        assertEquals("N/A", resolver.resolve(null, "crate_name:unknown"))
    }

    private fun resolver(
        timeToLive: Duration = PlaceholderResolverService.TIME_TO_LIVE,
        clock: Clock = Clock.systemUTC(),
        crate: CrateDefinition = this.crate,
    ) = PlaceholderResolverService(
        crates = { if (it == crate.id) crate else null },
        keys = keys,
        storage = storage,
        anchors = AnchorService(storage),
        eligibility = CrateEligibilityService(),
        dispatcher = dispatcher,
        scope = scope,
        logger = logger,
        errors = errors,
        onlinePlayer = online::get,
        playerByName = { null },
        playerName = { null },
        clock = clock,
        timeToLive = timeToLive,
    )

    private fun onlinePlayer(id: UUID): Player = mockk { every { uniqueId } returns id }

    private fun testCrate(id: String, cooldownMinutes: Long = 0): CrateDefinition =
        CrateDefinition(
            id = id,
            name = "Astral",
            keyDefinition = KeyDefinition(
                name = "Key",
                lore = emptyList(),
                material = Material.TRIPWIRE_HOOK,
                customModelData = emptyList(),
                customItemId = null,
                provider = KeyProvider.Vanilla,
                providerItemId = null,
                glowing = false,
            ),
            prizes = emptyList(),
            cooldown = cooldownMinutes.minutes,
        )
}
