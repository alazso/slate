package so.alaz.slate.diagnostics

import com.mojang.brigadier.CommandDispatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.plugin.configuration.PluginMeta
import io.papermc.paper.threadedregions.scheduler.AsyncScheduler
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import java.nio.file.Files
import java.nio.file.Path
import java.util.function.Consumer
import java.util.logging.Logger
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import org.bukkit.Server
import org.bukkit.command.CommandSender
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.SlatePlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.SlateCommands
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.config.ConfigManager
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.integration.IntegrationStatuses
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.metrics.StartedMetrics
import so.alaz.slate.storage.TaffyStorage
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.HookState
import so.alaz.taffy.hooks.HookStatus
import so.alaz.taffy.platform.DiagnosticFile
import so.alaz.taffy.platform.DiagnosticReport.Line
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.RecentLog
import so.alaz.taffy.platform.Scheduler

class SupportFileTest {
    @TempDir
    lateinit var temp: Path

    private lateinit var dataFolder: Path
    private val logger: Logger = Logger.getAnonymousLogger().apply { useParentHandlers = false }
    private val server = mockk<Server>()
    private val plugin = mockk<SlatePlugin>()
    private val messages = mockk<SlateMessages>(relaxed = true)
    private var enabled = true
    private lateinit var recentLog: RecentLog

    @BeforeEach
    fun setUp() {
        dataFolder = temp.resolve("plugins").resolve("Slate").createDirectories()
        val meta = mockk<PluginMeta>()
        every { meta.version } returns "0.8.0"
        every { plugin.name } returns "Slate"
        every { plugin.pluginMeta } returns meta
        every { plugin.server } returns server
        every { plugin.logger } returns logger
        every { plugin.dataFolder } returns dataFolder.toFile()
        every { plugin.isEnabled } answers { enabled }
        every { server.name } returns "Paper"
        every { server.minecraftVersion } returns "1.21.4"
        every { server.version } returns "1.21.4-232-e8d8d2b (MC: 1.21.4)"
        val asyncScheduler = mockk<AsyncScheduler>()
        val task = mockk<ScheduledTask>()
        every { server.asyncScheduler } returns asyncScheduler
        every { asyncScheduler.runNow(plugin, any()) } answers {
            val queued = secondArg<Consumer<ScheduledTask>>()
            Thread.ofPlatform().start { queued.accept(task) }
            task
        }
        recentLog = RecentLog.attach(plugin)
        LogUtil.init(logger, ErrorReports())
        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.messages() } returns messages
        every { SlateAPI.scheduler() } returns null
        every { SlateAPI.configManager() } returns null
    }

    @AfterEach
    fun tearDown() {
        recentLog.close()
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports().apply { clear() })
        unmockkAll()
    }

    @Test
    fun `debug dump needs the debug dump permission`() {
        val dump = so.alaz.slate.command.sub.DebugCommand.node().getChild("dump")

        assertNotNull(dump)
        assertTrue(dump.requirement.test(sourceWith(SlatePermissions.ADMIN_DEBUG_DUMP)))
        assertFalse(dump.requirement.test(sourceWith()))
    }

    @Test
    fun `a file from a test server holds every section, a forced error's stack trace and no secret`() {
        writeServerFiles()
        stubRunningSlate(plugins = 70)
        failToConnect()

        val file = runDump()
        val text = file.readText()
        val lines = text.lines()

        assertEquals("Diagnostics of Slate 0.8.0", lines.first().substringBefore(" at "))
        val titles = lines.filter { it.isNotEmpty() && !it.startsWith(" ") }.drop(1)
        assertEquals(
            listOf(
                "Server",
                SupportFile.PLATFORM,
                SupportFile.PLUGINS,
                SupportFile.STORAGE,
                SupportFile.SETTINGS,
                SupportFile.INTEGRATIONS,
                SupportFile.METRICS,
                SupportFile.CRATES,
                "Config config.yml",
                "Config crates/rare.yml",
                "Config crates/vip.yml",
                "Config locales/en.yml",
                "Recent log",
            ),
            titles,
        )
        assertTrue("  Plugin: Slate 0.8.0" in lines, text)
        assertTrue("  Server: Paper 1.21.4" in lines, text)
        assertTrue(lines.any { it.startsWith("  Java: ") }, text)
        assertTrue("  Scheduler: Paper" in lines, text)
        assertTrue("  Platform: Paper" in lines, text)
        assertTrue("  Server build: 1.21.4-232-e8d8d2b (MC: 1.21.4)" in lines, text)
        assertTrue("  Addon00: 1.0.0" in lines, text)
        assertTrue("  Addon01: 1.0.1 (disabled)" in lines, text)
        assertTrue("  6 more lines not shown" in lines, text)
        assertFalse(lines.any { it.startsWith("  Addon64") }, text)
        assertTrue("  Database: MySQL" in lines, text)
        assertTrue("  Waiting for a restart: database.host, database.type" in lines, text)
        assertTrue("  WorldGuard on" in lines, text)
        assertTrue("  metrics.enabled: true" in lines, text)
        assertTrue("  Loaded: 2" in lines, text)
        assertTrue("    type: mysql" in lines, text)
        assertTrue(lines.any { it.contains("vip_message: <gold>Welcome") }, text)

        val error = lines.indexOfFirst { it.contains("SEVERE Cannot open the VIP crate") }
        assertTrue(error > lines.indexOf("Recent log"), text)
        assertEquals("    java.lang.IllegalStateException: the database refused the connection", lines[error + 1])
        assertTrue(lines[error + 2].startsWith("    at so.alaz.slate.diagnostics.SupportFileTest.connect("), text)

        for (secret in SECRETS) {
            assertFalse(text.contains(secret), "The support file holds '$secret':\n$text")
        }
        assertEquals(listOf(file), dataFolder.resolve(DiagnosticFile.FOLDER).listDirectoryEntries())
    }

    @Test
    fun `debug dump replies with the file path inside the data folder`() {
        writeServerFiles()
        stubRunningSlate(plugins = 1)

        val file = runDump()

        val shown = dataFolder.resolve(DiagnosticFile.FOLDER).resolve(file.fileName).toString()
        verify { messages.send(any(), MessageKeys.DEBUG_DUMP_WRITING, emptyMap()) }
        verify { messages.send(any(), MessageKeys.DEBUG_DUMP_WRITTEN, mapOf("path" to shown)) }
    }

    @Test
    fun `a section that cannot be read keeps the rest of the file`() {
        stubRunningSlate(plugins = 1)
        every { plugin.storageService } throws UninitializedPropertyAccessException("storageService")
        every { SlateAPI.crateManager() } returns null

        val lines = runDump().readText().lines()

        val storage = lines.indexOf(SupportFile.STORAGE)
        assertEquals("  could not be read: kotlin.UninitializedPropertyAccessException", lines[storage + 1])
        val crates = lines.indexOf(SupportFile.CRATES)
        assertEquals("  could not be read: java.lang.IllegalStateException", lines[crates + 1])
        assertTrue("Recent log" in lines)
    }

    @Test
    fun `the settings section says none when no key waits for a restart`() {
        stubRunningSlate(plugins = 1, restartPending = emptyList())

        val lines = runDump().readText().lines()

        val settings = lines.indexOf(SupportFile.SETTINGS)
        assertEquals("  Waiting for a restart: none", lines[settings + 1])
    }

    @Test
    fun `debug dump says so when the file cannot be written`() {
        stubRunningSlate(plugins = 1)
        enabled = false

        execute()

        verify(timeout = 10_000) { messages.send(any(), MessageKeys.DEBUG_DUMP_FAILED, emptyMap()) }
        assertFalse(Files.exists(dataFolder.resolve(DiagnosticFile.FOLDER)))
    }

    @Test
    fun `debug dump before Slate has enabled says so`() {
        every { SlateAPI.plugin() } returns null

        assertEquals(0, execute())

        verify { messages.send(any(), MessageKeys.COMMON_NOT_INITIALIZED, emptyMap()) }
        verify(exactly = 0) { messages.send(any(), MessageKeys.DEBUG_DUMP_WRITING, any()) }
    }

    @Test
    fun `the files are config yml, the crate files and the locale files, each folder sorted`() {
        writeServerFiles()
        dataFolder.resolve("crates/events").createDirectories().resolve("winter.yml").writeText("id: winter\n")
        dataFolder.resolve("crates/notes.txt").writeText("not a crate\n")
        dataFolder.resolve("crates/.draft.yml").writeText("id: draft\n")
        dataFolder.resolve("crates/.old").createDirectories().resolve("gold.yml").writeText("id: gold\n")
        dataFolder.resolve("locales/.en.yml").writeText("messages: {}\n")

        val flat = SupportFile.files(dataFolder, recursiveCrates = false).map { dataFolder.relativize(it).toString() }
        val recursive = SupportFile.files(dataFolder, recursiveCrates = true).map { dataFolder.relativize(it).toString() }

        val sep = dataFolder.fileSystem.separator
        assertEquals(listOf("config.yml", "crates${sep}rare.yml", "crates${sep}vip.yml", "locales${sep}en.yml"), flat)
        assertEquals(
            listOf(
                "config.yml",
                "crates${sep}events${sep}winter.yml",
                "crates${sep}rare.yml",
                "crates${sep}vip.yml",
                "locales${sep}en.yml",
            ),
            recursive,
        )
    }

    private fun writeServerFiles() {
        dataFolder.resolve("config.yml").writeText(
            """
            |config-version: 3
            |database:
            |  type: mysql
            |  host: $DB_HOST
            |  port: 3306
            |  name: survival
            |  user: slate
            |  # The password of that user, "" for none.
            |  password: "$DB_PASSWORD"
            |  ssl-mode: prefer
            |metrics:
            |  enabled: true
            |
            """.trimMargin(),
        )
        val crates = dataFolder.resolve("crates").createDirectories()
        crates.resolve("vip.yml").writeText(
            """
            |id: vip
            |rewards:
            |  diamonds:
            |    commands:
            |      - "webhook send https://discord.com/api/webhooks/123456789012345678/$WEBHOOK_TOKEN"
            |    discord:
            |      bot-token: $BOT_TOKEN
            |
            """.trimMargin(),
        )
        crates.resolve("rare.yml").writeText("id: rare\n")
        dataFolder.resolve(SlateMessages.FOLDER).createDirectories().resolve("en.yml").writeText(
            """
            |messages:
            |  chat:
            |    vip_message: <gold>Welcome to the VIP crate</gold>
            |
            """.trimMargin(),
        )
    }

    private fun stubRunningSlate(
        plugins: Int,
        restartPending: List<String> = listOf("database.host", "database.type"),
    ) {
        val pluginManager = mockk<PluginManager>()
        every { server.pluginManager } returns pluginManager
        every { pluginManager.plugins } returns Array(plugins) { index ->
            val meta = mockk<PluginMeta>()
            every { meta.version } returns "1.0.$index"
            mockk<Plugin> {
                every { name } returns "Addon%02d".format(index)
                every { pluginMeta } returns meta
                every { isEnabled } returns (index != 1)
            }
        }
        val storage = mockk<TaffyStorage>()
        every { storage.diagnostics() } returns listOf(Line("Database", "MySQL"), Line("State", "open"))
        every { plugin.storageService } returns storage
        every { plugin.integrations } returns IntegrationStatuses(
            economy = { HookStatus("Vault", HookState.FAILED, "1.7.3", "java.sql.SQLException: password=$DB_PASSWORD") },
            regions = { HookStatus("WorldGuard", HookState.ON, "7.0.14", null) },
            placeholders = { null },
            customItems = { emptyList() },
        )
        val metrics = mockk<StartedMetrics>()
        every { metrics.diagnostics() } returns listOf(Line("metrics.enabled", "true"))
        every { plugin.metrics } returns metrics
        every { plugin.recentLog } returns recentLog
        every { plugin.scheduler } returns Scheduler(plugin, ErrorReports())
        val crateManager = mockk<CrateManager>()
        every { crateManager.all() } returns listOf(mockk(), mockk())
        every { SlateAPI.crateManager() } returns crateManager
        val configManager = mockk<ConfigManager>()
        every { configManager.restartPending() } returns restartPending
        every { configManager.current } returns PluginConfig()
        every { SlateAPI.configManager() } returns configManager
    }

    /** Logs an error with a stack trace, and a line that quotes the connection URL with its password. */
    private fun failToConnect() {
        LogUtil.info("Connecting to jdbc:mysql://slate:$DB_PASSWORD@$DB_HOST:3306/survival")
        try {
            connect()
        } catch (failure: IllegalStateException) {
            LogUtil.error("test.connect", "Cannot open the VIP crate", failure)
        }
    }

    private fun connect(): Nothing = throw IllegalStateException("the database refused the connection")

    /** Runs `/slate debug dump` as the console and returns the file once the reply names it. */
    private fun runDump(): Path {
        assertEquals(1, execute())
        val placeholders = slot<Map<String, Any?>>()
        verify(timeout = 10_000) { messages.send(any(), MessageKeys.DEBUG_DUMP_WRITTEN, capture(placeholders)) }
        val folder = dataFolder.resolve(DiagnosticFile.FOLDER)
        val name = Path.of(placeholders.captured.getValue("path").toString()).fileName
        return folder.toAbsolutePath().resolve(name)
    }

    private fun execute(): Int {
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(SlateCommands.adminRoot())
        return dispatcher.execute("slate debug dump", sourceWith(SlatePermissions.ADMIN_DEBUG_DUMP))
    }

    private fun sourceWith(vararg permissions: String): CommandSourceStack {
        val sender = mockk<CommandSender>()
        every { sender.hasPermission(any<String>()) } answers { permissions.contains(firstArg<String>()) }
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        return source
    }

    private companion object {
        const val DB_PASSWORD = "Hunter2-Vault-77"
        const val DB_HOST = "db.survival-net.com"
        const val WEBHOOK_TOKEN = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789"
        const val BOT_TOKEN = "MTIzNDU2Nzg5MDEyMzQ1Njc4.GhIjKl.MnOpQrStUvWxYz"
        val SECRETS = listOf(DB_PASSWORD, DB_HOST, WEBHOOK_TOKEN, BOT_TOKEN)
    }
}
