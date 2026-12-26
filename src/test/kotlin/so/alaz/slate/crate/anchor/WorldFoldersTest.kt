package so.alaz.slate.crate.anchor

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WorldFoldersTest {
    @TempDir
    lateinit var root: Path

    private val container: Path get() = root.resolve("server")
    private val level: Path get() = container.resolve("world")

    private fun folders(): WorldFolders {
        Files.createDirectories(level)
        return WorldFolders(container, level)
    }

    @Test
    fun `a world kept as a dimension of the level directory has a folder`() {
        val folders = folders()
        Files.createDirectories(level.resolve("dimensions/minecraft/arena"))
        Files.createDirectories(level.resolve("dimensions/myplugin/events/summer"))

        assertTrue(folders.exists("minecraft:arena"))
        assertTrue(folders.exists("myplugin:events/summer"))
    }

    @Test
    fun `a world with no folder anywhere has none`() {
        val folders = folders()

        assertFalse(folders.exists("minecraft:arena"))
        assertFalse(folders.exists("myplugin:arena"))
    }

    @Test
    fun `a folder of the container that Paper has not moved yet is the folder of the world its name keys`() {
        val folders = folders()
        Files.createDirectories(container.resolve("Spawn Hub"))
        Files.createDirectories(container.resolve("myplugin_arena"))

        assertTrue(folders.exists("minecraft:spawn_hub"))
        assertTrue(folders.exists("myplugin:arena"))
        assertFalse(folders.exists("minecraft:myplugin_arena_two"))
    }

    @Test
    fun `the folders of the main worlds belong to the overworld, the nether and the end`() {
        val folders = folders()
        Files.createDirectories(container.resolve("world_nether"))
        Files.createDirectories(container.resolve("world_the_end"))

        assertTrue(folders.exists("minecraft:overworld"))
        assertTrue(folders.exists("minecraft:the_nether"))
        assertTrue(folders.exists("minecraft:the_end"))
        assertFalse(folders.exists("minecraft:world"))
        assertFalse(folders.exists("minecraft:world_nether"))
    }

    @Test
    fun `a file is not a folder`() {
        val folders = folders()
        Files.createDirectories(level.resolve("dimensions/minecraft"))
        Files.writeString(level.resolve("dimensions/minecraft/arena"), "")
        Files.writeString(container.resolve("lobby"), "")

        assertFalse(folders.exists("minecraft:arena"))
        assertFalse(folders.exists("minecraft:lobby"))
    }

    @Test
    fun `a key that does not parse has no folder`() {
        val folders = folders()
        Files.createDirectories(container.resolve("Arena"))

        assertFalse(folders.exists("minecraft:Arena"))
        assertFalse(folders.exists("not a key"))
        assertFalse(folders.exists("a:b:c"))
    }

    @Test
    fun `a key whose path leads out of the container has no folder`() {
        val folders = folders()
        Files.createDirectories(root.resolve("outside"))

        assertFalse(folders.exists("minecraft:../../../../outside"))
    }

    @Test
    fun `the keys with a folder are given from a list`() {
        val folders = folders()
        Files.createDirectories(level.resolve("dimensions/minecraft/arena"))
        Files.createDirectories(container.resolve("lobby"))

        assertEquals(
            setOf("minecraft:arena", "minecraft:lobby"),
            folders.withFolders(listOf("minecraft:arena", "minecraft:lobby", "minecraft:gone")),
        )
    }

    @Test
    fun `a container that does not exist holds no folder`() {
        val folders = WorldFolders(root.resolve("absent"), root.resolve("absent/world"))

        assertFalse(folders.exists("minecraft:overworld"))
        assertFalse(folders.exists("minecraft:arena"))
    }
}
