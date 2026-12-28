package so.alaz.slate.admin

import com.mojang.brigadier.CommandDispatcher
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import io.papermc.paper.command.brigadier.CommandSourceStack
import java.nio.file.Files
import java.sql.SQLException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.RejectedExecutionException
import java.util.function.Supplier
import java.util.logging.Logger
import kotlinx.coroutines.test.runTest
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.command.CommandSender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.SlatePlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.sub.CrateProbabilityCommand
import so.alaz.slate.config.ConfigManager
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.slate.crate.anchor.CrateAnchorRemoval
import so.alaz.slate.crate.mockCrateWrites
import so.alaz.slate.display.DisplayService
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.storage.StorageService
import so.alaz.taffy.platform.Scheduler
import so.alaz.taffy.platform.ThreadTag

/**
 * Deleting and renaming a crate with anchors, against a real crates folder and crate writer, an [AnchorService] over a
 * mocked [StorageService], a mocked [DisplayService], and a server whose one loaded world is `minecraft:world`.
 */
class CrateDeleteCleanupTest {
    private val tempDir = Files.createTempDirectory("slate-crate-delete-cleanup-test")
    private val cratesDir = tempDir.resolve("crates")
    private val messages = mockk<SlateMessages>(relaxed = true)
    private val sender = mockk<CommandSender>(relaxed = true)
    private val storage = mockk<StorageService>()
    private val displays = mockk<DisplayService>(relaxed = true)
    private val worldKey = NamespacedKey.minecraft("world")
    private val world = mockk<World>().also { every { it.key } returns worldKey }
    private val loadedWorlds = setOf(worldKey.asString())
    private val unloadedWorld = mockk<World>().also { every { it.key } returns NamespacedKey.minecraft("vote") }
    private val scheduler = mockk<Scheduler>()
    private var onGlobalThread = false
    private val worldsReadOnGlobalThread = mutableListOf<Boolean>()
    private val alphaAnchors = listOf(
        CrateAnchor(crateId = "alpha", worldKey = worldKey.asString(), x = 1, y = 64, z = 1),
        CrateAnchor(crateId = "alpha", worldKey = worldKey.asString(), x = 40, y = 70, z = -8),
    )
    private val betaAnchor = CrateAnchor(crateId = "beta", worldKey = worldKey.asString(), x = 5, y = 64, z = 5)
    private val alphaVoteAnchor = CrateAnchor(crateId = "alpha", worldKey = "minecraft:vote", x = 9, y = 64, z = 9)

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI)
        unmockkStatic(Bukkit::class)
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `deleting a crate keeps its file under backups and removes its anchors and their displays`() = runTest {
        val manager = crateManager()
        val anchors = anchorService()
        val before = Files.readString(cratesDir.resolve("alpha.yml"))
        coEvery { storage.removeCrateAnchors("alpha", loadedWorlds) } returns CrateAnchorRemoval(alphaAnchors, emptyList())

        val result = CrateAdminOperations.delete("alpha")

        assertEquals(CrateAdminOperations.Result.Ok("alpha", anchorsRemoved = 2), result)
        assertEquals(listOf(true), worldsReadOnGlobalThread.toList())
        assertFalse(Files.exists(cratesDir.resolve("alpha.yml")))
        assertNull(manager.byId("alpha"))
        assertEquals(listOf(before), versions())
        alphaAnchors.forEach { assertNull(anchors.crateIdAtCached(location(it)), it.toString()) }
        assertEquals("beta", anchors.crateIdAtCached(location(betaAnchor)))
        assertNotNull(manager.byId("beta"))
        verify(exactly = 1) { displays.removeCrateDisplays("alpha", alphaAnchors) }
        coVerify(exactly = 1) { storage.removeCrateAnchors(any(), any()) }
    }

    @Test
    fun `crate delete tells how many anchors it removed with their holograms`() {
        crateManager()
        anchorService()
        coEvery { storage.removeCrateAnchors("alpha", loadedWorlds) } returns CrateAnchorRemoval(alphaAnchors, emptyList())

        assertEquals(1, execute("crate delete alpha --confirm"))

        verify { messages.send(sender, MessageKeys.CRATE_DELETED, mapOf("crate" to "alpha")) }
        verify { messages.send(sender, MessageKeys.CRATE_DELETED_ANCHORS, mapOf("count" to 2)) }
        verify(exactly = 0) { messages.send(sender, MessageKeys.CRATE_DELETED_ANCHORS_UNLOADED_WORLDS, any()) }
    }

    @Test
    fun `a delete keeps the anchors of the crate in worlds not loaded on this server and tells which worlds`() {
        crateManager()
        val anchors = anchorService(extra = listOf(alphaVoteAnchor))
        coEvery { storage.removeCrateAnchors("alpha", loadedWorlds) } returns
            CrateAnchorRemoval(alphaAnchors, listOf(alphaVoteAnchor))

        assertEquals(1, execute("crate delete alpha --confirm"))

        alphaAnchors.forEach { assertNull(anchors.crateIdAtCached(location(it)), it.toString()) }
        val voteLocation = Location(unloadedWorld, 9.0, 64.0, 9.0)
        assertEquals("alpha", anchors.crateIdAtCached(voteLocation))
        verify(exactly = 1) { displays.removeCrateDisplays("alpha", alphaAnchors) }
        verify { messages.send(sender, MessageKeys.CRATE_DELETED_ANCHORS, mapOf("count" to 2)) }
        verify {
            messages.send(
                sender,
                MessageKeys.CRATE_DELETED_ANCHORS_UNLOADED_WORLDS,
                mapOf("count" to 1, "worlds" to "minecraft:vote"),
            )
        }
    }

    @Test
    fun `a delete removes no anchors while another crate file of the same id is in the crates folder`() = runTest {
        val manager = duplicateCrateManager()
        anchorService()

        val result = CrateAdminOperations.delete("alpha")

        assertEquals(CrateAdminOperations.Result.Ok("alpha"), result)
        assertNull(manager.byId("alpha"))
        val left = Files.walk(cratesDir).use { files -> files.filter { it.fileName.toString() == "alpha.yml" }.count() }
        assertEquals(1L, left)
        coVerify(exactly = 0) { storage.removeCrateAnchors(any(), any()) }
        verify(exactly = 0) { displays.removeCrateDisplays(any(), any()) }
    }

    @Test
    fun `a delete whose loaded worlds cannot be read keeps the anchors and tells why`() = runTest {
        crateManager()
        val anchors = anchorService()
        every { scheduler.dispatch<Any?>(ThreadTag.GLOBAL, any()) } returns
            CompletableFuture.failedFuture(RejectedExecutionException("Slate is disabling"))

        val result = CrateAdminOperations.delete("alpha")

        assertTrue(result is CrateAdminOperations.Result.AnchorsKept, result.toString())
        assertFalse(Files.exists(cratesDir.resolve("alpha.yml")))
        assertEquals("alpha", anchors.crateIdAtCached(location(alphaAnchors.first())))
        coVerify(exactly = 0) { storage.removeCrateAnchors(any(), any()) }
        verify(exactly = 0) { displays.removeCrateDisplays(any(), any()) }
    }

    @Test
    fun `crate delete of a crate with no anchors sends no anchor line`() {
        crateManager()
        anchorService()
        coEvery { storage.removeCrateAnchors("alpha", loadedWorlds) } returns CrateAnchorRemoval(emptyList(), emptyList())

        assertEquals(1, execute("crate delete alpha --confirm"))

        verify { messages.send(sender, MessageKeys.CRATE_DELETED, mapOf("crate" to "alpha")) }
        verify(exactly = 0) { messages.send(sender, MessageKeys.CRATE_DELETED_ANCHORS, any()) }
        verify(exactly = 1) { displays.removeCrateDisplays("alpha", emptyList()) }
    }

    @Test
    fun `the anchors of the crate the file gave are removed when the id is typed in another letter case`() = runTest {
        crateManager()
        anchorService()
        coEvery { storage.removeCrateAnchors("alpha", loadedWorlds) } returns CrateAnchorRemoval(alphaAnchors, emptyList())

        assertEquals(CrateAdminOperations.Result.Ok("ALPHA", anchorsRemoved = 2), CrateAdminOperations.delete("ALPHA"))

        coVerify(exactly = 1) { storage.removeCrateAnchors("alpha", loadedWorlds) }
    }

    @Test
    fun `a delete prefers the crate file whose name has the letter case typed and removes only that crate's anchors`() = runTest {
        val manager = caseCrateManager()
        anchorService()
        coEvery { storage.removeCrateAnchors("Alpha", loadedWorlds) } returns CrateAnchorRemoval(emptyList(), emptyList())

        assertEquals(CrateAdminOperations.Result.Ok("Alpha"), CrateAdminOperations.delete("Alpha"))

        assertTrue(Files.exists(cratesDir.resolve("a/alpha.yml")))
        assertFalse(Files.exists(cratesDir.resolve("b/Alpha.yml")))
        assertNotNull(manager.byId("alpha"))
        assertNull(manager.byId("Alpha"))
        coVerify(exactly = 1) { storage.removeCrateAnchors("Alpha", loadedWorlds) }
        coVerify(exactly = 0) { storage.removeCrateAnchors("alpha", any()) }
    }

    @Test
    fun `a delete whose anchors cannot be removed deletes the file, keeps the anchors and tells why`() {
        val manager = crateManager()
        val anchors = anchorService()
        coEvery { storage.removeCrateAnchors("alpha", loadedWorlds) } throws SQLException("database is gone")

        assertEquals(1, execute("crate delete alpha --confirm"))

        assertFalse(Files.exists(cratesDir.resolve("alpha.yml")))
        assertNull(manager.byId("alpha"))
        assertEquals("alpha", anchors.crateIdAtCached(location(alphaAnchors.first())))
        verify(exactly = 0) { displays.removeCrateDisplays(any(), any()) }
        verify {
            messages.send(
                sender,
                MessageKeys.CRATE_DELETED_ANCHORS_KEPT,
                mapOf("crate" to "alpha", "reason" to "database is gone"),
            )
        }
        verify(exactly = 0) { messages.send(sender, MessageKeys.CRATE_DELETED, any()) }
    }

    @Test
    fun `a delete of a crate that does not exist removes no anchors`() = runTest {
        crateManager()
        anchorService()

        assertEquals(CrateAdminOperations.Result.Missing("gamma"), CrateAdminOperations.delete("gamma"))

        coVerify(exactly = 0) { storage.removeCrateAnchors(any(), any()) }
        verify(exactly = 0) { displays.removeCrateDisplays(any(), any()) }
    }

    @Test
    fun `crate rename warns that keys and anchors stay with the old id and leaves the anchors`() {
        val manager = crateManager()
        val anchors = anchorService()

        assertEquals(1, execute("crate rename alpha gamma"))

        assertNotNull(manager.byId("gamma"))
        val ids = mapOf("old" to "alpha", "new" to "gamma")
        verify { messages.send(sender, MessageKeys.CRATE_RENAMED, ids) }
        verify { messages.send(sender, MessageKeys.CRATE_RENAME_KEYS_STAY, ids) }
        coVerify(exactly = 0) { storage.removeCrateAnchors(any(), any()) }
        assertEquals("alpha", anchors.crateIdAtCached(location(alphaAnchors.first())))
    }

    private fun location(anchor: CrateAnchor) = Location(world, anchor.x.toDouble(), anchor.y.toDouble(), anchor.z.toDouble())

    private fun versions(): List<String> =
        Files.list(tempDir.resolve(CrateManager.VERSIONS_FOLDER)).use { files ->
            files.filter { Files.isRegularFile(it) }.map { Files.readString(it) }.toList()
        }

    private fun execute(command: String): Int {
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(CrateProbabilityCommand.node())
        every { sender.hasPermission(any<String>()) } returns true
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        return dispatcher.execute(command, source)
    }

    /** An [AnchorService] over [storage] whose cache holds the anchors of `alpha` and `beta`, and [extra]. */
    private fun anchorService(extra: List<CrateAnchor> = emptyList()): AnchorService {
        coEvery { storage.listCrateAnchors() } returns alphaAnchors + betaAnchor + extra
        val service = AnchorService(storage)
        kotlinx.coroutines.runBlocking { service.warmCache() }
        every { SlateAPI.anchorService() } returns service
        every { SlateAPI.displayService() } returns displays
        return service
    }

    private fun crateManager(): CrateManager {
        Files.createDirectories(cratesDir)
        Files.writeString(cratesDir.resolve("alpha.yml"), crateYaml("Alpha"))
        Files.writeString(cratesDir.resolve("beta.yml"), crateYaml("Beta"))
        return loadCrates(PluginConfig())
    }

    /** Crates loaded with `crateScanRecursive` from `a/alpha.yml` and `b/alpha.yml`, so no crate `alpha` is in effect. */
    private fun duplicateCrateManager(): CrateManager {
        listOf("a", "b").forEach { folder ->
            Files.createDirectories(cratesDir.resolve(folder))
            Files.writeString(cratesDir.resolve(folder).resolve("alpha.yml"), crateYaml("Alpha"))
        }
        val config = PluginConfig(crateScanRecursive = true)
        val manager = loadCrates(config)
        assertNull(manager.byId("alpha"))
        val configManager = mockk<ConfigManager>()
        every { configManager.current } returns config
        every { SlateAPI.configManager() } returns configManager
        return manager
    }

    /**
     * Crates loaded with `crateScanRecursive` from `a/alpha.yml` and `b/Alpha.yml`, two crates whose ids differ only in
     * letter case, with the folder of the lower case one listed first.
     */
    private fun caseCrateManager(): CrateManager {
        Files.createDirectories(cratesDir.resolve("a"))
        Files.createDirectories(cratesDir.resolve("b"))
        Files.writeString(cratesDir.resolve("a/alpha.yml"), crateYaml("Lower"))
        Files.writeString(cratesDir.resolve("b/Alpha.yml"), crateYaml("Upper"))
        val config = PluginConfig(crateScanRecursive = true)
        val manager = loadCrates(config)
        assertEquals("Lower", manager.byId("alpha")?.name)
        assertEquals("Upper", manager.byId("Alpha")?.name)
        val configManager = mockk<ConfigManager>()
        every { configManager.current } returns config
        every { SlateAPI.configManager() } returns configManager
        return manager
    }

    /**
     * Loads the crates folder with [config] and makes the mocked [SlateAPI] give the crates and a [scheduler] whose
     * global region thread runs a task at once, with `minecraft:world` the one loaded world.
     */
    private fun loadCrates(config: PluginConfig): CrateManager {
        val plugin = mockk<SlatePlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        val manager = CrateManager(plugin, ConfigValidator()) { config }
        manager.load()

        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.configManager() } returns null
        every { SlateAPI.crateManager() } returns manager
        every { SlateAPI.messages() } returns messages
        every { SlateAPI.scheduler() } returns scheduler
        every { scheduler.dispatch<Any?>(ThreadTag.GLOBAL, any()) } answers {
            onGlobalThread = true
            try {
                CompletableFuture.completedFuture(secondArg<Supplier<Any?>>().get())
            } finally {
                onGlobalThread = false
            }
        }
        mockkStatic(Bukkit::class)
        every { Bukkit.getWorlds() } answers {
            worldsReadOnGlobalThread += onGlobalThread
            listOf(world)
        }
        mockCrateWrites(manager, tempDir)
        return manager
    }

    private fun crateYaml(name: String): String = """
        config-version: 2
        name: $name
        required-keys: 1
        cooldown: 0s
        key:
          material: TRIPWIRE_HOOK
        prizes:
          p1:
            weight: 1
            items:
              - DIAMOND
    """.trimIndent() + "\n"
}
