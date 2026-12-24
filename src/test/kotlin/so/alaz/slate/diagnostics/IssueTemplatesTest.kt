package so.alaz.slate.diagnostics

import java.nio.file.Path
import kotlin.io.path.readText
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Tests run from the project directory, which holds `.github` and `COMMANDS.md`. */
class IssueTemplatesTest {
    private val templates = Path.of(".github", "ISSUE_TEMPLATE")

    @Test
    fun `the bug template asks for the support file and links the debug dump section of COMMANDS md`() {
        val text = templates.resolve("bug_report.yml").readText()
        val template = YamlConfiguration().apply { loadFromString(text) }

        assertEquals("Bug report", template.getString("name"))
        assertTrue(text.contains("/slate debug dump"), text)
        assertTrue(text.contains("$COMMANDS_URL#$DUMP_ANCHOR"), text)
        val ids = template.getMapList("body").mapNotNull { it["id"] }
        assertTrue("support-file" in ids, ids.toString())
    }

    @Test
    fun `COMMANDS md has the section the bug template links`() {
        val headings = Path.of("COMMANDS.md").readText().lines().filter { it.startsWith("#") }

        assertTrue(headings.any { anchor(it) == DUMP_ANCHOR }, headings.toString())
    }

    @Test
    fun `the feature template and the chooser config are valid YAML`() {
        val feature = YamlConfiguration().apply { loadFromString(templates.resolve("feature_request.yml").readText()) }
        val config = YamlConfiguration().apply { loadFromString(templates.resolve("config.yml").readText()) }

        assertEquals("Feature request", feature.getString("name"))
        assertTrue(feature.getMapList("body").isNotEmpty())
        assertTrue(config.contains("blank_issues_enabled"))
    }

    /** The anchor GitHub gives a Markdown heading. */
    private fun anchor(heading: String): String =
        heading.trimStart('#').trim().lowercase()
            .filter { it.isLetterOrDigit() || it == ' ' || it == '-' || it == '_' }
            .replace(' ', '-')

    private companion object {
        const val COMMANDS_URL = "https://github.com/alazso/slate/blob/master/COMMANDS.md"
        const val DUMP_ANCHOR = "support-file-sla-debug-dump"
    }
}
