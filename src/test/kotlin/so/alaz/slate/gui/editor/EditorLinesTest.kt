package so.alaz.slate.gui.editor

import java.nio.file.Files
import java.nio.file.Path
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class EditorLinesTest {
    @Test
    fun `each part between separators is a line without surrounding whitespace`() {
        assertEquals(listOf("line one", "line two"), EditorLines.parse(" line one |line two "))
    }

    @Test
    fun `an empty part between two lines is a blank line`() {
        assertEquals(listOf("one", "", "", "two"), EditorLines.parse("one |  | | two"))
    }

    @Test
    fun `empty parts before the first line and after the last are dropped`() {
        assertEquals(listOf("one", "two"), EditorLines.parse(" | one | two |   "))
    }

    @Test
    fun `a blank answer gives no line`() {
        assertEquals(emptyList<String>(), EditorLines.parse(""))
        assertEquals(emptyList<String>(), EditorLines.parse("  |  | "))
    }

    @Test
    fun `lines with a blank line between them are written as an answer that reads back to them`() {
        val lines = listOf("<gray>Opens once.</gray>", "", "<aqua>Right-click to open.</aqua>")

        val joined = EditorLines.join(lines)

        assertEquals("<gray>Opens once.</gray> |  | <aqua>Right-click to open.</aqua>", joined)
        assertEquals(lines, EditorLines.parse(joined!!.trim()))
    }

    @Test
    fun `no lines are written as an empty answer`() {
        assertEquals("", EditorLines.join(emptyList()))
    }

    @Test
    fun `lines no answer reads back to are not written`() {
        assertNull(EditorLines.join(listOf("<gold>Vote | Daily</gold>")), "a line holds the separator")
        assertNull(EditorLines.join(listOf("  indented")), "a line starts with whitespace")
        assertNull(EditorLines.join(listOf("", "one")), "the first line is blank")
        assertNull(EditorLines.join(listOf("one", "")), "the last line is blank")
        assertNull(EditorLines.join(listOf("")), "the only line is blank")
    }

    @Test
    fun `the key lore and display lines of every bundled crate read back from the answer they start as`() {
        val folder = Path.of(checkNotNull(javaClass.classLoader.getResource("crates")).toURI())
        val files = Files.list(folder).use { stream -> stream.filter { it.toString().endsWith(".yml") }.toList() }
        assertFalse(files.isEmpty(), "the bundled crates are on the test classpath")

        for (file in files) {
            val yaml = Files.newBufferedReader(file).use(YamlConfiguration::loadConfiguration)
            for (path in listOf("key.lore", "display.lines")) {
                val lines = yaml.getStringList(path)
                val joined = EditorLines.join(lines)
                assertEquals(lines, joined?.let { EditorLines.parse(it.trim()) }, "$path of ${file.fileName}")
            }
        }
    }
}
