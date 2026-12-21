package so.alaz.slate.item

import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.CustomItemPlugin
import so.alaz.taffy.platform.ErrorReports

class ItemPluginLoadsTest {
    private val steps = CopyOnWriteArrayList<String>()
    private val handedOn = CopyOnWriteArrayList<Runnable>()

    @AfterEach
    fun resetLog() {
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports().apply { clear() })
    }

    @Test
    fun `the callback only hands the work to the global thread`() {
        val loads = loads(recheck = { plugin -> steps += "recheck ${plugin.key()}"; setOf("alpha") })

        loads.itemsLoaded(CustomItemPlugin.NEXO)

        assertEquals(emptyList<String>(), steps.toList())
        assertEquals(1, handedOn.size)

        handedOn.single().run()

        assertEquals(listOf("recheck nexo", "redraw [alpha]", "deliver"), steps.toList())
    }

    @Test
    fun `no crate is redrawn when no crate uses the plugin, and the queued gives are still delivered`() {
        loads(recheck = { emptySet() }).refresh(CustomItemPlugin.CRAFTENGINE)

        assertEquals(listOf("deliver"), steps.toList())
    }

    @Test
    fun `a recheck that throws is reported and the queued gives are still delivered`() {
        val reported = CopyOnWriteArrayList<String>()
        LogUtil.init(
            Logger.getAnonymousLogger().apply { useParentHandlers = false },
            ErrorReports().apply { install { source, _ -> reported += source } },
        )

        loads(recheck = { throw IllegalStateException("broken crate") }).refresh(CustomItemPlugin.NEXO)

        assertEquals(listOf("deliver"), steps.toList())
        assertEquals(listOf("items.loaded"), reported.toList())
    }

    private fun loads(recheck: (CustomItemPlugin) -> Set<String>) = ItemPluginLoads(
        runGlobal = { task -> handedOn += task; true },
        recheck = recheck,
        redraw = { crateIds -> steps += "redraw ${crateIds.sorted()}" },
        deliverQueued = { steps += "deliver" },
    )
}
