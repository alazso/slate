package so.alaz.slate.probability

import kotlin.random.Random
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.Prize

class ProbabilityEngine(
    private val random: Random = Random.Default,
) {
    fun buildTable(crate: CrateDefinition): ProbabilityTable = when {
        crate.selection.mode == SelectionMode.WEIGHTED && crate.selection.structure == SelectionStructure.FLAT ->
            buildWeightedFlatTable(crate)
        crate.selection.mode == SelectionMode.WEIGHTED && crate.selection.structure == SelectionStructure.TIERS ->
            buildWeightedTierTable(crate)
        crate.selection.mode == SelectionMode.PERCENT && crate.selection.structure == SelectionStructure.FLAT ->
            buildPercentFlatTable(crate)
        else -> error("Unsupported selection mode/structure: ${crate.selection.mode}/${crate.selection.structure}")
    }

    /**
     * Rolls a prize of [crate], from the guaranteed tier [pityTier] when it is set and has prizes. The roll takes one
     * seed from the engine's generator and draws every number from a generator seeded with it, as [SelectionRoll]
     * describes.
     */
    fun roll(crate: CrateDefinition, pityTier: String? = null): SelectionRoll {
        val table = buildTable(crate)
        val seed = random.nextLong()
        val draws = Random(seed)
        val drawn = when (table.structure) {
            SelectionStructure.FLAT -> rollFlat(table, draws)
            SelectionStructure.TIERS -> rollTiered(table, pityTier, draws)
        }
        return SelectionRoll(
            table = table,
            prize = drawn.prize,
            seed = seed,
            rollValue = drawn.firstValue,
            effectiveChance = drawn.chance,
        )
    }

    private fun buildWeightedFlatTable(crate: CrateDefinition): ProbabilityTable {
        val totalWeight = crate.prizes.sumOf { it.weight.coerceAtLeast(0) }
        val emptyWeight = if (crate.selection.allowEmpty) crate.selection.emptyWeight.coerceAtLeast(0) else 0
        val denominator = (totalWeight + emptyWeight).coerceAtLeast(0)
        val rows = crate.prizes.map { prize ->
            val local = if (denominator == 0) 0.0 else prize.weight.coerceAtLeast(0).toDouble() / denominator.toDouble()
            ProbabilityRow(
                prize = prize,
                tierId = null,
                configuredValue = prize.weight.toDouble(),
                tierChance = null,
                localChance = local,
                effectiveChance = local,
            )
        }
        val emptyChance = if (denominator == 0) 0.0 else emptyWeight.toDouble() / denominator.toDouble()
        return ProbabilityTable(
            crateId = crate.id,
            mode = SelectionMode.WEIGHTED,
            structure = SelectionStructure.FLAT,
            rows = rows,
            totalConfiguredValue = totalWeight.toDouble(),
            emptyChance = emptyChance,
        )
    }

    private fun buildPercentFlatTable(crate: CrateDefinition): ProbabilityTable {
        val rows = crate.prizes.map { prize ->
            val chance = prize.chance?.coerceAtLeast(0.0) ?: 0.0
            val normalized = chance / 100.0
            ProbabilityRow(
                prize = prize,
                tierId = null,
                configuredValue = chance,
                tierChance = null,
                localChance = normalized,
                effectiveChance = normalized,
            )
        }
        val total = rows.sumOf { it.configuredValue }
        val emptyChance = if (crate.selection.allowEmpty) (100.0 - total).coerceIn(0.0, 100.0) / 100.0 else 0.0
        return ProbabilityTable(
            crateId = crate.id,
            mode = SelectionMode.PERCENT,
            structure = SelectionStructure.FLAT,
            rows = rows,
            totalConfiguredValue = total,
            emptyChance = emptyChance,
        )
    }

    private fun buildWeightedTierTable(crate: CrateDefinition): ProbabilityTable {
        val totalTierWeight = crate.tiers.values.sumOf { it.weight.coerceAtLeast(0) }
        val prizesByTier = crate.prizes.groupBy { it.tier }
        val rows = crate.prizes.map { prize ->
            val tierId = prize.tier
            val tier = crate.tiers[tierId]
            val tierWeight = tier?.weight?.coerceAtLeast(0) ?: 0
            val tierChance = if (totalTierWeight == 0) 0.0 else tierWeight.toDouble() / totalTierWeight.toDouble()
            val tierPrizes = prizesByTier[tierId].orEmpty()
            val localTotalWeight = tierPrizes.sumOf { it.weight.coerceAtLeast(0) }
            val localChance = if (localTotalWeight == 0) 0.0 else prize.weight.coerceAtLeast(0).toDouble() / localTotalWeight.toDouble()
            ProbabilityRow(
                prize = prize,
                tierId = tierId,
                configuredValue = prize.weight.toDouble(),
                tierChance = tierChance,
                localChance = localChance,
                effectiveChance = tierChance * localChance,
            )
        }
        return ProbabilityTable(
            crateId = crate.id,
            mode = SelectionMode.WEIGHTED,
            structure = SelectionStructure.TIERS,
            rows = rows,
            totalConfiguredValue = totalTierWeight.toDouble(),
            emptyChance = 0.0,
        )
    }

    private fun rollFlat(table: ProbabilityTable, draws: Random): Drawn {
        if (table.rows.isEmpty()) return Drawn(null, null, null)
        val roll = draws.nextDouble()
        var cursor = 0.0
        for (row in table.rows) {
            cursor += row.effectiveChance
            if (roll < cursor) return Drawn(row.prize, roll, row.effectiveChance)
        }
        if (roll < cursor + table.emptyChance) return Drawn(null, roll, table.emptyChance)
        val last = table.rows.last()
        return Drawn(last.prize, roll, last.effectiveChance)
    }

    private fun rollTiered(table: ProbabilityTable, pityTier: String?, draws: Random): Drawn {
        if (table.rows.isEmpty()) return Drawn(null, null, null)
        if (!pityTier.isNullOrBlank()) {
            val pityRows = table.rows.filter { it.tierId == pityTier }
            if (pityRows.isNotEmpty()) {
                val roll = draws.nextDouble()
                val row = rowByChance(pityRows, roll)
                return Drawn(row.prize, roll, row.localChance)
            }
        }
        val byTier = table.rows.groupBy { it.tierId }
        val tierChances = byTier.mapNotNull { (tierId, rows) ->
            val tierChance = rows.firstOrNull()?.tierChance ?: return@mapNotNull null
            tierId to tierChance
        }.sortedBy { it.first.orEmpty() }
        if (tierChances.isEmpty()) return Drawn(null, null, null)

        val tierRoll = draws.nextDouble()
        val pickedTierId = pairByChance(tierChances, tierRoll)
        val tierRows = byTier[pickedTierId].orEmpty()
        if (tierRows.isEmpty()) return Drawn(null, tierRoll, null)
        val row = rowByChance(tierRows, draws.nextDouble())
        return Drawn(row.prize, tierRoll, row.effectiveChance)
    }

    private fun rowByChance(rows: List<ProbabilityRow>, roll: Double): ProbabilityRow {
        var cursor = 0.0
        for (row in rows) {
            cursor += row.localChance
            if (roll < cursor) return row
        }
        return rows.last()
    }

    private fun <T> pairByChance(values: List<Pair<T, Double>>, roll: Double): T {
        var cursor = 0.0
        for ((value, chance) in values) {
            cursor += chance
            if (roll < cursor) return value
        }
        return values.last().first
    }

    /** What one roll drew: the prize or null, the first number drawn and the chance of the outcome. */
    private data class Drawn(val prize: Prize?, val firstValue: Double?, val chance: Double?)

    companion object {
        /**
         * The version of the selection algorithm [roll] runs. It changes whenever the same crate, pity tier and seed
         * could give another prize.
         */
        const val SELECTOR_VERSION = 1
    }
}
