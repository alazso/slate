package so.alaz.slate.crate

import io.mockk.every
import io.mockk.mockk
import java.time.Instant
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.display.CrateDisplayConfig
import so.alaz.slate.opening.FailureReason

class CrateEligibilityServiceTest {
    @Test
    fun `hidden crate is excluded from list visibility`() {
        val service = CrateEligibilityService()
        val sender = mockk<CommandSender>(relaxed = true)
        val crate = testCrate().copy(lifecycle = CrateLifecycleConfig(state = CrateState.HIDDEN))
        assertEquals(CrateVisibility.HIDDEN, service.visibilityFor(sender, crate))
    }

    @Test
    fun `seasonal crate is hidden outside window`() {
        val now = Instant.parse("2026-12-05T00:00:00Z")
        val service = CrateEligibilityService(clock = { now })
        val sender = mockk<CommandSender>(relaxed = true)
        val crate = testCrate().copy(
            lifecycle = CrateLifecycleConfig(
                state = CrateState.SEASONAL,
                seasonalWindows = listOf(
                    SeasonalWindow(
                        startsAt = Instant.parse("2026-11-01T00:00:00Z"),
                        endsAt = Instant.parse("2026-11-02T00:00:00Z"),
                    ),
                ),
            ),
        )
        assertEquals(CrateVisibility.HIDDEN, service.visibilityFor(sender, crate))
    }

    @Test
    fun `open is blocked when region requirement exists and worldguard unavailable`() {
        val player = mockk<Player>(relaxed = true)
        val world = mockk<World>(relaxed = true)
        every { world.environment } returns World.Environment.NORMAL
        every { player.world } returns world
        every { player.hasPermission(any<String>()) } returns true
        val crate = testCrate().copy(
            requirements = CrateRequirements(
                regions = CrateRegionRequirements(allow = setOf("spawn")),
            ),
        )
        val service = CrateEligibilityService(regionAccessService = NoopRegionAccessService)
        val eligibility = service.canOpen(player, crate)
        assertFalse(eligibility.allowed)
        assertEquals(FailureReason.WORLDGUARD_UNAVAILABLE, eligibility.failureReason)
    }

    @Test
    fun `open is blocked with worldguard unavailable when the region plugin is disabled`() {
        val service = CrateEligibilityService(regionAccessService = FixedRegions(available = false, "spawn"))
        val eligibility = service.canOpen(regionPlayer(), regionCrate(allow = setOf("spawn")))
        assertFalse(eligibility.allowed)
        assertEquals(FailureReason.WORLDGUARD_UNAVAILABLE, eligibility.failureReason)
    }

    @Test
    fun `open is allowed inside an allowed region whatever the case of its id`() {
        val service = CrateEligibilityService(regionAccessService = FixedRegions(available = true, "Spawn"))
        assertTrue(service.canOpen(regionPlayer(), regionCrate(allow = setOf("SPAWN"))).allowed)
    }

    @Test
    fun `allowed region matches an id lowered in a turkish locale`() {
        val service = CrateEligibilityService(regionAccessService = FixedRegions(available = true, "\u0131nferno"))
        assertTrue(service.canOpen(regionPlayer(), regionCrate(allow = setOf("Inferno"))).allowed)
    }

    @Test
    fun `open is refused outside every allowed region`() {
        val service = CrateEligibilityService(regionAccessService = FixedRegions(available = true, "market"))
        val eligibility = service.canOpen(regionPlayer(), regionCrate(allow = setOf("spawn")))
        assertFalse(eligibility.allowed)
        assertEquals(FailureReason.REGION_RESTRICTED, eligibility.failureReason)
    }

    @Test
    fun `open is refused inside a denied region`() {
        val service = CrateEligibilityService(regionAccessService = FixedRegions(available = true, "spawn", "PvP"))
        val eligibility = service.canOpen(regionPlayer(), regionCrate(allow = setOf("spawn"), deny = setOf("pvp")))
        assertFalse(eligibility.allowed)
        assertEquals(FailureReason.REGION_RESTRICTED, eligibility.failureReason)
    }

    @Test
    fun `open is allowed outside every denied region`() {
        val service = CrateEligibilityService(regionAccessService = FixedRegions(available = true))
        assertTrue(service.canOpen(regionPlayer(), regionCrate(deny = setOf("pvp"))).allowed)
    }

    @Test
    fun `crate without region lists opens while worldguard is unavailable`() {
        val service = CrateEligibilityService(regionAccessService = FixedRegions(available = false))
        assertTrue(service.canOpen(regionPlayer(), testCrate()).allowed)
    }

    @Test
    fun `preview requires additive preview permission`() {
        val sender = mockk<CommandSender>(relaxed = true)
        every { sender.hasPermission("slate.crate.demo.preview") } returns false
        val crate = testCrate().copy(
            requirements = CrateRequirements(
                permissions = CratePermissionRequirements(preview = setOf("slate.crate.demo.preview")),
            ),
        )
        val service = CrateEligibilityService()
        val eligibility = service.canPreview(sender, crate)
        assertFalse(eligibility.allowed)
        assertEquals(FailureReason.MISSING_PERMISSION, eligibility.failureReason)
    }

    @Test
    fun `open succeeds with default active crate`() {
        val player = mockk<Player>(relaxed = true)
        val world = mockk<World>(relaxed = true)
        every { world.environment } returns World.Environment.NORMAL
        every { player.world } returns world
        every { player.hasPermission(any<String>()) } returns true
        val service = CrateEligibilityService()
        val eligibility = service.canOpen(player, testCrate())
        assertTrue(eligibility.allowed)
    }

    private class FixedRegions(override val available: Boolean, vararg ids: String) : RegionAccessService {
        private val ids = ids.toList()

        override fun regionsAt(location: Location): List<String> = if (available) ids else emptyList()
    }

    private fun regionPlayer(): Player {
        val player = mockk<Player>(relaxed = true)
        val world = mockk<World>(relaxed = true)
        every { world.environment } returns World.Environment.NORMAL
        every { player.world } returns world
        every { player.location } returns Location(world, 0.0, 64.0, 0.0)
        every { player.hasPermission(any<String>()) } returns true
        return player
    }

    private fun regionCrate(allow: Set<String> = emptySet(), deny: Set<String> = emptySet()): CrateDefinition =
        testCrate().copy(requirements = CrateRequirements(regions = CrateRegionRequirements(allow = allow, deny = deny)))

    private fun testCrate(): CrateDefinition = CrateDefinition(
        id = "demo",
        name = "Demo",
        keyDefinition = KeyDefinition(
            name = "Key",
            lore = emptyList(),
            material = Material.TRIPWIRE_HOOK,
            customModelData = emptyList(),
            customItemId = null,
            provider = KeyProvider.Vanilla,
            providerItemId = null,
            glowing = false,
        ),
        prizes = emptyList(),
        display = CrateDisplayConfig(),
    )
}

