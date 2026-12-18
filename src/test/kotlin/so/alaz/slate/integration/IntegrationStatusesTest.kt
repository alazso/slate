package so.alaz.slate.integration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import so.alaz.taffy.hooks.HookState
import so.alaz.taffy.hooks.HookStatus

class IntegrationStatusesTest {
    private val vaultWithoutEconomy = HookStatus(
        "Vault",
        HookState.NOT_REGISTERED,
        "1.7.3",
        "Vault is installed, but no economy plugin has registered with it. Install one, such as EssentialsX.",
    )

    private fun on(plugin: String, version: String) = HookStatus(plugin, HookState.ON, version, null)

    @Test
    fun `every integration installed reads on, one line each`() {
        val statuses = IntegrationStatuses(
            economy = { on("Vault", "1.7.3") },
            regions = { on("WorldGuard", "7.0.14") },
            placeholders = { on("PlaceholderAPI", "2.11.6") },
            customItems = {
                listOf(
                    on("Nexo", "1.8"),
                    on("ItemsAdder", "4.0"),
                    on("Oraxen", "2.0"),
                    on("CraftEngine", "0.0.60"),
                    on("MMOItems", "6.10"),
                    on("HeadDatabase", "4.20"),
                )
            },
        )
        assertEquals(
            listOf(
                "Vault on",
                "WorldGuard on",
                "PlaceholderAPI on",
                "Nexo on",
                "ItemsAdder on",
                "Oraxen on",
                "CraftEngine on",
                "MMOItems on",
                "HeadDatabase on",
            ),
            statuses.lines(),
        )
    }

    @Test
    fun `Vault with no economy prints that nothing is registered and how to fix it`() {
        val statuses = IntegrationStatuses(
            economy = { vaultWithoutEconomy },
            regions = { HookStatus("WorldGuard", HookState.NOT_INSTALLED, null, null) },
            placeholders = { HookStatus("PlaceholderAPI", HookState.NOT_INSTALLED, null, null) },
            customItems = { listOf(HookStatus("Nexo", HookState.LOADING, "1.8", null)) },
        )
        assertEquals(
            listOf(
                "Vault 1.7.3 has nothing registered with it. Vault is installed, but no economy plugin has " +
                    "registered with it. Install one, such as EssentialsX.",
                "WorldGuard not installed",
                "PlaceholderAPI not installed",
                "Nexo on, waiting for its items to load",
            ),
            statuses.lines(),
        )
    }

    @Test
    fun `an integration not detected yet is left out`() {
        val statuses = IntegrationStatuses(
            economy = { HookStatus("Vault", HookState.SWITCHED_OFF, null, null) },
            regions = { null },
            placeholders = { null },
            customItems = { emptyList() },
        )
        assertEquals(listOf("Vault switched off"), statuses.lines())
        assertEquals(listOf("Economy: Vault switched off.", "Integrations: none."), statuses.summaries())
    }

    @Test
    fun `the summaries hold no reason and leave the custom item plugins out`() {
        val statuses = IntegrationStatuses(
            economy = { vaultWithoutEconomy },
            regions = {
                HookStatus(
                    "WorldGuard",
                    HookState.NOT_VISIBLE,
                    "7.0.14",
                    "WorldGuard is installed, but WorldEdit is not listed.",
                )
            },
            placeholders = { on("PlaceholderAPI", "2.11.6") },
            customItems = { listOf(on("Nexo", "1.8")) },
        )
        assertEquals(
            listOf(
                "Economy: Vault 1.7.3 has nothing registered with it.",
                "Integrations: WorldGuard 7.0.14 not visible to this plugin; PlaceholderAPI on.",
            ),
            statuses.summaries(),
        )
    }

    @Test
    fun `each call reads the states again`() {
        var economy = vaultWithoutEconomy
        val statuses = IntegrationStatuses({ economy }, { null }, { null }, { emptyList() })
        assertEquals(listOf(vaultWithoutEconomy.line()), statuses.lines())
        economy = on("Vault", "1.7.3")
        assertEquals(listOf("Vault on"), statuses.lines())
    }
}
