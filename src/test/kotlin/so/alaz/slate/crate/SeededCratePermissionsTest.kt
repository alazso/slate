package so.alaz.slate.crate

import io.mockk.every
import io.mockk.mockk
import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.Logger
import kotlin.io.path.copyTo
import kotlin.io.path.extension
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.permissions.PermissionDefault
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig

class SeededCratePermissionsTest {
    private val tempDir = Files.createTempDirectory("slate-seeded-crate-permissions-test")

    @AfterEach
    fun tearDown() {
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `a non-operator without a permission plugin lists, previews and opens every seeded crate`() {
        val crates = loadSeededCrates()
        assertEquals(SEEDED_CRATE_FILES.size, crates.size)
        val player = nonOperator(defaultGrantedNodes())
        val service = CrateEligibilityService()
        crates.forEach { crate ->
            assertEquals(CrateVisibility.VISIBLE, service.visibilityFor(player, crate), "${crate.id} visibility")
            assertTrue(SlatePermissions.mayPreviewCrate(player, crate.id), "${crate.id} preview node")
            assertEquals(CrateOpenEligibility(true), service.canPreview(player, crate), "${crate.id} preview")
            assertEquals(CrateOpenEligibility(true), service.canOpen(player, crate), "${crate.id} open")
        }
    }

    private fun loadSeededCrates(): Collection<CrateDefinition> {
        val cratesDir = Files.createDirectories(tempDir.resolve("crates"))
        SEEDED_CRATE_FILES.forEach { it.copyTo(cratesDir.resolve(it.name)) }
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        val summary = manager.reload()
        assertEquals(0, summary.cratesFailed, "seeded crates that failed to load")
        return manager.all()
    }

    /** The nodes `paper-plugin.yml` grants to every player by default. */
    private fun defaultGrantedNodes(): Set<String> {
        val descriptor: Map<String, Any?> = Yaml().load(DESCRIPTOR.readText())
        val permissions = descriptor["permissions"] as Map<*, *>
        return permissions.entries
            .filter { (_, body) -> PermissionDefault.getByName((body as Map<*, *>)["default"].toString()) == PermissionDefault.TRUE }
            .map { (name, _) -> name as String }
            .toSet()
    }

    /**
     * A non-operator in the overworld on a server without a permission plugin: no node is set, and a node is held
     * only when the descriptor grants it to every player.
     */
    private fun nonOperator(granted: Set<String>): Player {
        val world = mockk<World>(relaxed = true)
        every { world.environment } returns World.Environment.NORMAL
        val player = mockk<Player>(relaxed = true)
        every { player.world } returns world
        every { player.location } returns Location(world, 0.0, 64.0, 0.0)
        every { player.isOp } returns false
        every { player.isPermissionSet(any<String>()) } returns false
        every { player.hasPermission(any<String>()) } answers { firstArg<String>() in granted }
        return player
    }

    private companion object {
        val DESCRIPTOR: Path = Path.of("src", "main", "resources", "paper-plugin.yml")
        val SEEDED_CRATE_FILES: List<Path> = Path.of("src", "main", "resources", "crates")
            .listDirectoryEntries()
            .filter { it.extension == "yml" }
    }
}
