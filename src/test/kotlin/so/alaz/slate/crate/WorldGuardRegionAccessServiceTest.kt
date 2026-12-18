package so.alaz.slate.crate

import org.bukkit.Location
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.taffy.hooks.Detected
import so.alaz.taffy.hooks.HookState
import so.alaz.taffy.hooks.HookStatus
import so.alaz.taffy.hooks.RegionProvider

class WorldGuardRegionAccessServiceTest {
    private val location = Location(null, 1.0, 64.0, 1.0)

    @Test
    fun `nothing is available before detection`() {
        val regions = WorldGuardRegionAccessService()
        assertFalse(regions.available)
        assertEquals(emptyList<String>(), regions.regionsAt(location))
        assertNull(regions.status())
    }

    @Test
    fun `lookups reach an enabled provider`() {
        val provider = FakeProvider(enabled = true, listOf("Spawn"))
        val regions = WorldGuardRegionAccessService()
        regions.hold(Detected(HookStatus("WorldGuard", HookState.ON, "7.0.20", null), provider))
        assertTrue(regions.available)
        assertEquals(listOf("Spawn"), regions.regionsAt(location))
        assertEquals("WorldGuard on", regions.status()?.line())
    }

    @Test
    fun `a disabled provider is not available`() {
        val provider = FakeProvider(enabled = false, listOf("Spawn"))
        val regions = WorldGuardRegionAccessService()
        regions.hold(Detected(HookStatus("WorldGuard", HookState.ON, "7.0.20", null), provider))
        assertFalse(regions.available)
        assertEquals(emptyList<String>(), regions.regionsAt(location))
    }

    @Test
    fun `a detection without a provider is not available and its line gives the reason`() {
        val reason = "WorldGuard is installed, but this plugin cannot see WorldEdit."
        val regions = WorldGuardRegionAccessService()
        regions.hold(Detected(HookStatus("WorldGuard", HookState.NOT_VISIBLE, "7.0.20", reason), null))
        assertFalse(regions.available)
        assertEquals(emptyList<String>(), regions.regionsAt(location))
        assertEquals("WorldGuard 7.0.20 not visible to this plugin. $reason", regions.status()?.line())
    }

    private class FakeProvider(private val enabled: Boolean, private val ids: List<String>) : RegionProvider {
        override fun available(): Boolean = enabled

        override fun regionsAt(location: Location): List<String> = if (enabled) ids else emptyList()
    }
}
