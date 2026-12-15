package so.alaz.slate.integration

import so.alaz.taffy.hooks.HookStatus

/**
 * The state of each integration Slate reports: the Vault economy, WorldGuard, Slate's own PlaceholderAPI expansion and
 * every custom item plugin. Each supplier is read once per call, so every call reads the states again. A supplier that
 * gives null leaves its integration out, as before it is detected.
 */
class IntegrationStatuses(
    private val economy: () -> HookStatus,
    private val regions: () -> HookStatus?,
    private val placeholders: () -> HookStatus?,
    private val customItems: () -> List<HookStatus>,
) {
    /**
     * One [HookStatus.line] per integration, for the server owner: the economy, WorldGuard, PlaceholderAPI, then each
     * custom item plugin in the order Taffy gives them. A line holds the reason, which can quote an exception.
     */
    fun lines(): List<String> =
        (listOfNotNull(economy(), regions(), placeholders()) + customItems()).map(HookStatus::line)

    /**
     * The [HookStatus.summary] lines for the log: [ECONOMY] for the economy and [OTHERS] for WorldGuard and
     * PlaceholderAPI. The custom item plugins are left out, since Taffy's CustomItems logs their summary when it
     * detects them. A summary holds no reason.
     */
    fun summaries(): List<String> = listOf(
        HookStatus.summary(ECONOMY, listOf(economy())),
        HookStatus.summary(OTHERS, listOfNotNull(regions(), placeholders())),
    )

    companion object {
        const val ECONOMY = "Economy"
        const val OTHERS = "Integrations"
    }
}
