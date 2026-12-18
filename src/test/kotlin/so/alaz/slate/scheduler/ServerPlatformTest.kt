package so.alaz.slate.scheduler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import so.alaz.taffy.platform.Scheduler

class ServerPlatformTest {
    @Test
    fun `folia mode names folia`() {
        assertEquals(ServerPlatform.FOLIA, ServerPlatform.of(Scheduler.Mode.FOLIA, purpur = true))
    }

    @Test
    fun `paper mode names purpur when purpur is present`() {
        assertEquals(ServerPlatform.PURPUR, ServerPlatform.of(Scheduler.Mode.PAPER, purpur = true))
    }

    @Test
    fun `paper mode names paper without purpur`() {
        assertEquals(ServerPlatform.PAPER, ServerPlatform.of(Scheduler.Mode.PAPER, purpur = false))
    }

    @Test
    fun `purpur is looked up from its own class`() {
        assertEquals(ServerPlatform.PAPER, ServerPlatform.of(Scheduler.Mode.PAPER))
    }
}
