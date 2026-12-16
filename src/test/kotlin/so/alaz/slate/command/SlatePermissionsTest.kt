package so.alaz.slate.command

import io.mockk.every
import io.mockk.mockk
import org.bukkit.permissions.Permissible
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SlatePermissionsTest {
    @Test
    fun `a player without a permission plugin may open and preview every crate`() {
        val player = permissible(emptyMap())
        assertTrue(SlatePermissions.mayOpenCrate(player, "demo"))
        assertTrue(SlatePermissions.mayPreviewCrate(player, "demo"))
    }

    @Test
    fun `a per-crate node set to false refuses that crate only`() {
        val player = permissible(mapOf("slate.open.vip" to false, "slate.preview.vip" to false))
        assertFalse(SlatePermissions.mayOpenCrate(player, "vip"))
        assertFalse(SlatePermissions.mayPreviewCrate(player, "vip"))
        assertTrue(SlatePermissions.mayOpenCrate(player, "demo"))
        assertTrue(SlatePermissions.mayPreviewCrate(player, "demo"))
    }

    @Test
    fun `a per-crate node set to true grants that crate`() {
        val player = permissible(mapOf("slate.open.vip" to true, "slate.preview.vip" to true))
        assertTrue(SlatePermissions.mayOpenCrate(player, "vip"))
        assertTrue(SlatePermissions.mayPreviewCrate(player, "vip"))
    }

    /** A permissible whose set nodes are [set]; an unset node is refused, as an unregistered node is for a non-operator. */
    private fun permissible(set: Map<String, Boolean>): Permissible {
        val permissible = mockk<Permissible>()
        every { permissible.isPermissionSet(any<String>()) } answers { firstArg<String>() in set }
        every { permissible.hasPermission(any<String>()) } answers { set[firstArg<String>()] ?: false }
        return permissible
    }
}
