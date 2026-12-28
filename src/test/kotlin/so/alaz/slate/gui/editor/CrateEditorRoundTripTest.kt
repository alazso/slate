package so.alaz.slate.gui.editor

import java.math.BigDecimal
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import org.bukkit.event.inventory.ClickType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import so.alaz.slate.crate.CrateAnimationConfig
import so.alaz.slate.crate.CrateCost
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateInteractionConfig
import so.alaz.slate.crate.CrateLeftClickAction
import so.alaz.slate.crate.CratePermissionRequirements
import so.alaz.slate.crate.CrateRegionRequirements
import so.alaz.slate.crate.CrateState

/**
 * Each field of the General, Costs, Animation and Eligibility tabs of the crate editor, set through its tile and the
 * answer to its ask, writes the crate file, and the file is parsed back to the crate before the change with only that
 * field changed. Runs on weighted and percent crates, each with and without a reward that gives a currency grant.
 */
class CrateEditorRoundTripTest {
    @ParameterizedTest
    @EnumSource(RoundTripCrate::class)
    fun `each General tab field round trips`(fixture: RoundTripCrate) = EditorRoundTrip(fixture.yaml()).use { trip ->
        trip.open(CrateEditorGui(trip.crate()))

        trip.changes({ it.copy(name = "<gold>Shiny</gold>", display = it.display.copy(crateName = "<gold>Shiny</gold>")) }) {
            trip.ask(NAME, "<gold>Shiny</gold>")
        }
        trip.changes({ it.copy(requiredKeys = 3) }) { trip.ask(REQUIRED_KEYS, "3") }
        trip.changes({ it.copy(cooldown = 90.seconds) }) { trip.ask(COOLDOWN, "90s") }
        trip.changes({ it.copy(cooldown = 2.hours) }) { trip.ask(COOLDOWN, "2h") }
        trip.changes({ it.copy(maxPulls = 40) }) { trip.ask(MAX_PULLS, "40") }
        trip.changes({ it.copy(allowedWorlds = NETHER_AND_LOBBY) }) { trip.ask(ALLOWED_WORLDS, "world_nether, lobby") }
        trip.changes({ it.copy(allowedWorlds = emptySet()) }) { trip.ask(ALLOWED_WORLDS, "") }
        trip.changes({ it.copy(interaction = CrateInteractionConfig(CrateLeftClickAction.OPEN_PREVIEW)) }) {
            trip.click(LEFT_CLICK)
        }
        trip.changes({ it.copy(interaction = CrateInteractionConfig(CrateLeftClickAction.NONE)) }) { trip.click(LEFT_CLICK) }
        trip.changes({ it.inState(CrateState.DISABLED) }) { trip.click(STATUS) }
        trip.changes({ it.inState(CrateState.HIDDEN) }) { trip.click(STATUS) }
        trip.changes({ it.inState(CrateState.ARCHIVED) }) { trip.click(STATUS) }
        trip.unchanged {
            trip.told(ARCHIVED_REFUSED) { trip.ask(REQUIRED_KEYS, "4") }
            trip.told(ARCHIVED_REFUSED) { trip.click(LEFT_CLICK) }
        }
        trip.changes({ it.inState(CrateState.ACTIVE) }) { trip.click(STATUS) }
        trip.changes({ it.copy(requiredKeys = 4) }) { trip.ask(REQUIRED_KEYS, "4") }
    }

    @ParameterizedTest
    @EnumSource(RoundTripCrate::class)
    fun `each Costs tab field round trips`(fixture: RoundTripCrate) = EditorRoundTrip(fixture.yaml()).use { trip ->
        trip.open(CrateEditorGui(trip.crate()))
        trip.click(COSTS_TAB)

        trip.changes({ it.copy(costs = it.costs + cost("12.5", 1)) }) { trip.ask(ADD_COST, "12.50") }
        trip.changes({ it.copy(costs = listOf(it.costs[0], cost("7.25", 1))) }) { trip.ask(COST_TILES[1], "7.25") }
        trip.unchanged {
            assertEquals(listOf(AMOUNT_INVALID), trip.refuse(ADD_COST, "0"))
            assertEquals(listOf(AMOUNT_INVALID), trip.refuse(COST_TILES[0], "free"))
        }
        trip.changes({ it.copy(costs = listOf(cost("7.25", 0))) }) { trip.click(COST_TILES[0], ClickType.SHIFT_RIGHT) }
        trip.changes({ it.copy(costs = emptyList()) }) { trip.click(COST_TILES[0], ClickType.SHIFT_RIGHT) }
        trip.changes({ it.copy(costs = listOf(cost("3", 0))) }) { trip.ask(ADD_COST, "3") }
    }

    @ParameterizedTest
    @EnumSource(RoundTripCrate::class)
    fun `each Animation tab field round trips`(fixture: RoundTripCrate) = EditorRoundTrip(fixture.yaml()).use { trip ->
        trip.open(CrateEditorGui(trip.crate()))
        trip.click(ANIMATION_TAB)

        trip.changes(animation { copy(enabled = true) }) { trip.click(ANIMATION_ENABLED) }
        for (template in CrateAnimationConfig.TEMPLATES.drop(1) + CrateAnimationConfig.TEMPLATES.first()) {
            trip.changes(animation { copy(template = template) }) { trip.click(TEMPLATE) }
        }
        trip.changes(animation { copy(durationTicks = 120) }) { trip.ask(DURATION, "120") }
        trip.changes(animation { copy(tickInterval = 2) }) { trip.ask(TICK_INTERVAL, "2") }
        trip.changes(animation { copy(spinSpeedMultiplier = 1.5) }) { trip.ask(SPIN_SPEED, "1.5") }
        trip.changes(animation { copy(decoyCount = 12) }) { trip.ask(DECOYS, "12") }
        trip.changes(animation { copy(revealTailTicks = 9) }) { trip.ask(REVEAL_TAIL, "9") }
        trip.changes(animation { copy(skipPermission = "vip.skip") }) { trip.ask(SKIP_PERMISSION, "vip.skip") }
        trip.changes(animation { copy(soundTick = "BLOCK_NOTE_BLOCK_HAT") }) { trip.ask(SOUND_TICK, "BLOCK_NOTE_BLOCK_HAT") }
        trip.changes(animation { copy(soundTickVolume = 0.8f) }) { trip.ask(TICK_VOLUME, "0.8") }
        trip.changes(animation { copy(soundTickPitch = 1.25f) }) { trip.ask(TICK_PITCH, "1.25") }
        trip.changes(animation { copy(soundTickPitchRise = -0.5f) }) { trip.ask(TICK_PITCH_RISE, "-0.5") }
        trip.changes(animation { copy(soundReveal = "UI_TOAST_CHALLENGE_COMPLETE") }) {
            trip.ask(SOUND_REVEAL, "UI_TOAST_CHALLENGE_COMPLETE")
        }
        trip.changes(animation { copy(soundRevealVolume = 0.6f) }) { trip.ask(REVEAL_VOLUME, "0.6") }
        trip.changes(animation { copy(soundRevealPitch = 1.75f) }) { trip.ask(REVEAL_PITCH, "1.75") }
        trip.changes(animation { copy(soundTick = null) }) { trip.ask(SOUND_TICK, "") }
        trip.changes(animation { copy(soundReveal = null) }) { trip.ask(SOUND_REVEAL, "") }
        trip.changes(animation { copy(enabled = false) }) { trip.click(ANIMATION_ENABLED) }
        trip.unchanged {
            assertEquals(listOf("Unknown sound: NOT_A_SOUND."), trip.refuse(SOUND_TICK, "NOT_A_SOUND"))
            assertEquals(listOf("Unknown sound: ui_button_click."), trip.refuse(SOUND_REVEAL, "ui_button_click"))
            trip.refuse(DURATION, "long")
            trip.refuse(TICK_INTERVAL, "often")
            trip.refuse(SPIN_SPEED, "fast")
            trip.refuse(DECOYS, "many")
            trip.refuse(REVEAL_TAIL, "0")
            trip.refuse(SKIP_PERMISSION, "vip skip")
            trip.refuse(TICK_VOLUME, "-0.1")
            trip.refuse(TICK_PITCH, "2.1")
            trip.refuse(TICK_PITCH_RISE, "1.6")
            trip.refuse(REVEAL_VOLUME, "loud")
            trip.refuse(REVEAL_PITCH, "0.4")
        }
    }

    @ParameterizedTest
    @EnumSource(RoundTripCrate::class)
    fun `each Eligibility tab field round trips`(fixture: RoundTripCrate) = EditorRoundTrip(fixture.yaml()).use { trip ->
        trip.open(CrateEditorGui(trip.crate()))
        trip.click(ELIGIBILITY_TAB)

        trip.changes(permissions { copy(open = setOf("crates.open", "vip")) }) { trip.ask(OPEN_PERMISSIONS, "crates.open, vip") }
        trip.changes(permissions { copy(preview = setOf("crates.preview")) }) { trip.ask(PREVIEW_PERMISSIONS, "crates.preview") }
        trip.changes(permissions { copy(list = setOf("crates.list", "staff")) }) { trip.ask(LIST_PERMISSIONS, "crates.list, staff") }
        trip.changes(regions { copy(allow = setOf("spawn", "market")) }) { trip.ask(ALLOWED_REGIONS, "spawn, market") }
        trip.changes(regions { copy(deny = setOf("arena")) }) { trip.ask(DENIED_REGIONS, "arena") }
        trip.changes(regions { copy(requireWorldGuard = true) }) { trip.click(REQUIRE_WORLDGUARD) }
        trip.changes(permissions { copy(open = emptySet()) }) { trip.ask(OPEN_PERMISSIONS, "") }
        trip.changes(regions { copy(deny = emptySet()) }) { trip.ask(DENIED_REGIONS, "") }
        trip.changes(regions { copy(requireWorldGuard = false) }) { trip.click(REQUIRE_WORLDGUARD) }
    }

    @ParameterizedTest
    @EnumSource(RoundTripCrate::class)
    fun `the Preview and Info tabs and the Saved tile write nothing`(fixture: RoundTripCrate) =
        EditorRoundTrip(fixture.yaml()).use { trip ->
            val before = trip.reparsed()
            trip.open(CrateEditorGui(trip.crate()))

            trip.unchanged {
                trip.click(PREVIEW_TAB)
                (27..31).forEach(trip::click)
                trip.click(HEADER)
                ((27..34) + 40).forEach(trip::click)
                trip.click(SAVED)
            }
            assertEquals(before, trip.reparsed())
            assertEquals(before, trip.crate())
        }

    private fun CrateDefinition.inState(state: CrateState) = copy(lifecycle = lifecycle.copy(state = state))

    /** The crate with its animation changed by [change]. */
    private fun animation(change: CrateAnimationConfig.() -> CrateAnimationConfig): (CrateDefinition) -> CrateDefinition =
        { it.copy(animation = requireNotNull(it.animation).change()) }

    /** The crate with the permissions of its requirements changed by [change]. */
    private fun permissions(
        change: CratePermissionRequirements.() -> CratePermissionRequirements,
    ): (CrateDefinition) -> CrateDefinition =
        { it.copy(requirements = it.requirements.copy(permissions = it.requirements.permissions.change())) }

    /** The crate with the regions of its requirements changed by [change]. */
    private fun regions(change: CrateRegionRequirements.() -> CrateRegionRequirements): (CrateDefinition) -> CrateDefinition =
        { it.copy(requirements = it.requirements.copy(regions = it.requirements.regions.change())) }

    /** The currency cost of [amount] at [index] of the crate's costs. */
    private fun cost(amount: String, index: Int) = CrateCost.CurrencyCost(BigDecimal(amount), "costs[$index].amount")

    private companion object {
        const val NAME = 27
        const val STATUS = 28
        const val REQUIRED_KEYS = 29
        const val COOLDOWN = 30
        const val MAX_PULLS = 31
        const val ALLOWED_WORLDS = 32
        const val LEFT_CLICK = 33
        const val ARCHIVED_REFUSED = "Archived crates are immutable."

        const val HEADER = 4
        const val COSTS_TAB = 13
        const val ANIMATION_TAB = 15
        const val ELIGIBILITY_TAB = 16
        const val PREVIEW_TAB = 17
        const val SAVED = 48

        const val ADD_COST = 43
        val COST_TILES = listOf(27, 28, 29)
        const val AMOUNT_INVALID = "Enter an amount of money above 0, such as 12.50."

        const val ANIMATION_ENABLED = 27
        const val TEMPLATE = 28
        const val DURATION = 29
        const val TICK_INTERVAL = 30
        const val SPIN_SPEED = 31
        const val DECOYS = 32
        const val REVEAL_TAIL = 33
        const val SKIP_PERMISSION = 34
        const val SOUND_TICK = 36
        const val TICK_VOLUME = 37
        const val TICK_PITCH = 38
        const val TICK_PITCH_RISE = 39
        const val SOUND_REVEAL = 41
        const val REVEAL_VOLUME = 42
        const val REVEAL_PITCH = 43

        const val OPEN_PERMISSIONS = 27
        const val PREVIEW_PERMISSIONS = 28
        const val LIST_PERMISSIONS = 29
        const val ALLOWED_REGIONS = 30
        const val DENIED_REGIONS = 31
        const val REQUIRE_WORLDGUARD = 32

        /** The allowed worlds `world_nether, lobby` is parsed to, each world name with its `minecraft:` aliases. */
        val NETHER_AND_LOBBY = setOf(
            "world_nether",
            "minecraft:world_nether",
            "minecraft:the_nether",
            "lobby",
            "minecraft:lobby",
        )
    }
}
