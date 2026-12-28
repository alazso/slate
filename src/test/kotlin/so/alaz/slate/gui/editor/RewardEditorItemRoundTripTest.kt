package so.alaz.slate.gui.editor

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import java.util.function.Supplier
import java.util.logging.Logger
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.test.runTest
import org.bukkit.Bukkit
import org.bukkit.UnsafeValues
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.SlatePlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.crate.testCrateWriter
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiService
import so.alaz.slate.gui.GuiSounds
import so.alaz.slate.item.ItemFactory
import so.alaz.slate.item.toItemBuildRequest
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.Scheduler
import so.alaz.taffy.platform.ThreadTag

/**
 * An item the reward editor takes from the hand is saved to the crate file as a `serialized:<base64>` reference of the
 * bytes the server serialized it to, and the crate loaded from that file builds the stack those bytes decode to. The
 * server's item codec is `Bukkit.getUnsafe()`, mocked to map the bytes to stacks.
 */
class RewardEditorItemRoundTripTest {
    private val tempDir = Files.createTempDirectory("slate-reward-editor-round-trip-test")
    private val crateFile = tempDir.resolve("crates").resolve("alpha.yml")
    private val id = UUID.randomUUID()
    private val player = mockk<Player>(relaxed = true).also { every { it.uniqueId } returns id }
    private val messages = mockk<SlateMessages>(relaxed = true)
    private val guiService = mockk<GuiService>(relaxed = true)
    private val dispatcher = FakeDispatcher()
    private val scheduler = mockk<Scheduler>()
    private val unsafe = mockk<UnsafeValues>()

    @BeforeEach
    fun setUp() {
        mockkStatic(Bukkit::class)
        every { Bukkit.getPlayer(id) } returns player
        every { Bukkit.getUnsafe() } returns unsafe
        every { scheduler.dispatch<Any?>(any(), any()) } answers {
            dispatcher.dispatch(firstArg<ThreadTag>(), secondArg<Supplier<Any?>>())
        }
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI, GuiSounds)
        unmockkStatic(Bukkit::class)
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `an item taken from the hand and saved builds the stack its serialized bytes decode to`() = runTest {
        val bytes = byteArrayOf(31, -117, 8, 0, 0, 0, 0, 0, 0, 0, 42)
        val hand = mockk<ItemStack>()
        every { hand.clone() } returns hand
        every { hand.isEmpty } returns false
        every { hand.serializeAsBytes() } returns bytes
        every { player.inventory.itemInMainHand } returns hand
        val decoded = mockk<ItemStack>()
        every { decoded.amount } returns 1
        every { decoded.amount = 1 } returns Unit
        every { unsafe.deserializeItem(match { it.contentEquals(bytes) }) } answers { decoded }
        val manager = crateManager()
        val gui = RewardEditorGui(requireNotNull(manager.byId("alpha")), "gem")
        val context = GuiClickContext(player, mockk(relaxed = true), 36, ClickType.LEFT)

        gui.call("addItemFromHand", context)
        gui.call("saveDraft", context)

        verify(exactly = 0) { messages.send(player, MessageKeys.CRATE_WRITE_INVALID, any()) }
        val reference = "serialized:" + Base64.getEncoder().encodeToString(bytes)
        val written = YamlConfiguration().apply { loadFromString(Files.readString(crateFile)) }
        assertEquals("DIAMOND", written.getList("prizes.gem.items")?.first())
        assertEquals(reference, written.getMapList("prizes.gem.items")[0]["serialized"])
        val items = requireNotNull(manager.byId("alpha")).prizes.single { it.id == "gem" }.items
        assertEquals(listOf(PrizeItem(material = "DIAMOND"), PrizeItem(serialized = reference)), items)
        assertSame(decoded, ItemFactory.build(items[1].toItemBuildRequest()))
    }

    private fun crateManager(): CrateManager {
        Files.createDirectories(crateFile.parent)
        Files.writeString(
            crateFile,
            """
            config-version: 2
            name: Alpha
            required-keys: 1
            key:
              material: TRIPWIRE_HOOK
            prizes:
              gem:
                weight: 1
                items:
                  - DIAMOND
            """.trimIndent() + "\n",
        )
        val plugin = mockk<SlatePlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        manager.load()
        check(manager.byId("alpha") != null) { "The crate file of the test does not load" }

        mockkObject(SlateAPI, GuiSounds)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.scheduler() } returns scheduler
        every { SlateAPI.configManager() } returns null
        every { SlateAPI.crateManager() } returns manager
        every { SlateAPI.messages() } returns messages
        every { SlateAPI.guiService() } returns guiService
        every { SlateAPI.crateWriter() } returns testCrateWriter(manager, tempDir)
        every { GuiSounds.click(any()) } returns Unit
        every { GuiSounds.success(any()) } returns Unit
        every { GuiSounds.denied(any()) } returns Unit
        return manager
    }

    /** Calls the private suspending method [name] of the reward editor with [context]. */
    private suspend fun RewardEditorGui.call(name: String, context: GuiClickContext) {
        val method = RewardEditorGui::class.java
            .getDeclaredMethod(name, GuiClickContext::class.java, Continuation::class.java)
            .apply { isAccessible = true }
        suspendCoroutineUninterceptedOrReturn<Unit> { continuation -> method.invoke(this, context, continuation) }
    }
}
