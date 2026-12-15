package so.alaz.slate.util

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.InventoryView
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiService
import so.alaz.slate.gui.GuiSession
import so.alaz.slate.gui.GuiSlot
import so.alaz.slate.gui.GuiTitle
import so.alaz.slate.gui.SlateGui
import so.alaz.slate.scheduler.GlobalDispatcher
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.Scheduler

class ErrorReportingTest {
    private val handled = CopyOnWriteArrayList<Pair<String, Throwable>>()
    private val unhandled = CopyOnWriteArrayList<Pair<String, Throwable>>()
    private val stackTraces = CopyOnWriteArrayList<Throwable>()
    private val lines = CopyOnWriteArrayList<String>()

    @Volatile
    private var now = 1_000_000L

    @BeforeEach
    fun setUp() {
        val logger = Logger.getAnonymousLogger().apply {
            useParentHandlers = false
            addHandler(object : Handler() {
                override fun publish(record: LogRecord) {
                    lines += record.message
                    record.thrown?.let(stackTraces::add)
                }

                override fun flush() = Unit

                override fun close() = Unit
            })
        }
        val reports = ErrorReports()
        reports.install({ source, error -> handled += source to error }, { source, error -> unhandled += source to error })
        LogUtil.init(logger, reports, currentTimeMillis = { now })
    }

    @AfterEach
    fun tearDown() {
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports().apply { clear() })
        unmockkAll()
    }

    @Test
    fun `a throwing click handler is reported once under gui click with one stack trace`() = runBlocking {
        val failure = IllegalStateException("click handler failed")
        val job = SupervisorJob()
        val scheduler = immediateScheduler()
        val service = GuiService(mockk(relaxed = true), scheduler, GlobalDispatcher(FakeDispatcher()), createPluginScope(job)) { PluginConfig() }
        val player = mockk<Player>(relaxed = true)
        every { player.uniqueId } returns UUID.randomUUID()
        val inventory = mockk<Inventory>(relaxed = true)
        val holder = slot<InventoryHolder>()
        mockkStatic(Bukkit::class)
        every { Bukkit.createInventory(capture(holder), any<Int>(), any<Component>()) } returns inventory
        every { inventory.holder } answers { holder.captured }
        every { inventory.size } returns 9
        service.openGui(player, ThrowingClickGui(failure))

        service.onInventoryClick(clickOn(inventory, player))
        job.children.toList().joinAll()

        assertEquals(listOf("gui.click" to failure), handled.toList())
        assertEquals(emptyList<Pair<String, Throwable>>(), unhandled.toList())
        assertEquals(listOf<Throwable>(failure), stackTraces.toList())
    }

    @Test
    fun `a throwing coroutine is reported once as unhandled under coroutine with one stack trace`() = runBlocking {
        val failure = IllegalStateException("coroutine failed")

        createPluginScope(SupervisorJob()).launch { throw failure }.join()

        assertEquals(listOf("coroutine" to failure), unhandled.toList())
        assertEquals(emptyList<Pair<String, Throwable>>(), handled.toList())
        assertEquals(listOf<Throwable>(failure), stackTraces.toList())
    }

    @Test
    fun `repeats within a minute are reported every time and logged as one count after the minute`() {
        val first = failure("first")
        val second = failure("second")
        val third = failure("third")
        val other = IllegalArgumentException("other")

        LogUtil.error("placeholder", "Placeholder failed for first", first)
        LogUtil.error("placeholder", "Placeholder failed for second", second)
        LogUtil.error("placeholder", "Placeholder failed for other", other)
        now += 59_999
        LogUtil.error("placeholder", "Placeholder failed for third", third)

        assertEquals(
            listOf("placeholder" to first, "placeholder" to second, "placeholder" to other, "placeholder" to third),
            handled.toList(),
        )
        assertEquals(listOf<Throwable>(first, other), stackTraces.toList())
        assertEquals(2, lines.size)

        now += 1
        LogUtil.info("after the minute")

        assertEquals(4, lines.size)
        assertTrue(lines[2].contains("Placeholder failed for first")) { lines[2] }
        assertTrue(lines[2].contains("repeated 2 more time(s)")) { lines[2] }
        assertTrue(lines[2].contains("'placeholder'")) { lines[2] }
        assertEquals("after the minute", lines[3])
    }

    @Test
    fun `an error after the minute is logged again with its stack trace`() {
        val first = failure("first")
        val later = failure("later")

        LogUtil.error("storage", "Storage failed", first)
        now += 60_000
        LogUtil.error("storage", "Storage failed again", later)

        assertEquals(listOf<Throwable>(first, later), stackTraces.toList())
        assertEquals(2, lines.size)
    }

    @Test
    fun `errors of one class thrown at different places are each logged with their stack trace`() {
        val first = IllegalStateException("first place")
        val second = IllegalStateException("second place")

        LogUtil.error("storage", "Storage failed in the first place", first)
        LogUtil.error("storage", "Storage failed in the second place", second)

        assertEquals(listOf<Throwable>(first, second), stackTraces.toList())
    }

    @Test
    fun `flushing logs the counted repeats before the minute ends`() {
        LogUtil.error("placeholder", "Placeholder failed", failure("first"))
        LogUtil.error("placeholder", "Placeholder failed", failure("second"))

        LogUtil.flushRepeats()

        assertEquals(2, lines.size)
        assertTrue(lines[1].contains("repeated 1 more time(s)")) { lines[1] }

        LogUtil.error("placeholder", "Placeholder failed", failure("third"))

        assertEquals(2, stackTraces.size)
    }

    @Test
    fun `errors built at one library frame and thrown from different Slate frames are each logged`() {
        val giveKeys = libraryFailure("so.alaz.slate.storage.ExposedStorage", "giveKeys")
        val removeAnchor = libraryFailure("so.alaz.slate.storage.ExposedStorage", "removeAnchor")
        val giveKeysAgain = libraryFailure("so.alaz.slate.storage.ExposedStorage", "giveKeys")

        LogUtil.error("storage", "Failed to give virtual keys", giveKeys)
        LogUtil.error("storage", "Failed to remove anchor", removeAnchor)
        LogUtil.error("storage", "Failed to give virtual keys", giveKeysAgain)

        assertEquals(listOf<Throwable>(giveKeys, removeAnchor), stackTraces.toList())
    }

    @Test
    fun `one error logged from different methods is logged by each`() {
        val failure = failure("shared")

        logFromKeyCommand(failure)
        logFromAnchorEditor(failure)

        assertEquals(listOf<Throwable>(failure, failure), stackTraces.toList())
    }

    private fun logFromKeyCommand(cause: Throwable) = LogUtil.error("storage", "Failed to give virtual keys", cause)

    private fun logFromAnchorEditor(cause: Throwable) = LogUtil.error("storage", "Failed to remove anchor", cause)

    private fun libraryFailure(slateClass: String, slateMethod: String) =
        IllegalStateException("database failure").apply {
            stackTrace = arrayOf(
                StackTraceElement("org.jetbrains.exposed.sql.statements.Statement", "executeIn", "Statement.kt", 1),
                StackTraceElement("so.alaz.slate.libs.exposed.sql.Transaction", "exec", "Transaction.kt", 1),
                StackTraceElement(slateClass, slateMethod, "ExposedStorage.kt", 1),
            )
        }

    private fun failure(message: String) = IllegalStateException(message)

    private fun immediateScheduler(): Scheduler {
        val scheduler = mockk<Scheduler>()
        every { scheduler.global(any()) } answers {
            firstArg<Runnable>().run()
            true
        }
        return scheduler
    }

    private fun clickOn(inventory: Inventory, player: Player): InventoryClickEvent {
        val view = mockk<InventoryView> {
            every { topInventory } returns inventory
        }
        return mockk(relaxed = true) {
            every { this@mockk.view } returns view
            every { whoClicked } returns player
            every { rawSlot } returns 0
            every { click } returns ClickType.LEFT
        }
    }

    private class ThrowingClickGui(private val failure: Throwable) : SlateGui(title = GuiTitle.template("Test"), rows = 1) {
        override suspend fun onClick(context: GuiClickContext, session: GuiSession, slot: GuiSlot?) {
            throw failure
        }
    }
}
