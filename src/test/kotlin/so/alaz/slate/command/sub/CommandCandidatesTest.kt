package so.alaz.slate.command.sub

import com.mojang.brigadier.suggestion.SuggestionsBuilder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.bukkit.Bukkit
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CommandCandidatesTest {
    @AfterEach
    fun tearDown() {
        unmockkStatic(Bukkit::class)
    }

    @Test
    fun `a flag suggestion replaces the last word typed and keeps the flags before it`() {
        val input = "slate key give Alex gold 1 --silent --re"
        val flagsStart = input.indexOf("--silent")

        val suggestions = CommandCandidates.suggestFlags(
            SuggestionsBuilder(input, flagsStart),
            CommandCandidates.KEY_MUTATION_FLAGS,
        ).join()

        assertEquals(listOf("--reason "), suggestions.list.map { it.text })
        assertEquals(input.indexOf("--re", flagsStart + 1), suggestions.range.start)
        assertEquals("slate key give Alex gold 1 --silent --reason ", suggestions.list.single().apply(input))
    }

    @Test
    fun `an empty flags argument suggests every flag`() {
        val input = "slate key clear Alex "

        val suggestions = CommandCandidates.suggestFlags(
            SuggestionsBuilder(input, input.length),
            CommandCandidates.KEY_CLEAR_FLAGS,
        ).join()

        assertEquals(listOf("--confirm", "--reason "), suggestions.list.map { it.text }.sorted())
    }

    @Test
    fun `a player is offered only the names of the online players it can see`() {
        val alex = player("Alex")
        val steve = player("Steve")
        val hidden = player("Hidden")
        mockkStatic(Bukkit::class)
        every { Bukkit.getOnlinePlayers() } returns listOf(steve, hidden, alex)
        every { alex.canSee(any<Player>()) } answers { firstArg<Player>() !== hidden }

        assertEquals(listOf("Alex", "Steve"), CommandCandidates.playerNames(alex))
        assertEquals(listOf("Alex", "Hidden", "Steve"), CommandCandidates.playerNames(mockk<ConsoleCommandSender>()))
    }

    private fun player(name: String): Player {
        val player = mockk<Player>()
        every { player.name } returns name
        return player
    }
}
