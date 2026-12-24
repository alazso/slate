package so.alaz.slate.probability

import so.alaz.slate.crate.Prize

enum class SelectionMode {
    WEIGHTED,
    PERCENT,
    ;

    companion object {
        fun parse(raw: String?): SelectionMode? = when (raw?.trim()?.lowercase()) {
            null, "", "weighted" -> WEIGHTED
            "percent" -> PERCENT
            else -> null
        }
    }
}

enum class SelectionStructure {
    FLAT,
    TIERS,
    ;

    companion object {
        fun parse(raw: String?): SelectionStructure? = when (raw?.trim()?.lowercase()) {
            null, "", "flat" -> FLAT
            "tiers" -> TIERS
            else -> null
        }
    }
}

data class SelectionDefinition(
    val mode: SelectionMode = SelectionMode.WEIGHTED,
    val structure: SelectionStructure = SelectionStructure.FLAT,
    val allowEmpty: Boolean = false,
    val emptyWeight: Int = 0,
)

data class ProbabilityRow(
    val prize: Prize,
    val tierId: String?,
    val configuredValue: Double,
    val tierChance: Double?,
    val localChance: Double,
    val effectiveChance: Double,
)

data class ProbabilityTable(
    val crateId: String,
    val mode: SelectionMode,
    val structure: SelectionStructure,
    val rows: List<ProbabilityRow>,
    val totalConfiguredValue: Double,
    val emptyChance: Double,
) {
    fun rowByPrizeId(prizeId: String): ProbabilityRow? = rows.firstOrNull { it.prize.id == prizeId }
}

/**
 * The outcome of one [ProbabilityEngine.roll]: [prize], or null for an empty roll, drawn from [table].
 *
 * [seed] seeds the generator every draw of the roll came from, so the same crate, pity tier, seed and
 * [ProbabilityEngine.SELECTOR_VERSION] give the same prize. [rollValue] is the first number drawn, in `[0, 1)`, or
 * null when the table has no row and nothing was drawn. [effectiveChance] is the chance the outcome had in the draw
 * that chose it: the effective chance of the prize's row, the chance within its tier when pity forced the tier, or the
 * empty chance of an empty roll, and null when nothing was drawn.
 */
data class SelectionRoll(
    val table: ProbabilityTable,
    val prize: Prize?,
    val seed: Long = 0L,
    val rollValue: Double? = null,
    val effectiveChance: Double? = null,
)
