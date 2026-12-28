package so.alaz.slate.admin

import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.SlatePlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.ConfigManager
import so.alaz.slate.config.ConfigReloadResult
import so.alaz.slate.config.ValidationError
import so.alaz.slate.config.ValidationResult
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.ReloadSummary
import so.alaz.slate.scheduler.GlobalDispatcher
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.ThreadTag

class AdminActionsReloadTest {
    @AfterEach
    fun teardown() {
        unmockkObject(SlateAPI)
    }

    @Test
    fun `a reload clears the placeholder cache`() {
        val plugin = mockk<SlatePlugin>(relaxed = true)
        val crateManager = mockk<CrateManager> {
            every { reload() } returns ReloadSummary(0, 0, 0, 0, 0, 0, 0, emptyMap(), emptyMap())
        }
        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.configManager() } returns null
        every { SlateAPI.crateManager() } returns crateManager
        every { SlateAPI.messages() } returns null
        every { SlateAPI.displayService() } returns null

        assertTrue(AdminActions.reload(null).success)

        verify(exactly = 1) { plugin.clearPlaceholderCache() }
    }

    @Test
    fun `a reload detects the item plugins and WorldGuard on the global region thread`() = runTest {
        val plugin = mockk<SlatePlugin>(relaxed = true)
        val crateManager = mockk<CrateManager> {
            every { reload() } returns ReloadSummary(0, 0, 0, 0, 0, 0, 0, emptyMap(), emptyMap())
        }
        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.configManager() } returns null
        every { SlateAPI.crateManager() } returns crateManager
        every { SlateAPI.messages() } returns null
        every { SlateAPI.displayService() } returns null
        val dispatcher = FakeDispatcher()
        dispatcher.hold()

        val reload = async { AdminActions.reloadOnGlobalThread(GlobalDispatcher(dispatcher), Dispatchers.Unconfined) }
        testScheduler.runCurrent()

        assertEquals(listOf(ThreadTag.GLOBAL), dispatcher.tags())
        verify(exactly = 0) { plugin.detectCustomItems() }
        verify(exactly = 0) { plugin.detectRegions() }
        verify(exactly = 0) { crateManager.reload() }

        dispatcher.runHeld()

        assertTrue(reload.await().success)
        verifyOrder {
            plugin.detectCustomItems()
            plugin.detectRegions()
            crateManager.reload()
        }
    }

    @Test
    fun `the backups and the config reload run on io before the global region thread and the outcome is returned`() = runTest {
        val plugin = mockk<SlatePlugin>(relaxed = true)
        val crateManager = mockk<CrateManager> {
            every { reload() } returns ReloadSummary(0, 0, 0, 0, 0, 0, 0, emptyMap(), emptyMap())
        }
        val configManager = mockk<ConfigManager>()
        val failure = "The reload failed, so the settings in effect stay active and no value read by this reload is " +
            "used: config.yml has an error: max-bulk-open-amount must be >= 1"
        val error = ValidationError("config.yml", "max-bulk-open-amount", "max-bulk-open-amount must be >= 1")
        every { configManager.reload() } returns ConfigReloadResult(
            ValidationResult(listOf(error), emptyList()),
            failure,
            listOf("database.type"),
        )
        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.configManager() } returns configManager
        every { SlateAPI.crateManager() } returns crateManager
        every { SlateAPI.messages() } returns null
        every { SlateAPI.displayService() } returns null
        val global = FakeDispatcher()
        global.hold()

        val reload = async { AdminActions.reloadOnGlobalThread(GlobalDispatcher(global), StandardTestDispatcher(testScheduler)) }
        testScheduler.runCurrent()

        coVerifyOrder {
            plugin.backUpBeforeReload()
            configManager.reload()
        }
        verify(exactly = 0) { crateManager.reload() }
        assertEquals(listOf(ThreadTag.GLOBAL), global.tags())
        global.runHeld()

        val result = reload.await()
        assertFalse(result.configValid)
        assertEquals(failure, result.configFailure)
        assertEquals(listOf("database.type"), result.restartPending)
        verifyOrder {
            configManager.reload()
            crateManager.reload()
        }
    }
}
