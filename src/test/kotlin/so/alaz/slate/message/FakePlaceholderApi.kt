package so.alaz.slate.message

import java.util.function.BiFunction
import java.util.function.Supplier
import java.util.logging.Logger
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver
import org.bukkit.OfflinePlayer
import so.alaz.taffy.platform.Text

/**
 * A [Text] whose PlaceholderAPI pass is [pass], given the player PlaceholderAPI is asked for, null for no player, and
 * the text to fill in. It is built through the package-private constructor of [Text] that takes the pass.
 */
internal fun textWithPlaceholderPass(logger: Logger, pass: (OfflinePlayer?, String) -> String): Text {
    val constructor = Text::class.java.getDeclaredConstructor(
        Logger::class.java,
        BiFunction::class.java,
        Supplier::class.java,
    )
    constructor.isAccessible = true
    return constructor.newInstance(
        logger,
        BiFunction<OfflinePlayer?, String, String>(pass),
        Supplier<TagResolver?> { null },
    )
}

/** A [Text] whose PlaceholderAPI pass replaces each placeholder of [outputs] with its output for any player. */
internal fun fakePlaceholderApi(logger: Logger, outputs: Map<String, String>): Text =
    textWithPlaceholderPass(logger) { _, input ->
        outputs.entries.fold(input) { filled, (placeholder, output) -> filled.replace(placeholder, output) }
    }
