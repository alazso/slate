package so.alaz.slate.message

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.taffy.gui.Prompts

class LocaleKeysCoverageTest {
    @Test
    fun `every message key written in the code is a message of the bundled en yml`() {
        val bundled = bundledEnglish()
        val keys = LocaleSources.messageKeysInCode()

        assertTrue(keys.size > 300, "Found only ${keys.size} message keys under ${LocaleSources.MAIN_SOURCES}")
        val missing = keys.filterNot { bundled.isString(it) }
        assertEquals(emptyList<String>(), missing, "Message keys the code uses that locales/en.yml lacks")
    }

    @Test
    fun `every message key Taffy's prompts read is a message of the bundled en yml`() {
        val bundled = bundledEnglish()

        val missing = Prompts.KEYS.filterNot { bundled.isString(it) }

        assertEquals(emptyList<String>(), missing, "Prompt keys that locales/en.yml lacks")
    }

    @Test
    fun `the crate editor has no saved or discarded message, since each field writes the crate file when it is set`() {
        val bundled = bundledEnglish()
        val keys = listOf("messages.gui.editor.save_ok", "messages.gui.editor.discard_ok")
        val constants = MessageKeys::class.java.declaredFields.mapNotNull { it.get(null) as? String }.toSet()

        assertEquals(emptyList<String>(), keys.filter { bundled.contains(it) }, "Keys locales/en.yml still has")
        assertEquals(emptyList<String>(), keys.filter { it in constants }, "Keys MessageKeys still names")
    }

    private fun bundledEnglish(): YamlConfiguration {
        val stream = checkNotNull(javaClass.classLoader.getResourceAsStream("locales/en.yml")) {
            "Missing locales/en.yml resource"
        }
        return YamlConfiguration().apply { loadFromString(stream.bufferedReader().use { it.readText() }) }
    }
}

/** The message keys Slate's code names, read from its Kotlin sources. */
internal object LocaleSources {
    val MAIN_SOURCES: Path = Path.of("src", "main", "kotlin")

    private val QUOTED_KEY = Regex("\"(messages\\.[a-z0-9_]+(?:\\.[a-z0-9_]+)*)\"")

    /** Every quoted `messages.*` string literal in the main sources, sorted and without repeats. */
    fun messageKeysInCode(): List<String> {
        check(Files.isDirectory(MAIN_SOURCES)) { "Tests run from the project directory, which holds $MAIN_SOURCES" }
        return Files.walk(MAIN_SOURCES).use { paths ->
            paths.filter { it.isRegularFile() && it.extension == "kt" }
                .toList()
                .flatMap { file -> QUOTED_KEY.findAll(file.readText()).map { it.groupValues[1] }.toList() }
                .toSortedSet()
                .toList()
        }
    }
}
