package so.alaz.slate.message

import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.minimessage.ParsingException
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Parses each line of every bundled message as Slate renders it: in strict mode, with each `{name}` filled in. A tag
 * MiniMessage does not know stays in the text, so the check that no `<` or `>` is left catches it as well as a stray
 * bracket.
 */
class BundledMessagesMiniMessageTest {
    private val strict = MiniMessage.builder().strict(true).build()
    private val plain = PlainTextComponentSerializer.plainText()

    @Test
    fun `every bundled message parses as MiniMessage with no tag characters left in its text`() {
        val messages = bundledMessages()
        assertTrue(messages.size > 400, "Found only ${messages.size} bundled messages")

        val problems = messages.flatMap { (key, template) ->
            template.split('\n').mapNotNull { line -> problem(line)?.let { "$key: $it in \"$line\"" } }
        }

        assertEquals(emptyList<String>(), problems)
    }

    private fun problem(line: String): String? {
        val names = BRACED_NAME.findAll(line).map { it.groupValues[1].lowercase() }.toSet()
        val filled = BRACED_NAME.replace(line) { "<${it.groupValues[1].lowercase()}>" }
        val values = names.map { Placeholder.unparsed(it, "value") } + CODE_TAGS
        val text = try {
            plain.serialize(strict.deserialize(filled, TagResolver.resolver(values)))
        } catch (failure: ParsingException) {
            return failure.message?.lineSequence()?.first() ?: "not valid MiniMessage"
        }
        return when {
            '<' in text || '>' in text -> "tag characters left in \"$text\""
            '{' in text || '}' in text -> "an unfilled value in \"$text\""
            else -> null
        }
    }

    private fun bundledMessages(): Map<String, String> {
        val stream = checkNotNull(javaClass.classLoader.getResourceAsStream("locales/en.yml")) {
            "Missing locales/en.yml resource"
        }
        val yaml = YamlConfiguration().apply { loadFromString(stream.bufferedReader().use { it.readText() }) }
        return yaml.getKeys(true).filter { yaml.isString(it) }.associateWith { yaml.getString(it).orEmpty() }
    }

    private companion object {
        val BRACED_NAME = Regex("\\{([A-Za-z0-9_-]+)}")

        /** The tags that Slate's code supplies to a message as values that are not text. */
        val CODE_TAGS = listOf(Placeholder.styling("tier_color", NamedTextColor.GOLD))
    }
}
