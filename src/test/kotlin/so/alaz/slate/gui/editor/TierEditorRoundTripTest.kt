package so.alaz.slate.gui.editor

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.PrizeTier

/**
 * Each field of the tier editor, which the Tiers tab of the crate editor opens, set through its tile and the answer to
 * its ask and saved with Save Tier Changes, writes the crate file, and the file is parsed back to the crate before the
 * change with only that field changed. Runs on tiered crates, which are weighted, with and without a reward that gives
 * a currency grant, and checks that the editor writes nothing on a crate that is not tiered.
 */
class TierEditorRoundTripTest {
    @ParameterizedTest
    @EnumSource(RoundTripCrate::class, names = ["WEIGHTED", "WEIGHTED_WITH_GRANTS"])
    fun `each tier editor field round trips`(fixture: RoundTripCrate) = EditorRoundTrip(fixture.yaml(tiered = true)).use { trip ->
        trip.open(CrateEditorGui(trip.crate()))
        trip.click(TIERS_TAB)
        trip.click(OPEN_TIER_EDITOR)
        assertTrue(trip.menu() is TierEditorGui, "the Tiers tab opens the tier editor")

        trip.changes(tier("common") { copy(displayName = "<green>Common</green>") }) {
            trip.ask(DISPLAY_NAME, "<green>Common</green>")
            trip.click(SAVE)
        }
        trip.changes(tier("rare") { copy(weight = 2) }) { trip.click(SECOND_TIER); trip.ask(WEIGHT, "2"); trip.click(SAVE) }
        trip.changes(renamed("rare", "epic")) { trip.click(SECOND_TIER); trip.ask(RENAME, "epic"); trip.click(SAVE) }
        trip.changes({ moved("rock", "legend")(it.copy(tiers = it.tiers + ("legend" to PrizeTier("legend")))) }) {
            trip.ask(CREATE, "legend")
            trip.told("Moved reward 'rock' to tier 'legend'. Save Tier Changes writes it.") { trip.ask(MOVE_REWARD, "rock") }
            trip.click(SAVE)
        }
        trip.changes({ moved("rock", "common")(it.copy(tiers = it.tiers - "legend")) }) {
            trip.ask(MOVE_REWARD, "rock")
            trip.click(THIRD_TIER)
            trip.click(DELETE)
            trip.click(SAVE)
        }
        trip.unchanged {
            assertEquals(listOf("Invalid tier id format."), trip.refuse(RENAME, "bad id"))
            assertEquals(listOf("Invalid tier id format."), trip.refuse(CREATE, "no spaces"))
            assertEquals(listOf("Invalid weight. Use a positive integer."), trip.refuse(WEIGHT, "0"))
            val rewards = trip.reparsed().prizes.map { it.id }.sorted().joinToString(", ")
            assertEquals(listOf("No reward of this crate has that id. Its rewards are $rewards."), trip.refuse(MOVE_REWARD, "ruby"))
            trip.told("Tier already exists.") { trip.ask(CREATE, "common") }
            trip.told("Cannot delete tier 'common'; rewards reference it: gem, rock") { trip.click(DELETE) }
            trip.told("No tier changes to save.") { trip.click(SAVE) }
            trip.ask(CREATE, "empty")
            trip.told("has no rewards") { trip.click(SAVE) }
        }
    }

    @ParameterizedTest
    @EnumSource(RoundTripCrate::class, names = ["WEIGHTED", "WEIGHTED_WITH_GRANTS"])
    fun `renaming the guaranteed tier of pity renames it in the pity settings`(fixture: RoundTripCrate) =
        EditorRoundTrip(fixture.yaml(tiered = true, pity = true)).use { trip ->
            trip.open(TierEditorGui(trip.crate()))

            trip.changes({ crate ->
                renamed("rare", "epic")(crate).let { it.copy(pityConfig = it.pityConfig?.copy(guaranteedTier = "epic")) }
            }) {
                trip.click(SECOND_TIER)
                trip.ask(RENAME, "epic")
                trip.click(SAVE)
            }
            trip.changes(renamed("common", "basic")) { trip.ask(RENAME, "basic"); trip.click(SAVE) }
        }

    @ParameterizedTest
    @EnumSource(RoundTripCrate::class)
    fun `the tier editor writes nothing on a crate that is not tiered`(fixture: RoundTripCrate) =
        EditorRoundTrip(fixture.yaml()).use { trip ->
            trip.open(CrateEditorGui(trip.crate()))
            trip.click(TIERS_TAB)
            trip.click(OPEN_TIER_EDITOR)
            assertTrue(trip.menu() is TierEditorGui, "the Tiers tab opens the tier editor")

            trip.unchanged { (0..47).forEach(trip::click) }
        }

    /** The crate with the tier [id] changed by [change]. */
    private fun tier(id: String, change: PrizeTier.() -> PrizeTier): (CrateDefinition) -> CrateDefinition =
        { it.copy(tiers = it.tiers + (id to it.tiers.getValue(id).change())) }

    /** The crate with the reward [reward] in the tier [tier]. */
    private fun moved(reward: String, tier: String): (CrateDefinition) -> CrateDefinition =
        { crate -> crate.copy(prizes = crate.prizes.map { if (it.id == reward) it.copy(tier = tier) else it }) }

    /** The crate with the tier [from] renamed to [to], and each reward of [from] in [to]. */
    private fun renamed(from: String, to: String): (CrateDefinition) -> CrateDefinition = { crate ->
        crate.copy(
            tiers = crate.tiers - from + (to to crate.tiers.getValue(from).copy(id = to)),
            prizes = crate.prizes.map { if (it.tier == from) it.copy(tier = to) else it },
        )
    }

    private companion object {
        const val TIERS_TAB = 11
        const val OPEN_TIER_EDITOR = 43

        const val SECOND_TIER = 1
        const val THIRD_TIER = 2
        const val CREATE = 27
        const val RENAME = 28
        const val DISPLAY_NAME = 29
        const val WEIGHT = 30
        const val DELETE = 31
        const val SAVE = 34
        const val MOVE_REWARD = 36
    }
}
