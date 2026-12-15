package so.alaz.slate.placeholder

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.function.Supplier
import java.util.logging.Logger
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerQuitEvent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.key.KeyServiceImpl
import so.alaz.slate.key.KeyType
import so.alaz.slate.scheduler.GlobalDispatcher
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.createPluginScope
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.ThreadTag

/**
 * Calls [SlatePlaceholderExpansion.onRequest] on a single thread that stands in for the server thread of Paper, with
 * a dispatcher that queues [ThreadTag.GLOBAL] and every entity tag on that thread, as Taffy's scheduler does on Paper,
 * and the key service wired over [GlobalDispatcher] as Slate wires it. A request that waits for work queued on the
 * server thread never returns, and fails the test when [CALL_TIMEOUT_SECONDS] pass.
 */
class SlatePlaceholderExpansionTest {
    private val serverThread: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, SERVER_THREAD) }
    private val asyncThreads: ExecutorService = Executors.newCachedThreadPool()
    private val paperDispatcher = object : Dispatcher {
        override fun <T> dispatch(tag: ThreadTag, task: Supplier<T>): CompletableFuture<T> =
            CompletableFuture.supplyAsync(task, if (tag == ThreadTag.ASYNC) asyncThreads else serverThread)
    }
    private val job = SupervisorJob()
    private val scope = createPluginScope(job)

    private val crate = testCrate("astral")
    private val crateManager = mockk<CrateManager> { every { byId("astral") } returns crate }
    private val storage = mockk<StorageService>()
    private val keys = spyk(KeyServiceImpl(crateManager, storage, GlobalDispatcher(paperDispatcher)))
    private val countedOn = mutableListOf<String>()

    private val id = UUID.randomUUID()
    private val player = mockk<Player>().also { player ->
        every { player.uniqueId } returns id
        every { player.player } returns player
    }

    private val resolver = PlaceholderResolverService(
        crates = crateManager::byId,
        keys = keys,
        storage = storage,
        anchors = AnchorService(storage),
        eligibility = CrateEligibilityService(),
        dispatcher = paperDispatcher,
        scope = scope,
        logger = Logger.getAnonymousLogger(),
        errors = ErrorReports(),
        onlinePlayer = { if (it == id) player else null },
    )
    private val expansion = SlatePlaceholderExpansion("Slate", "test", resolver)

    init {
        coEvery { storage.getVirtualKeys(id, "astral") } returns 7
        every { keys.countPhysicalKeys(player, crate) } answers {
            synchronized(countedOn) { countedOn += Thread.currentThread().name }
            3
        }
    }

    @AfterEach
    fun teardown() {
        job.cancel()
        serverThread.shutdownNow()
        asyncThreads.shutdownNow()
    }

    @Test
    fun `physical keys answer on the server thread without waiting, then give the value after one refresh`() {
        assertEquals("", requestOnServerThread("physical_keys:astral"))

        awaitAnswer("physical_keys:astral", "3")
        verify(exactly = 1) { keys.countPhysicalKeys(player, crate) }
        coVerify(exactly = 0) { keys.countKeys(any(), any(), KeyType.Physical) }
        assertEquals(listOf(SERVER_THREAD), synchronized(countedOn) { countedOn.toList() })
    }

    @Test
    fun `all keys answer on the server thread without waiting, then give the value after one refresh`() {
        assertEquals("", requestOnServerThread("keys:astral"))

        awaitAnswer("keys:astral", "10")
        coVerify(exactly = 1) { storage.getVirtualKeys(id, "astral") }
        verify(exactly = 1) { keys.countPhysicalKeys(player, crate) }
    }

    @Test
    fun `a player who quits is forgotten, so the next request starts empty and refreshes again`() {
        requestOnServerThread("physical_keys:astral")
        awaitAnswer("physical_keys:astral", "3")

        val quit = mockk<PlayerQuitEvent> { every { player } returns this@SlatePlaceholderExpansionTest.player }
        PlaceholderQuitListener(resolver) {}.onQuit(quit)

        assertEquals("", requestOnServerThread("physical_keys:astral"))
        awaitAnswer("physical_keys:astral", "3")
        verify(exactly = 2) { keys.countPhysicalKeys(player, crate) }
    }

    @Test
    fun `clearing the cache, as a reload and a disable do, drops every value`() {
        requestOnServerThread("keys:astral")
        awaitAnswer("keys:astral", "10")

        resolver.clear()

        assertEquals("", requestOnServerThread("keys:astral"))
        awaitAnswer("keys:astral", "10")
        coVerify(exactly = 2) { storage.getVirtualKeys(id, "astral") }
    }

    private fun requestOnServerThread(params: String): String? {
        val answer = serverThread.submit<String?> { expansion.onRequest(player, params) }
        return try {
            answer.get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (blocked: TimeoutException) {
            fail("%slate_$params% blocked the server thread for $CALL_TIMEOUT_SECONDS seconds", blocked)
        }
    }

    private fun awaitAnswer(params: String, expected: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CALL_TIMEOUT_SECONDS)
        var answer = requestOnServerThread(params)
        while (answer != expected && System.nanoTime() < deadline) {
            Thread.sleep(10)
            answer = requestOnServerThread(params)
        }
        assertEquals(expected, answer)
    }

    private fun testCrate(id: String): CrateDefinition =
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
        )

    private companion object {
        const val SERVER_THREAD = "Server thread"
        const val CALL_TIMEOUT_SECONDS = 5L
    }
}
