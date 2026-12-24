package so.alaz.slate.gui.animation

import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import java.time.Duration
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.crate.Prize
import so.alaz.slate.gui.GuiSession
import so.alaz.slate.opening.AnimationEnd
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.Scheduler
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger

class AnimationCompatibilityTest {
    @AfterEach
    fun tearDown() {
        clearAllMocks()
        unmockkAll()
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports().apply { clear() })
    }

    @Test
    fun `csgo locks center slot to winning prize in reveal tail`() {
        mockkObject(AnimationItemFactory)
        val (prize, decoys) = prizeSet()
        val prizeStack = mockk<ItemStack>(relaxed = true)
        val decoyStack = mockk<ItemStack>(relaxed = true)
        every { AnimationItemFactory.fromPrize(match { it.id == prize.id }) } returns prizeStack
        every { AnimationItemFactory.fromPrize(match { it.id != prize.id }) } returns decoyStack

        val animation = CsgoAnimation(totalTicks = 40, tickInterval = 1, spinSpeedMultiplier = 1.0, revealTailTicks = 5)
        val frame = animation.frame(tick = 39, prize = prize, decoys = decoys, display = PrizeDisplay.build(prize, decoys))

        assertEquals(prizeStack, frame.slotItems[13])
        assertEquals(7, frame.slotItems.size)
    }

    @Test
    fun `agency pick does not pin center immediately on short durations`() {
        mockkObject(AnimationItemFactory)
        val (prize, decoys) = prizeSet()
        val prizeStack = mockk<ItemStack>(relaxed = true)
        val decoyStack = mockk<ItemStack>(relaxed = true)
        every { AnimationItemFactory.fromPrize(match { it.id == prize.id }) } returns prizeStack
        every { AnimationItemFactory.fromPrize(match { it.id != prize.id }) } returns decoyStack

        val animation = AgencyPickAnimation(totalTicks = 4, tickInterval = 1, spinSpeedMultiplier = 1.0, revealTailTicks = 5)
        val frameAtStart = animation.frame(tick = 0, prize = prize, decoys = decoys, display = PrizeDisplay.build(prize, decoys))
        val frameAtEnd = animation.frame(tick = 4, prize = prize, decoys = decoys, display = PrizeDisplay.build(prize, decoys))

        assertNotEquals(prizeStack, frameAtStart.slotItems[13])
        assertEquals(prizeStack, frameAtEnd.slotItems[13])
    }

    @Test
    fun `slot machine locks all reels at completion`() {
        mockkObject(AnimationItemFactory)
        val (prize, decoys) = prizeSet()
        val prizeStack = mockk<ItemStack>(relaxed = true)
        val decoyStack = mockk<ItemStack>(relaxed = true)
        every { AnimationItemFactory.fromPrize(match { it.id == prize.id }) } returns prizeStack
        every { AnimationItemFactory.fromPrize(match { it.id != prize.id }) } returns decoyStack

        val animation = SlotMachineAnimation(totalTicks = 30, tickInterval = 1, spinSpeedMultiplier = 1.0, revealTailTicks = 9)
        val frame = animation.frame(tick = 30, prize = prize, decoys = decoys, display = PrizeDisplay.build(prize, decoys))

        assertEquals(prizeStack, frame.slotItems[11])
        assertEquals(prizeStack, frame.slotItems[13])
        assertEquals(prizeStack, frame.slotItems[15])
    }

    @Test
    fun `spin speed multiplier changes sampled decoy progression`() {
        mockkObject(AnimationItemFactory)
        val prize = prize("win")
        val d1 = prize("d1")
        val d2 = prize("d2")
        val d3 = prize("d3")
        val s1 = mockk<ItemStack>(relaxed = true)
        val s2 = mockk<ItemStack>(relaxed = true)
        val s3 = mockk<ItemStack>(relaxed = true)
        val sw = mockk<ItemStack>(relaxed = true)
        every { AnimationItemFactory.fromPrize(match { it.id == "d1" }) } returns s1
        every { AnimationItemFactory.fromPrize(match { it.id == "d2" }) } returns s2
        every { AnimationItemFactory.fromPrize(match { it.id == "d3" }) } returns s3
        every { AnimationItemFactory.fromPrize(match { it.id == "win" }) } returns sw

        val normal = AgencyPickAnimation(totalTicks = 40, tickInterval = 1, spinSpeedMultiplier = 1.0, revealTailTicks = 5)
        val faster = AgencyPickAnimation(totalTicks = 40, tickInterval = 1, spinSpeedMultiplier = 2.0, revealTailTicks = 5)
        val display = PrizeDisplay.build(prize, listOf(d1, d2, d3))
        val normalSlot = normal.frame(tick = 1, prize = prize, decoys = listOf(d1, d2, d3), display = display).slotItems[11]
        val fasterSlot = faster.frame(tick = 1, prize = prize, decoys = listOf(d1, d2, d3), display = display).slotItems[11]

        assertNotEquals(normalSlot, fasterSlot)
    }

    @Test
    fun `animation gui renders deterministic final frame when interval skips total`() = runTest {
        val template = RecordingTemplate(totalTicks = 10, tickInterval = 4)
        val scheduler = immediateScheduler()
        val player = mockk<Player>(relaxed = true)
        every { player.isOnline } returns true
        val inventory = mockk<Inventory>(relaxed = true)
        val session = GuiSession(
            sessionId = UUID.randomUUID(),
            playerId = UUID.randomUUID(),
            gui = mockk(relaxed = true),
            inventory = inventory,
        )
        val gui = animationGui(template)
        gui.onAfterOpen(player, session)

        assertEquals(AnimationEnd.FINISHED, gui.play(player, session, scheduler))

        assertTrue(template.ticks.contains(10))
        assertEquals(10, template.ticks.last())
    }

    @Test
    fun `animation gui force completion renders final frame`() = runTest {
        val template = RecordingTemplate(totalTicks = 10, tickInterval = 2)
        val scheduler = immediateScheduler()
        val player = mockk<Player>(relaxed = true)
        every { player.isOnline } returns true
        val inventory = mockk<Inventory>(relaxed = true)
        val sessionId = UUID.randomUUID()
        val session = GuiSession(
            sessionId = sessionId,
            playerId = UUID.randomUUID(),
            gui = mockk(relaxed = true),
            inventory = inventory,
        )
        val gui = animationGui(template)
        gui.onAfterOpen(player, session)
        gui.requestImmediateCompletion(sessionId)

        gui.play(player, session, scheduler)

        assertEquals(listOf(10), template.ticks)
    }

    @Test
    fun `animation runs every tick on the player's thread`() = runTest {
        val scheduler = immediateScheduler()
        val player = mockk<Player>(relaxed = true)
        every { player.isOnline } returns true
        val gui = animationGui(RecordingTemplate(totalTicks = 4, tickInterval = 1))

        gui.play(player, animationSession(), scheduler)

        io.mockk.verify(exactly = 1) {
            scheduler.repeatingEntity(player, any(), any(), Duration.ofMillis(50), Duration.ofMillis(50))
        }
    }

    @Test
    fun `animation completes when the scheduler refuses it`() = runTest {
        val scheduler = mockk<Scheduler>()
        every { scheduler.repeatingEntity(any(), any(), any(), any(), any()) } answers {
            thirdArg<Runnable>().run()
            null
        }
        val template = RecordingTemplate(totalTicks = 10, tickInterval = 1)
        val session = animationSession()
        val gui = animationGui(template)
        gui.onAfterOpen(mockk(relaxed = true), session)

        assertEquals(AnimationEnd.FINISHED, gui.play(mockk(relaxed = true), session, scheduler))

        assertTrue(gui.isComplete(session.sessionId))
        assertEquals(emptyList<Int>(), template.ticks)
    }

    @Test
    fun `animation completes when the player retires`() = runTest {
        val scheduler = mockk<Scheduler>()
        every { scheduler.repeatingEntity(any(), any(), any(), any(), any()) } answers {
            thirdArg<Runnable>().run()
            mockk<ScheduledTask>(relaxed = true)
        }
        val session = animationSession()
        val gui = animationGui(RecordingTemplate(totalTicks = 10, tickInterval = 1))
        gui.onAfterOpen(mockk(relaxed = true), session)

        assertEquals(AnimationEnd.PLAYER_LEFT, gui.play(mockk(relaxed = true), session, scheduler))

        assertTrue(gui.isComplete(session.sessionId))
    }

    @Test
    fun `a player who retires while the animation repeats ends it as left`() = runTest {
        var retired: Runnable? = null
        val scheduler = mockk<Scheduler>()
        every { scheduler.repeatingEntity(any(), any(), any(), any(), any()) } answers {
            retired = thirdArg()
            mockk<ScheduledTask>(relaxed = true)
        }
        val session = animationSession()
        val gui = animationGui(RecordingTemplate(totalTicks = 10, tickInterval = 1))
        gui.onAfterOpen(mockk(relaxed = true), session)

        val playing = async { gui.play(mockk(relaxed = true), session, scheduler) }
        testScheduler.runCurrent()
        assertFalse(playing.isCompleted)
        retired!!.run()

        assertEquals(AnimationEnd.PLAYER_LEFT, playing.await())
        assertTrue(gui.isComplete(session.sessionId))
    }

    @Test
    fun `a player gone offline at a step ends the animation as left without rendering`() = runTest {
        val template = RecordingTemplate(totalTicks = 10, tickInterval = 1)
        val player = mockk<Player>(relaxed = true)
        every { player.isOnline } returns false
        val gui = animationGui(template)

        assertEquals(AnimationEnd.PLAYER_LEFT, gui.play(player, animationSession(), immediateScheduler()))

        assertEquals(emptyList<Int>(), template.ticks)
    }

    @Test
    fun `a player who leaves stops the running animation and play returns left`() = runTest {
        val handle = mockk<ScheduledTask>()
        every { handle.isCancelled } returns false
        every { handle.cancel() } returns ScheduledTask.CancelledState.CANCELLED_BY_CALLER
        val scheduler = mockk<Scheduler>()
        every { scheduler.repeatingEntity(any(), any(), any(), any(), any()) } returns handle
        val template = RecordingTemplate(totalTicks = 10, tickInterval = 1)
        val session = animationSession()
        val gui = animationGui(template)
        gui.onAfterOpen(mockk(relaxed = true), session)

        val playing = async { gui.play(mockk(relaxed = true), session, scheduler) }
        testScheduler.runCurrent()
        gui.playerLeft(session.sessionId)

        assertEquals(AnimationEnd.PLAYER_LEFT, playing.await())
        io.mockk.verify(exactly = 1) { handle.cancel() }
        assertEquals(emptyList<Int>(), template.ticks)
    }

    @Test
    fun `aborting a running animation stops its task and lets play return`() = runTest {
        val handle = mockk<ScheduledTask>()
        every { handle.isCancelled } returns false
        every { handle.cancel() } returns ScheduledTask.CancelledState.CANCELLED_BY_CALLER
        val scheduler = mockk<Scheduler>()
        every { scheduler.repeatingEntity(any(), any(), any(), any(), any()) } returns handle
        val template = RecordingTemplate(totalTicks = 10, tickInterval = 1)
        val session = animationSession()
        val gui = animationGui(template)
        gui.onAfterOpen(mockk(relaxed = true), session)

        val playing = async { gui.play(mockk(relaxed = true), session, scheduler) }
        testScheduler.runCurrent()
        assertFalse(playing.isCompleted)

        gui.abort(session.sessionId)
        assertEquals(AnimationEnd.FINISHED, playing.await())

        io.mockk.verify(exactly = 1) { handle.cancel() }
        assertTrue(gui.isComplete(session.sessionId))
        assertEquals(emptyList<Int>(), template.ticks)
    }

    @Test
    fun `a template that throws at every step ends the animation at its first error and reports it once`() = runTest {
        val reported = CopyOnWriteArrayList<String>()
        val reports = ErrorReports().apply { install { source, _ -> reported += source } }
        LogUtil.init(Logger.getAnonymousLogger().apply { useParentHandlers = false }, reports)
        val template = ThrowingTemplate(totalTicks = 10)
        val player = mockk<Player>(relaxed = true)
        every { player.isOnline } returns true
        val session = animationSession()
        val gui = animationGui(template)
        gui.onAfterOpen(player, session)

        assertEquals(AnimationEnd.FINISHED, gui.play(player, session, immediateScheduler()))

        assertEquals(listOf(0, 10), template.ticks)
        assertEquals(listOf(AnimationGui.TICK_ERROR_SOURCE), reported.toList())
        assertTrue(gui.isComplete(session.sessionId))
    }

    @Test
    fun `aborting a session with no running animation does nothing`() {
        val gui = animationGui(RecordingTemplate(totalTicks = 10, tickInterval = 1))

        gui.abort(UUID.randomUUID())
    }

    private fun animationGui(template: AnimationTemplate): AnimationGui = AnimationGui(
        crateId = "crate",
        template = template,
        prize = prize("win"),
        decoys = emptyList(),
        display = { mockk<ItemStack>(relaxed = true) },
    )

    private fun animationSession(): GuiSession = GuiSession(
        sessionId = UUID.randomUUID(),
        playerId = UUID.randomUUID(),
        gui = mockk(relaxed = true),
        inventory = mockk(relaxed = true),
    )

    private fun prize(id: String): Prize = Prize(
        id = id,
        name = id,
        tier = null,
        weight = 1,
        broadcast = false,
        broadcastMessage = "",
        items = emptyList(),
        commands = emptyList(),
        messages = emptyList(),
    )

    private fun prizeSet(): Pair<Prize, List<Prize>> {
        val prize = prize("win")
        return prize to listOf(prize("d1"), prize("d2"), prize("d3"))
    }

    private class RecordingTemplate(
        override val totalTicks: Int,
        override val tickInterval: Int,
    ) : AnimationTemplate {
        override val id: String = "recording"
        val ticks = mutableListOf<Int>()
        override fun shouldRenderOnTick(tick: Int): Boolean = tick % tickInterval == 0
        override fun frame(tick: Int, prize: Prize, decoys: List<Prize>, display: PrizeDisplay): AnimationFrame {
            ticks += tick
            return AnimationFrame(emptyMap())
        }
    }

    /** A template whose every frame throws after recording its tick. */
    private class ThrowingTemplate(override val totalTicks: Int) : AnimationTemplate {
        override val id: String = "throwing"
        override val tickInterval: Int = 1
        val ticks = mutableListOf<Int>()
        override fun shouldRenderOnTick(tick: Int): Boolean = true
        override fun frame(tick: Int, prize: Prize, decoys: List<Prize>, display: PrizeDisplay): AnimationFrame {
            ticks += tick
            throw IllegalStateException("frame $tick")
        }
    }

    private fun immediateScheduler(): Scheduler {
        val scheduler = mockk<Scheduler>()
        every { scheduler.repeatingEntity(any(), any(), any(), any(), any()) } answers {
            val step = secondArg<Runnable>()
            var cancelled = false
            var runs = 0
            val handle = mockk<ScheduledTask>()
            every { handle.cancel() } answers {
                cancelled = true
                ScheduledTask.CancelledState.CANCELLED_BY_CALLER
            }
            every { handle.isCancelled } answers { cancelled }
            while (runs < 256 && !cancelled) {
                step.run()
                runs++
            }
            handle
        }
        return scheduler
    }
}
