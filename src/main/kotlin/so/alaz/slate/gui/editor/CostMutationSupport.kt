package so.alaz.slate.gui.editor

import org.bukkit.configuration.ConfigurationSection
import so.alaz.slate.crate.CrateCost
import so.alaz.slate.crate.CrateFileUpgrades
import so.alaz.slate.economy.MoneyAmounts
import so.alaz.slate.gui.GuiClickContext

/**
 * Mutations for the crate "Costs" tab.
 *
 * Stored YAML shape (under `costs:`), the amount in the money of the Vault economy, written as
 * [CrateFileUpgrades.yamlNumber] writes it: a YAML number when it reads back exactly, and its digits in text otherwise.
 *   - type: currency
 *     amount: 12.5
 */
internal object CostMutationSupport {

    suspend fun promptAddCurrency(context: GuiClickContext, crateId: String): Boolean {
        val amount = promptAmount(context, "Enter the cost in money, such as 12.50.") ?: return false
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.costs.added",
            successPlaceholders = mapOf("entry" to amount.toPlainString()),
        ) { _, yaml ->
            val existing = readCosts(yaml).toMutableList()
            existing.add(mapOf("type" to "currency", "amount" to CrateFileUpgrades.yamlNumber(amount)))
            writeCosts(yaml, existing)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun removeCost(context: GuiClickContext, crateId: String, index: Int): Boolean {
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.costs.removed",
            successPlaceholders = mapOf("index" to index),
        ) { _, yaml ->
            val existing = readCosts(yaml).toMutableList()
            if (index < 0 || index >= existing.size) {
                return@applyMutation EditorMutationSupport.MutationDecision.Abort("Cost index out of range.")
            }
            existing.removeAt(index)
            writeCosts(yaml, existing)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptEditAmount(context: GuiClickContext, crateId: String, index: Int): Boolean {
        val amount = promptAmount(context, "Enter the new cost in money, such as 12.50.") ?: return false
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.costs.edited",
            successPlaceholders = mapOf("index" to index, "amount" to amount.toPlainString()),
        ) { _, yaml ->
            val existing = readCosts(yaml).toMutableList()
            if (index < 0 || index >= existing.size) {
                return@applyMutation EditorMutationSupport.MutationDecision.Abort("Cost index out of range.")
            }
            val updated = existing[index].toMutableMap()
            updated["amount"] = CrateFileUpgrades.yamlNumber(amount)
            existing[index] = updated
            writeCosts(yaml, existing)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    /**
     * Asks [question] for an amount of money: a number above zero at [MoneyAmounts.CHECK_SCALE] decimal places. Any
     * other answer is refused and asked again. Gives null when the ask ended without an answer.
     */
    private suspend fun promptAmount(context: GuiClickContext, question: String): java.math.BigDecimal? =
        EditorPromptSupport.promptValue(context, question, "Enter an amount of money above 0, such as 12.50.") { raw ->
            MoneyAmounts.parse(raw.trim())?.takeIf(MoneyAmounts::isPositive)
        }

    fun currencyCosts(costs: List<CrateCost>): List<CrateCost.CurrencyCost> =
        costs.filterIsInstance<CrateCost.CurrencyCost>()

    private fun readCosts(yaml: org.bukkit.configuration.file.YamlConfiguration): List<Map<String, Any?>> {
        val raw = yaml.getList("costs") ?: return emptyList()
        return raw.mapNotNull { entry ->
            when (entry) {
                is Map<*, *> -> entry.entries.associate { (k, v) -> k.toString() to v }
                is ConfigurationSection -> entry.getValues(false)
                else -> null
            }
        }
    }

    private fun writeCosts(yaml: org.bukkit.configuration.file.YamlConfiguration, entries: List<Map<String, Any?>>) {
        if (entries.isEmpty()) yaml.set("costs", null) else yaml.set("costs", entries)
    }
}
