package so.alaz.slate.command.sub

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The settings COMMANDS.md says only `/sla crate set` changes, and the paths `/sla crate set` suggests for them. */
class CrateSetPathsTest {
    @Test
    fun `crate set suggests each path of the settings only set changes`() {
        val paths = setOnlyRows().flatMap { (_, paths) -> paths }.filterNot { '<' in it }

        assertTrue(paths.any { it.startsWith("preview.") }, "the table names no preview path: $paths")
        assertEquals(emptyList<String>(), paths.filterNot { it in CrateProbabilityCommand.editablePaths })
    }

    @Test
    fun `the settings only set changes include the broadcast message and the currency grants of a reward`() {
        val paths = setOnlyRows().flatMap { (_, paths) -> paths }

        assertTrue("prizes.<reward>.broadcast-message" in paths, paths.toString())
        assertTrue("prizes.<reward>.grants" in paths, paths.toString())
    }

    /** The rows of the table under "Settings only `set` changes" in COMMANDS.md: each setting and its paths. */
    private fun setOnlyRows(): List<Pair<String, List<String>>> {
        val lines = Files.readAllLines(Path.of("COMMANDS.md"))
        val heading = lines.indexOfFirst { it.startsWith("#### Settings only `set` changes") }
        check(heading >= 0) { "COMMANDS.md has no table of the settings only set changes" }
        val rows = lines.drop(heading + 1)
            .dropWhile { !it.startsWith("|") }
            .takeWhile { it.startsWith("|") }
            .drop(2)
        return rows.map { row ->
            val cells = row.split('|').map { it.trim() }
            cells[1] to PATH.findAll(cells[2]).map { it.groupValues[1] }.toList()
        }
    }

    private companion object {
        val PATH = Regex("`([^`]+)`")
    }
}
