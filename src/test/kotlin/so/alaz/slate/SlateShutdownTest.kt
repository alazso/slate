package so.alaz.slate

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlinx.coroutines.Job
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import so.alaz.slate.display.DisplayService
import so.alaz.slate.gui.GuiService
import so.alaz.slate.key.KeyGives
import so.alaz.slate.opening.OpeningPipeline
import so.alaz.slate.player.ClaimService
import so.alaz.slate.storage.StorageService
import so.alaz.taffy.gui.Prompts
import so.alaz.taffy.metrics.Metrics
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.Scheduler

class SlateShutdownTest {
    private val steps = CopyOnWriteArrayList<String>()
    private val reported = CopyOnWriteArrayList<Pair<String, Throwable>>()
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
    private val errors = ErrorReports().apply {
        install({ source, error -> reported += source to error }, { source, error -> reported += source to error })
    }

    private val prompts = mockk<Prompts> { every { shutdown() } answers { steps += "prompts" } }
    private val guiService = mockk<GuiService> { every { closeAll() } answers { steps += "menus" } }
    private val displayService = mockk<DisplayService> {
        every { removeAllOwnedDisplaysImmediate() } answers { steps += "displays" }
    }
    private val scheduler = mockk<Scheduler> { every { close() } answers { steps += "scheduler" } }
    private val openingPipeline = mockk<OpeningPipeline> {
        every { close(any()) } answers {
            steps += "openings"
            0
        }
    }
    private val claimService = mockk<ClaimService> {
        every { close(any()) } answers {
            steps += "claims"
            0
        }
    }
    private val keyGives = mockk<KeyGives> {
        every { close(any()) } answers {
            steps += "key deliveries"
            0
        }
    }
    private val storageService = mockk<StorageService> { coEvery { shutdown() } answers { steps += "storage" } }
    private val scope = Job().apply { invokeOnCompletion { steps += "scope" } }
    private val metrics = mockk<Metrics> { every { shutdown() } answers { steps += "metrics" } }

    @Test
    fun `runs the steps in the order Taffy documents`() {
        shutDown()

        assertEquals(
            listOf("placeholders", "placeholder cache", "prompts", "menus", "displays", "scheduler", "openings", "claims", "key deliveries", "custom items", "storage", "scope", "metrics"),
            steps.toList(),
        )
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
        assertEquals(emptyList<LogRecord>(), warnings.toList())
    }

    @Test
    fun `a step that throws is logged and reported and the next step still runs`() {
        val failure = IllegalStateException("menus failed")
        every { guiService.closeAll() } throws failure

        shutDown()

        assertEquals(
            listOf("placeholders", "placeholder cache", "prompts", "displays", "scheduler", "openings", "claims", "key deliveries", "custom items", "storage", "scope", "metrics"),
            steps.toList(),
        )
        assertEquals(listOf("shutdown" to failure), reported.toList())
        val warning = warnings.single()
        assertEquals("Failed to close the open menus during shutdown", warning.message)
        assertSame(failure, warning.thrown)
    }

    @Test
    fun `metrics shut down last, after storage closes, also when closing storage throws`() {
        val failure = IllegalStateException("storage failed")
        coEvery { storageService.shutdown() } throws failure

        shutDown()

        assertEquals(listOf("custom items", "scope", "metrics"), steps.takeLast(3))
        assertEquals(listOf("shutdown" to failure), reported.toList())
    }

    @Test
    fun `skips the parts that were never built`() {
        shutDownSlate(
            logger = logger,
            errors = errors,
            unregisterPlaceholders = { steps += "placeholders" },
            clearPlaceholders = { steps += "placeholder cache" },
            prompts = null,
            guiService = null,
            displayService = null,
            scheduler = null,
            openingPipeline = null,
            claimService = null,
            keyGives = null,
            closeCustomItems = { steps += "custom items" },
            storageService = null,
            scope = scope,
            metrics = null,
            settleWait = Duration.ZERO,
        )

        assertEquals(listOf("placeholders", "placeholder cache", "custom items", "scope"), steps.toList())
    }

    private fun shutDown() = shutDownSlate(
        logger = logger,
        errors = errors,
        unregisterPlaceholders = { steps += "placeholders" },
        clearPlaceholders = { steps += "placeholder cache" },
        prompts = prompts,
        guiService = guiService,
        displayService = displayService,
        scheduler = scheduler,
        openingPipeline = openingPipeline,
        claimService = claimService,
        keyGives = keyGives,
        closeCustomItems = { steps += "custom items" },
        storageService = storageService,
        scope = scope,
        metrics = metrics,
        settleWait = Duration.ZERO,
    )
}
