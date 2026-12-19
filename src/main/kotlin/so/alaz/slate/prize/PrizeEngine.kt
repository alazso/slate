package so.alaz.slate.prize

import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.Prize
import so.alaz.slate.probability.ProbabilityTable

interface PrizeEngine {
    /**
     * Selects a prize of [crate], or none for an empty roll. A [pityTier] is used only when [pityCount] is above 0.
     */
    fun select(crate: CrateDefinition, pityTier: String? = null, pityCount: Int = 0): PrizeSelection
    fun probabilityTable(crate: CrateDefinition): ProbabilityTable
    fun displayChance(prize: Prize, crate: CrateDefinition): Double
}

/**
 * What [PrizeEngine.select] chose: [prize], or null for an empty roll, with the seed of the roll, the first number it
 * drew and the chance of the outcome, as [so.alaz.slate.probability.SelectionRoll] holds them.
 */
data class PrizeSelection(
    val prize: Prize?,
    val seed: Long,
    val rollValue: Double?,
    val effectiveChance: Double?,
)
