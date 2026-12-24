package so.alaz.slate

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Tests run from the project directory, which holds `src/test/kotlin`. */
class NoDisabledTestsTest {
    @Test
    fun `no test is turned off with a JUnit Disabled annotation`() {
        val sources = Path.of("src", "test", "kotlin")
        val files = Files.walk(sources).use { paths ->
            paths.filter { it.isRegularFile() && it.extension == "kt" && it.fileName.toString() != SELF }.toList()
        }
        assertTrue(files.size > 1, "no test sources under $sources")

        val disabled = files.filter { DISABLED.containsMatchIn(it.readText()) }.map { it.invariantSeparatorsPathString }

        assertEquals(emptyList<String>(), disabled)
    }

    private companion object {
        const val SELF = "NoDisabledTestsTest.kt"

        /** `@Disabled`, a conditional `@DisabledOn...` or `@DisabledIf...`, or an import of one of them. */
        val DISABLED = Regex("""@Disabled\w*\b|import\s+org\.junit\.jupiter\.api\.condition\.Disabled|import\s+org\.junit\.jupiter\.api\.Disabled\b""")
    }
}
