package so.alaz.slate.gui.editor

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.nio.file.Path
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.function.Function
import java.util.logging.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.SlatePlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.message.SlateMessages
import so.alaz.taffy.gui.MenuTesting
import so.alaz.taffy.gui.Menus
import so.alaz.taffy.gui.Prompts
import so.alaz.taffy.platform.EntityThread
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.Text

/**
 * Asks through [EditorPromptSupport] with the chat prompts of [MenuTesting], over the bundled `en.yml`, and answers,
 * refuses, cancels and lets the asks time out as a player in chat does.
 */
class EditorPromptSupportTest {
    @TempDir
    lateinit var dataFolder: Path

    private val logger = Logger.getAnonymousLogger()
    private val plain = PlainTextComponentSerializer.plainText()
    private val sent = CopyOnWriteArrayList<Component>()
    private val timers = CopyOnWriteArrayList<Runnable>()
    private val playerId = UUID.randomUUID()
    private val player = mockk<Player>(relaxed = true) {
        every { uniqueId } returns playerId
        every { name } returns "Steve"
        every { locale() } returns Locale.ENGLISH
        every { isOnline } returns true
        every { isDead } returns false
        every { sendMessage(any<Component>()) } answers { sent += firstArg<Component>() }
    }
    private val plugin = mockk<Plugin>(relaxed = true) {
        every { name } returns "Slate"
        every { logger } returns this@EditorPromptSupportTest.logger
    }
    private val entity = object : EntityThread {
        override fun <T> call(player: UUID, task: Function<Player, T>): CompletableFuture<T> =
            try {
                CompletableFuture.completedFuture(task.apply(this@EditorPromptSupportTest.player))
            } catch (failure: RuntimeException) {
                CompletableFuture.failedFuture(failure)
            }
    }

    private lateinit var messages: SlateMessages
    private lateinit var testing: MenuTesting
    private lateinit var prompts: Prompts

    @BeforeEach
    fun setUp() {
        messages = SlateMessages.load(
            dataFolder,
            { javaClass.classLoader.getResourceAsStream("locales/en.yml") },
            logger,
            Text(logger),
            { PluginConfig() },
        ) { _, task -> task() }
        val parts = Menus.Parts.of(plugin, messages.textSource(), { _, task -> task.run() }, entity, ErrorReports())
        testing = MenuTesting(parts)
        prompts = testing.prompts { task, _ -> timers += task }
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI)
        prompts.shutdown()
    }

    @Test
    fun `an answer the refusal takes is given without surrounding whitespace`() = runBlocking {
        val asked = async(Dispatchers.Unconfined) {
            EditorPromptSupport.ask(prompts, player, Component.text("Enter new crate name."), "Gold") { null }
        }

        assertEquals(
            listOf("[Slate] Enter new crate name.", "Type your answer in chat, or type cancel to cancel. [Cancel]"),
            sentText(),
        )
        assertTrue(testing.chat(player, "  Golden Crate  "))
        assertEquals("Golden Crate", asked.await())
        assertEquals(2, sent.size)
    }

    @Test
    fun `a refused answer is told with the reason and the ask waits for the next answer`() = runBlocking {
        val asked = async(Dispatchers.Unconfined) {
            EditorPromptSupport.ask(prompts, player, Component.text("Enter required key count."), "1") { text ->
                if (text.toIntOrNull() == null) Component.text("Invalid number.") else null
            }
        }
        sent.clear()

        assertTrue(testing.chat(player, "two"))

        assertFalse(asked.isCompleted)
        assertEquals(listOf("Invalid number."), sentText())
        assertTrue(testing.chat(player, "2"))
        assertEquals("2", asked.await())
    }

    @Test
    fun `the cancel word ends the ask without an answer`() = runBlocking {
        val asked = async(Dispatchers.Unconfined) {
            EditorPromptSupport.ask(prompts, player, Component.text("Enter max pulls."), "") { null }
        }
        sent.clear()

        assertTrue(testing.chat(player, "cancel"))

        assertNull(asked.await())
        assertEquals(listOf("[Slate] Input cancelled."), sentText())
        assertFalse(testing.chat(player, "5"), "A line after the ask ended is chat")
    }

    @Test
    fun `an ask that reaches its deadline ends without an answer`() = runBlocking {
        val asked = async(Dispatchers.Unconfined) {
            EditorPromptSupport.ask(prompts, player, Component.text("Enter decoy count."), "") { null }
        }
        sent.clear()

        testing.advance(Prompts.TIMEOUT)
        timers.forEach(Runnable::run)

        assertNull(asked.await())
        assertEquals(listOf("[Slate] Input timed out."), sentText())
    }

    @Test
    fun `promptValue refuses what it cannot read or check and gives the value it reads`() = runBlocking {
        val slate = mockk<SlatePlugin> { every { prompts } returns this@EditorPromptSupportTest.prompts }
        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns slate
        every { SlateAPI.messages() } returns messages
        val context = GuiClickContext(player, mockk(relaxed = true), 29, ClickType.LEFT)
        val asked = async(Dispatchers.Unconfined) {
            EditorPromptSupport.promptValue(
                context,
                "Enter <white>view range</white> (1-128).",
                "Invalid view range.",
                check = { if (it > 0f) null else "View range must be positive." },
            ) { it.toFloatOrNull() }
        }
        assertEquals("[Slate] Enter view range (1-128).", sentText().first())
        sent.clear()

        assertTrue(testing.chat(player, "far"))
        assertTrue(testing.chat(player, "-4"))
        assertTrue(testing.chat(player, "48"))

        assertEquals(48f, asked.await())
        assertEquals(listOf("Invalid view range.", "View range must be positive."), sentText())
    }

    @Test
    fun `prompt asks nothing and tells the player while Slate is not enabled`() = runBlocking {
        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns null
        every { SlateAPI.messages() } returns null
        val context = GuiClickContext(player, mockk(relaxed = true), 29, ClickType.LEFT)

        assertNull(EditorPromptSupport.prompt(context, "Enter new crate name."))

        assertFalse(testing.chat(player, "Gold"))
    }

    private fun sentText(): List<String> = sent.map(plain::serialize)
}
