package so.alaz.slate.placeholder

import me.clip.placeholderapi.expansion.PlaceholderExpansion
import org.bukkit.OfflinePlayer
import so.alaz.slate.SlatePlugin

/**
 * The PlaceholderAPI expansion `%slate_*%`. [onRequest] answers from [resolver] without waiting, on whatever thread
 * PlaceholderAPI calls it.
 */
class SlatePlaceholderExpansion(
    private val author: String,
    private val version: String,
    private val resolver: PlaceholderResolverService,
) : PlaceholderExpansion() {
    constructor(plugin: SlatePlugin) : this(
        plugin.description.authors.joinToString(", "),
        plugin.description.version,
        plugin.placeholders,
    )

    override fun getIdentifier(): String = "slate"

    override fun getAuthor(): String = author

    override fun getVersion(): String = version

    override fun persist(): Boolean = true

    override fun canRegister(): Boolean = true

    override fun onRequest(player: OfflinePlayer?, params: String): String? =
        resolver.resolve(player?.player, params)
}
