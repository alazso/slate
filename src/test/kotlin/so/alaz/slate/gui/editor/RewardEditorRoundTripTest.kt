package so.alaz.slate.gui.editor

import io.mockk.every
import io.mockk.mockk
import java.nio.file.Files
import java.util.Base64
import org.bukkit.event.inventory.ClickType
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.Prize
import so.alaz.slate.crate.PrizeItem

/**
 * Each field of the reward editor, which a reward of the Rewards tab of the crate editor opens, set through its tile
 * and the answer to its ask and saved with Save, writes the crate file, and the file is parsed back to the crate
 * before the change with only that field changed. Runs on weighted and percent crates, each with and without a reward
 * that gives a currency grant. A field the crate's selection does not take, and a change the crate file would not
 * load with, writes nothing.
 */
class RewardEditorRoundTripTest {
    @ParameterizedTest
    @EnumSource(RoundTripCrate::class)
    fun `each reward editor field round trips`(fixture: RoundTripCrate) = EditorRoundTrip(fixture.yaml()).use { trip ->
        trip.open(CrateEditorGui(trip.crate()))
        trip.click(REWARDS_TAB)
        trip.click(GEM_TILE)
        assertTrue(trip.menu() is RewardEditorGui, "a reward of the Rewards tab opens the reward editor")

        trip.changes(gem { copy(name = "<light_purple>Big Gem</light_purple>") }) {
            trip.ask(NAME, "<light_purple>Big Gem</light_purple>")
            trip.click(SAVE)
        }
        trip.changes(gem { copy(broadcast = true) }) { trip.click(BROADCAST); trip.click(SAVE) }
        if (fixture.percent) {
            trip.unchanged {
                trip.told("Field not valid for current selection mode.") { trip.ask(WEIGHT, "7") }
                trip.told("Nothing to save.") { trip.click(SAVE) }
            }
        } else {
            trip.changes(gem { copy(weight = 7) }) { trip.ask(WEIGHT, "7"); trip.click(SAVE) }
            trip.unchanged {
                trip.told("Field not valid for current selection mode.") { trip.ask(CHANCE, "45") }
                trip.told("Nothing to save.") { trip.click(SAVE) }
            }
        }
        trip.unchanged {
            trip.told("Field not valid for current selection mode.") { trip.click(TIER) }
            assertEquals(listOf("Weight must be a positive integer."), trip.refuse(WEIGHT, "0"))
            assertEquals(listOf("Invalid chance value."), trip.refuse(CHANCE, "lots"))
            assertEquals(listOf("Chance must be between 0 and 100."), trip.refuse(CHANCE, "150"))
            trip.told("Edit the file directly.") { trip.click(ADD_GRANT) }
            trip.told("Shift-click to confirm deletion.") { trip.click(DELETE) }
            trip.told("Nothing to save.") { trip.click(SAVE) }
        }

        trip.changes(gem { copy(commands = listOf("give @p diamond 1")) }) {
            trip.ask(ADD_COMMAND, "give @p diamond 1")
            trip.click(SAVE)
        }
        trip.changes(gem { copy(commands = listOf("give @p diamond 2")) }) {
            trip.ask(PARTS[1], "give @p diamond 2")
            trip.click(SAVE)
        }
        trip.changes(gem { copy(commands = emptyList()) }) { trip.click(PARTS[1], ClickType.SHIFT_RIGHT); trip.click(SAVE) }
        trip.changes(gem { copy(messages = listOf("<green>Shiny!</green>")) }) {
            trip.ask(ADD_MESSAGE, "<green>Shiny!</green>")
            trip.click(SAVE)
        }
        trip.changes(gem { copy(messages = listOf("<green>Shinier!</green>")) }) {
            trip.ask(PARTS[1], "<green>Shinier!</green>")
            trip.click(SAVE)
        }

        val ruby = trip.hold(byteArrayOf(1, 2, 3))
        trip.changes(gem { copy(items = items + PrizeItem(serialized = ruby)) }) { trip.click(ADD_ITEM); trip.click(SAVE) }
        val topaz = trip.hold(byteArrayOf(4, 5, 6))
        trip.changes(gem { copy(items = listOf(PrizeItem(serialized = topaz), PrizeItem(serialized = ruby))) }) {
            trip.click(PARTS[0])
            trip.click(SAVE)
        }
        trip.changes(gem { copy(items = listOf(PrizeItem(serialized = ruby))) }) {
            trip.click(PARTS[0], ClickType.SHIFT_RIGHT)
            trip.click(SAVE)
        }
        trip.changes(gem { copy(items = emptyList()) }) { trip.click(PARTS[0], ClickType.SHIFT_RIGHT); trip.click(SAVE) }
        trip.unchanged {
            trip.told("A reward needs at least one item, command, message or currency grant.") {
                trip.click(PARTS[0], ClickType.SHIFT_RIGHT)
            }
            trip.hand = trip.emptyItem()
            trip.told("Hold an item in your main hand first.") { trip.click(ADD_ITEM) }
            trip.told("Nothing to save.") { trip.click(SAVE) }
        }
        trip.changes(gem { copy(messages = listOf("<green>Shinier!</green>", "<gray>Again</gray>")) }) {
            trip.ask(ADD_MESSAGE, "<gray>Again</gray>")
            trip.click(SAVE)
        }
        trip.changes(gem { copy(messages = listOf("<gray>Again</gray>")) }) {
            trip.click(PARTS[0], ClickType.SHIFT_RIGHT)
            trip.click(SAVE)
        }
    }

    @ParameterizedTest
    @EnumSource(RoundTripCrate::class, names = ["WEIGHTED_WITH_GRANTS", "PERCENT_WITH_GRANTS"])
    fun `a reward with a currency grant keeps it through a save`(fixture: RoundTripCrate) =
        EditorRoundTrip(fixture.yaml()).use { trip ->
            trip.open(CrateEditorGui(trip.crate()))
            trip.click(REWARDS_TAB)
            trip.click(COINS_TILE)

            trip.changes(prize("coins") { copy(commands = emptyList()) }) {
                trip.click(PARTS[0], ClickType.SHIFT_RIGHT)
                trip.click(SAVE)
            }
            trip.changes(prize("coins") { copy(name = "<gold>Purse</gold>") }) {
                trip.ask(NAME, "<gold>Purse</gold>")
                trip.click(SAVE)
            }
            trip.unchanged { trip.click(PARTS[0], ClickType.SHIFT_RIGHT) }
            assertTrue(trip.reparsed().prizes.single { it.id == "coins" }.grants.isNotEmpty())
        }

    @ParameterizedTest
    @EnumSource(RoundTripCrate::class)
    fun `the chance of a reward round trips on a percent crate that allows no reward`(fixture: RoundTripCrate) =
        EditorRoundTrip(fixture.yaml(allowEmpty = true)).use { trip ->
            trip.open(RewardEditorGui(trip.crate(), "gem"))

            if (fixture.percent) {
                trip.changes(gem { copy(chance = 35.0) }) { trip.ask(CHANCE, "35"); trip.click(SAVE) }
                trip.changes(gem { copy(chance = 0.5) }) { trip.ask(CHANCE, "0.5"); trip.click(SAVE) }
            } else {
                trip.unchanged {
                    trip.told("Field not valid for current selection mode.") { trip.ask(CHANCE, "45") }
                    trip.told("Nothing to save.") { trip.click(SAVE) }
                }
            }
        }

    @ParameterizedTest
    @EnumSource(RoundTripCrate::class, names = ["PERCENT", "PERCENT_WITH_GRANTS"])
    fun `a chance that leaves the chances of a percent crate off 100 writes nothing`(fixture: RoundTripCrate) =
        EditorRoundTrip(fixture.yaml()).use { trip ->
            trip.open(RewardEditorGui(trip.crate(), "gem"))

            trip.unchanged {
                trip.ask(CHANCE, "45")
                val told = trip.sentCount()
                trip.click(SAVE)
                assertTrue(trip.said(told).any { "100" in it }, "the player is told the chances must total 100: ${trip.said(told)}")
            }
        }

    @ParameterizedTest
    @EnumSource(RoundTripCrate::class, names = ["WEIGHTED", "WEIGHTED_WITH_GRANTS"])
    fun `the tier of a reward round trips on a tiered crate`(fixture: RoundTripCrate) =
        EditorRoundTrip(fixture.yaml(tiered = true)).use { trip ->
            trip.open(RewardEditorGui(trip.crate(), "gem"))

            trip.changes(gem { copy(tier = "rare") }) { trip.ask(TIER, "rare"); trip.click(SAVE) }
            trip.changes(gem { copy(weight = 4) }) { trip.ask(WEIGHT, "4"); trip.click(SAVE) }
            trip.unchanged {
                assertEquals(listOf(TIER_INVALID), trip.refuse(TIER, ""))
                assertEquals(listOf(TIER_INVALID), trip.refuse(TIER, "mythic"))
                trip.told("Nothing to save.") { trip.click(SAVE) }
            }
        }

    @ParameterizedTest
    @EnumSource(RoundTripCrate::class, names = ["WEIGHTED", "WEIGHTED_WITH_GRANTS"])
    fun `the Tier field moves a reward out of a tier but cannot empty it, since a tier without a reward does not load`(
        fixture: RoundTripCrate,
    ) = EditorRoundTrip(fixture.yaml(tiered = true)).use { trip ->
        val rare = trip.crate().prizes.filter { it.tier == "rare" }.map { it.id }.sorted()

        for (id in rare.dropLast(1)) {
            trip.open(RewardEditorGui(trip.crate(), id))
            trip.changes(prize(id) { copy(tier = "common") }) { trip.ask(TIER, "common"); trip.click(SAVE) }
        }
        trip.open(RewardEditorGui(trip.crate(), rare.last()))
        trip.unchanged {
            trip.told("tier 'rare' has no rewards") { trip.ask(TIER, "common"); trip.click(SAVE) }
        }
    }

    @ParameterizedTest
    @EnumSource(RoundTripCrate::class)
    fun `Reload from Disk after a save of a new reward conflicts opens the reward editor on a reward the crate has`(
        fixture: RoundTripCrate,
    ) = EditorRoundTrip(fixture.yaml(allowEmpty = fixture.percent)).use { trip ->
        trip.open(CrateEditorGui(trip.crate()))
        trip.click(REWARDS_TAB)
        trip.ask(NEW_REWARD, "ruby")
        val handEdit = Files.readString(trip.crateFile).replace("\nname: Alpha\n", "\nname: Hand\n")
        Files.writeString(trip.crateFile, handEdit)

        trip.unchanged { trip.click(SAVE) }
        assertTrue(trip.menu() is EditorConflictGui, "a save over a hand edit offers the conflict choice")
        trip.click(CONFLICT_RELOAD)

        assertEquals("Hand", trip.crate().name)
        assertTrue(trip.menu() is RewardEditorGui, "the reload opens the reward editor again")
        val first = trip.crate().prizes.minOf { it.id }
        trip.changes(prize(first) { copy(name = "<red>First</red>") }) { trip.ask(NAME, "<red>First</red>"); trip.click(SAVE) }
    }

    @ParameterizedTest
    @EnumSource(RoundTripCrate::class)
    fun `a reward editor opened on a reward the crate lacks shows the first reward, and a crate with none opens its Rewards tab`(
        fixture: RoundTripCrate,
    ) = EditorRoundTrip(fixture.yaml()).use { trip ->
        val crate = trip.crate()

        assertEquals(crate.prizes.minOf { it.id }, RewardEditorDraft.fromCrate(crate, "ruby").selectedRewardId)
        assertEquals("rock", RewardEditorDraft.fromCrate(crate, "rock").selectedRewardId)
        assertTrue(RewardEditorGui.reopen(crate, "ruby") is RewardEditorGui)
        assertTrue(RewardEditorGui.reopen(crate.copy(prizes = emptyList()), "ruby") is CrateEditorGui)
    }

    @ParameterizedTest
    @EnumSource(RoundTripCrate::class)
    fun `New Reward asks for an id and saves a new reward`(fixture: RoundTripCrate) =
        EditorRoundTrip(fixture.yaml(allowEmpty = fixture.percent)).use { trip ->
            trip.open(CrateEditorGui(trip.crate()))
            trip.click(REWARDS_TAB)

            trip.unchanged {
                assertEquals(listOf("A reward id is made of letters, digits, _ and -."), trip.refuse(NEW_REWARD, "big ruby"))
                assertEquals(listOf("A reward id is made of letters, digits, _ and -."), trip.refuse(NEW_REWARD, "gems.ruby"))
                assertEquals(listOf("The crate already has a reward with that id."), trip.refuse(NEW_REWARD, "gem"))
            }
            trip.changes({ it.copy(prizes = it.prizes + created("ruby", fixture)) }) {
                trip.ask(NEW_REWARD, "ruby")
                assertTrue(trip.menu() is RewardEditorGui, "New Reward opens the reward editor")
                trip.click(SAVE)
            }
            trip.changes(prize("ruby") { copy(name = "<red>Ruby</red>") }) { trip.ask(NAME, "<red>Ruby</red>"); trip.click(SAVE) }
        }

    @ParameterizedTest
    @EnumSource(RoundTripCrate::class)
    fun `deleting a reward round trips, and Add Reward adds one in place of the last`(fixture: RoundTripCrate) =
        EditorRoundTrip(fixture.yaml(allowEmpty = fixture.percent)).use { trip ->
            trip.open(RewardEditorGui(trip.crate(), "gem"))

            trip.changes({ it.copy(prizes = it.prizes.filter { prize -> prize.id != "gem" }) }) {
                trip.click(DELETE, ClickType.SHIFT_LEFT)
                trip.click(SAVE)
            }
            trip.changes({ created("ruby", fixture).let { ruby -> it.copy(prizes = listOf(ruby)) } }) {
                repeat(trip.crate().prizes.size) { trip.click(DELETE, ClickType.SHIFT_LEFT) }
                assertEquals(listOf("A reward id is made of letters, digits, _ and -."), trip.refuse(ADD_REWARD, "big ruby"))
                trip.ask(ADD_REWARD, "ruby")
                trip.click(SAVE)
            }
        }

    /** The crate with the reward [id] changed by [change]. */
    private fun prize(id: String, change: Prize.() -> Prize): (CrateDefinition) -> CrateDefinition =
        { crate -> crate.copy(prizes = crate.prizes.map { if (it.id == id) it.change() else it }) }

    /** The crate with the reward `gem` changed by [change]. */
    private fun gem(change: Prize.() -> Prize) = prize("gem", change)

    /** The reward the reward editor creates as [id] on a crate of [fixture]. */
    private fun created(id: String, fixture: RoundTripCrate) = Prize(
        id = id,
        name = id,
        tier = null,
        weight = if (fixture.percent) 0 else 1,
        chance = if (fixture.percent) 1.0 else null,
        broadcast = false,
        broadcastMessage = "",
        items = listOf(PrizeItem(material = "CHEST")),
        commands = emptyList(),
        messages = listOf("<gray>You received $id</gray>"),
    )

    /**
     * Puts in the player's main hand an item serialized as [bytes], which decodes back to it, and gives the reference
     * the crate file writes it as.
     */
    private fun EditorRoundTrip.hold(bytes: ByteArray): String {
        val held = mockk<ItemStack>(relaxed = true) {
            every { isEmpty } returns false
            every { amount } returns 1
            every { serializeAsBytes() } returns bytes
        }
        every { held.clone() } returns held
        hand = held
        decoded[bytes.toList()] = held
        return "serialized:" + Base64.getEncoder().encodeToString(bytes)
    }

    private companion object {
        const val REWARDS_TAB = 12
        const val GEM_TILE = 27
        const val COINS_TILE = 30
        const val NEW_REWARD = 43

        const val NAME = 9
        const val TIER = 10
        const val WEIGHT = 11
        const val CHANCE = 12
        const val BROADCAST = 14
        val PARTS = (27..35).toList()
        const val ADD_ITEM = 36
        const val ADD_REWARD = 36
        const val ADD_COMMAND = 37
        const val ADD_MESSAGE = 38
        const val ADD_GRANT = 39
        const val DELETE = 43
        const val SAVE = 44
        const val CONFLICT_RELOAD = 11
        const val TIER_INVALID = "No tier of this crate has that id. Its tiers are common, rare."
    }
}
