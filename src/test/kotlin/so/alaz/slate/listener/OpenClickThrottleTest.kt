package so.alaz.slate.listener

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.listener.OpenClickThrottle.Decision
import so.alaz.slate.listener.OpenClickThrottle.Decision.Refuse
import so.alaz.slate.listener.OpenClickThrottle.Decision.RefuseAndNotify

class OpenClickThrottleTest {
    private var now = 0L
    private val throttle = OpenClickThrottle(windowMillis = 500L, clock = { now })
    private val player = UUID.randomUUID()

    private fun clickAt(millis: Long, crateId: String = "demo"): Decision {
        now = millis
        return throttle.click(player, crateId)
    }

    /** Clicks at [millis], asserts the click is accepted, and returns its open id. */
    private fun acceptAt(millis: Long, crateId: String = "demo"): Long =
        assertInstanceOf(Decision.Accept::class.java, clickAt(millis, crateId)).openId

    /** Clicks at [millis], asserts the click is accepted, and ends its open as opened. */
    private fun openAt(millis: Long, crateId: String = "demo") {
        assertFalse(throttle.finishOpen(player, crateId, acceptAt(millis, crateId), opened = true))
    }

    @Test
    fun `a double click opens once and refuses the second click with a message`() {
        openAt(0)
        assertEquals(RefuseAndNotify, clickAt(120))
    }

    @Test
    fun `a held right-click opens once and gives one message for the whole hold`() {
        openAt(0)
        val decisions = (200L..2000L step 200L).map(::clickAt)

        assertEquals(RefuseAndNotify, decisions.first())
        assertTrue(decisions.drop(1).all { it == Refuse })
    }

    @Test
    fun `a click after a pause as long as the window opens again`() {
        openAt(0)
        assertEquals(RefuseAndNotify, clickAt(200))
        openAt(700)
        assertEquals(RefuseAndNotify, clickAt(800))
        openAt(1400)
    }

    @Test
    fun `players are throttled apart`() {
        val other = UUID.randomUUID()
        acceptAt(0)
        assertInstanceOf(Decision.Accept::class.java, throttle.click(other, "demo"))
    }

    @Test
    fun `crates are throttled apart`() {
        openAt(0, "demo")
        openAt(100, "other")
        assertEquals(RefuseAndNotify, clickAt(200, "demo"))
        assertEquals(RefuseAndNotify, clickAt(250, "other"))
    }

    @Test
    fun `clicks while the open runs are silent and owe one message, given when the crate opened`() {
        val openId = acceptAt(0)
        assertEquals(Refuse, clickAt(120))
        assertEquals(Refuse, clickAt(320))

        assertTrue(throttle.finishOpen(player, "demo", openId, opened = true))
        assertEquals(Refuse, clickAt(520))
    }

    @Test
    fun `a failed open takes the run's message from the clicks made while it ran`() {
        val openId = acceptAt(0)
        assertEquals(Refuse, clickAt(120))

        assertFalse(throttle.finishOpen(player, "demo", openId, opened = false))
        assertEquals(Refuse, clickAt(320))
    }

    @Test
    fun `a failed open with no click while it ran silences the later clicks of the run`() {
        val openId = acceptAt(0)
        assertFalse(throttle.finishOpen(player, "demo", openId, opened = false))
        assertEquals(Refuse, clickAt(200))

        acceptAt(800)
    }

    @Test
    fun `an open ends once, and an open of an earlier run changes nothing`() {
        val first = acceptAt(0)
        assertEquals(Refuse, clickAt(100))
        val second = acceptAt(700)
        assertNotEquals(first, second)

        assertFalse(throttle.finishOpen(player, "demo", first, opened = true))
        assertEquals(Refuse, clickAt(800))
        assertTrue(throttle.finishOpen(player, "demo", second, opened = true))
        assertFalse(throttle.finishOpen(player, "demo", second, opened = true))
        assertFalse(throttle.finishOpen(player, "demo", second, opened = false))
        assertEquals(Refuse, clickAt(900))
    }

    @Test
    fun `forget clears the runs of the player`() {
        val openId = acceptAt(0, "demo")
        acceptAt(0, "other")
        throttle.forget(player)
        acceptAt(100, "demo")
        acceptAt(100, "other")
        assertFalse(throttle.finishOpen(UUID.randomUUID(), "demo", openId, opened = true))
    }
}
