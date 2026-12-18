package so.alaz.slate.gui.animation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TickPitchTest {
    @Test
    fun `no rise keeps every tick at the base pitch`() {
        (0 until 80).forEach { tick ->
            assertEquals(0.9f, AnimationGui.tickPitchAt(tick, 40, 70, 0.9f, 0f))
        }
    }

    @Test
    fun `pitch holds until the slowdown and peaks on the peak tick`() {
        assertEquals(1.0f, AnimationGui.tickPitchAt(0, 40, 70, 1.0f, 0.6f))
        assertEquals(1.0f, AnimationGui.tickPitchAt(40, 40, 70, 1.0f, 0.6f))
        assertEquals(1.6f, AnimationGui.tickPitchAt(70, 40, 70, 1.0f, 0.6f), 0.0001f)

        val slowdown = (40..70).map { AnimationGui.tickPitchAt(it, 40, 70, 1.0f, 0.6f) }
        assertTrue(slowdown.zipWithNext().all { (a, b) -> b > a })
    }

    @Test
    fun `a negative rise falls instead`() {
        assertEquals(0.6f, AnimationGui.tickPitchAt(70, 40, 70, 1.0f, -0.4f), 0.0001f)
    }

    @Test
    fun `pitch is clamped to the client range`() {
        assertEquals(2.0f, AnimationGui.tickPitchAt(70, 40, 70, 1.8f, 1.0f))
        assertEquals(0.5f, AnimationGui.tickPitchAt(70, 40, 70, 0.6f, -1.0f))
    }

    @Test
    fun `a peak at or before the slowdown start plays the full rise from the peak on`() {
        assertEquals(1.0f, AnimationGui.tickPitchAt(1, 2, 2, 1.0f, 0.5f))
        assertEquals(1.5f, AnimationGui.tickPitchAt(2, 2, 2, 1.0f, 0.5f))
    }

    @Test
    fun `the peak is the last rendered tick before each template's reveal tail`() {
        listOf(
            CsgoAnimation(totalTicks = 85, tickInterval = 1, spinSpeedMultiplier = 1.0, revealTailTicks = 7),
            CsgoAnimation(totalTicks = 75, tickInterval = 1, spinSpeedMultiplier = 1.15, revealTailTicks = 3),
            SlotMachineAnimation(totalTicks = 88, tickInterval = 1, spinSpeedMultiplier = 1.0, revealTailTicks = 10),
            AgencyPickAnimation(totalTicks = 60, tickInterval = 2, spinSpeedMultiplier = 1.0, revealTailTicks = 8),
        ).forEach { template ->
            val peak = AnimationGui.lastTickSoundTick(template)
            assertTrue(peak < template.revealStartTick, "${template.id}: peak $peak before reveal ${template.revealStartTick}")
            assertTrue(template.shouldRenderOnTick(peak), "${template.id}: peak $peak is rendered")
            assertTrue(
                (peak + 1 until template.revealStartTick).none(template::shouldRenderOnTick),
                "${template.id}: no rendered tick between peak $peak and reveal ${template.revealStartTick}",
            )
        }
    }

    @Test
    fun `templates report the configured reveal tail`() {
        assertEquals(78, SlotMachineAnimation(totalTicks = 88, revealTailTicks = 10).revealStartTick)
        assertEquals(78, CsgoAnimation(totalTicks = 85, revealTailTicks = 7).revealStartTick)
        assertEquals(52, AgencyPickAnimation(totalTicks = 60, revealTailTicks = 8).revealStartTick)
    }
}
