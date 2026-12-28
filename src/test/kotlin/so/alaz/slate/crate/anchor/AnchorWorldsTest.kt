package so.alaz.slate.crate.anchor

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.test.runTest
import org.bukkit.Bukkit
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.ThreadTag

class AnchorWorldsTest {
    @TempDir
    lateinit var container: Path

    private val dispatcher = FakeDispatcher()

    @AfterEach
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `only a world that is not loaded and has no folder is missing`() = runTest {
        val level = Files.createDirectories(container.resolve("world"))
        Files.createDirectories(level.resolve("dimensions/minecraft/arena"))
        loaded("minecraft:overworld", "minecraft:slime_world")
        val worlds = AnchorWorlds(dispatcher, WorldFolders(container, level))

        val missing = worlds.missing(
            listOf("minecraft:overworld", "minecraft:slime_world", "minecraft:arena", "minecraft:old_spawn", "minecraft:event"),
        )

        assertEquals(listOf("minecraft:event", "minecraft:old_spawn"), missing.toList())
        assertEquals(listOf(ThreadTag.GLOBAL), dispatcher.tags())
    }

    @Test
    fun `no world is read for no keys`() = runTest {
        val level = Files.createDirectories(container.resolve("world"))
        val worlds = AnchorWorlds(dispatcher, WorldFolders(container, level))

        assertEquals(emptySet<String>(), worlds.missing(emptyList()))
        assertEquals(emptyList<ThreadTag>(), dispatcher.tags())
    }

    @Test
    fun `the missing line counts the anchors in each missing world`() {
        val anchors = listOf(
            CrateAnchor("gold", "minecraft:old_spawn", 0, 64, 0),
            CrateAnchor("vote", "minecraft:old_spawn", 4, 64, 0),
            CrateAnchor("gold", "minecraft:event", 0, 70, 0),
            CrateAnchor("gold", "minecraft:arena", 0, 64, 0),
        )

        assertEquals(
            "3 crate anchor(s) are in worlds that have no folder on this server: minecraft:event (1), " +
                "minecraft:old_spawn (2). They stay stored for a server that shares the database, and their crates " +
                "open and show their holograms here once a world of that key loads",
            AnchorWorlds.missingLine(anchors, setOf("minecraft:old_spawn", "minecraft:event")),
        )
        assertNull(AnchorWorlds.missingLine(anchors, emptySet()))
    }

    /** Makes [Bukkit.getWorlds] give one loaded world for each of [keys]. */
    private fun loaded(vararg keys: String) {
        mockkStatic(Bukkit::class)
        val worlds = keys.map { key ->
            val world = mockk<World>()
            every { world.key } returns checkNotNull(NamespacedKey.fromString(key))
            world
        }
        every { Bukkit.getWorlds() } returns worlds
    }
}
