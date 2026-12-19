package so.alaz.slate.command.sub

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.opening.FailureReason
import so.alaz.slate.opening.OpenBatchResult
import so.alaz.slate.opening.OpeningResult

class ReportAlreadyOpeningTest {
    private val player = mockk<Player>(relaxed = true)
    private val messages = mockk<SlateMessages>(relaxed = true)

    @BeforeEach
    fun setUp() {
        mockkObject(SlateAPI)
        every { SlateAPI.messages() } returns messages
        every { SlateAPI.scheduler() } returns null
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI)
    }

    private fun executed(failure: FailureReason?) = OpenBatchResult.Executed(
        crateId = "demo",
        opened = 0,
        attempted = 1,
        failure = failure?.let { OpeningResult.Failure(it) },
    )

    @Test
    fun `an open refused because one is running tells the player`() {
        CommandMessages.reportAlreadyOpening(player, executed(FailureReason.ALREADY_OPENING))

        verify(exactly = 1) { messages.send(player, MessageKeys.OPEN_FAILED_REASON, any()) }
        verify(exactly = 1) { messages.render(MessageKeys.OPEN_FAILED_REASON_ALREADY_OPENING, any()) }
    }

    @Test
    fun `other results send nothing`() {
        CommandMessages.reportAlreadyOpening(player, executed(null))
        CommandMessages.reportAlreadyOpening(player, executed(FailureReason.NO_KEY))
        CommandMessages.reportAlreadyOpening(player, OpenBatchResult.MissingCrate("demo"))

        verify(exactly = 0) { messages.send(player, any<String>(), any()) }
    }
}
