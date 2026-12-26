package so.alaz.slate

import com.mojang.brigadier.tree.CommandNode
import io.mockk.every
import io.mockk.mockk
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.plugin.loader.PluginLoader
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import kotlin.io.path.extension
import kotlin.io.path.readText
import kotlin.streams.asSequence
import org.bukkit.command.CommandSender
import org.bukkit.permissions.PermissionDefault
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.command.sub.CratesCommand
import so.alaz.slate.command.sub.PlayerKeysCommand

class PaperPluginDescriptorTest {
    private val source: String = DESCRIPTOR.readText()
    private val descriptor: Map<String, Any?> = Yaml().load(source)

    @Test
    fun `names the plugin classes and the API version`() {
        assertEquals("Slate", descriptor["name"])
        assertEquals("\${version}", descriptor["version"])
        assertEquals("26.1", descriptor["api-version"])
        assertEquals(listOf("Alazso"), descriptor["authors"])
        listOf("main", "bootstrapper", "loader").forEach { key ->
            val className = descriptor[key] as String
            assertNotNull(Class.forName(className, false, javaClass.classLoader), "$key class $className")
        }
    }

    @Test
    fun `loader is a Paper plugin loader`() {
        val loader = Class.forName(descriptor["loader"] as String, false, javaClass.classLoader)
        assertTrue(PluginLoader::class.java.isAssignableFrom(loader), "${loader.name} implements PluginLoader")
    }

    @Test
    fun `writes every literal dollar sign escaped for Gradle expansion`() {
        val unescaped = Regex("""(?<!\\)\$(?!\{version})""").findAll(source)
            .map { match -> source.substring(0, match.range.first).count { it == '\n' } + 1 }
            .toList()
        assertTrue(unescaped.isEmpty(), "Unescaped dollar sign on lines $unescaped")
    }

    @Test
    fun `packaged descriptor carries the project version`() {
        val packaged = checkNotNull(javaClass.classLoader.getResourceAsStream("paper-plugin.yml")) {
            "Missing processed paper-plugin.yml on the test classpath"
        }.bufferedReader().use { Yaml().load<Map<String, Any?>>(it) }
        val properties = Properties().apply {
            Files.newBufferedReader(GRADLE_PROPERTIES).use { load(it) }
        }
        assertEquals(properties.getProperty("version"), packaged["version"].toString())
    }

    @Test
    fun `declares every integration Slate probes as an optional dependency loaded before Slate`() {
        val dependencies = section(section(descriptor, "dependencies"), "server")
        val probed = INTEGRATIONS + probedPluginNames()
        val missing = probed - dependencies.keys
        assertTrue(missing.isEmpty(), "Integrations missing from dependencies.server: $missing")
        dependencies.forEach { (name, value) ->
            val entry = value as Map<*, *>
            assertEquals("BEFORE", entry["load"], "$name load")
            assertEquals(false, entry["required"], "$name required")
            assertEquals(true, entry["join-classpath"], "$name join-classpath")
        }
    }

    @Test
    fun `every child of a wildcard permission is a declared node`() {
        val permissions = permissions()
        permissions.filterKeys { it.endsWith(".*") }.forEach { (wildcard, body) ->
            val children = children(body)
            assertTrue(children.isNotEmpty(), "$wildcard has no children")
            val undeclared = children.keys - permissions.keys
            assertTrue(undeclared.isEmpty(), "$wildcard has undeclared children $undeclared")
            children.forEach { (child, granted) -> assertEquals(true, granted, "$wildcard child $child") }
        }
    }

    @Test
    fun `every wildcard reaches every node under its prefix except the animation skip`() {
        val permissions = permissions()
        permissions.keys.filter { it.endsWith(".*") }.forEach { wildcard ->
            val prefix = wildcard.removeSuffix("*")
            val expected = permissions.keys
                .filter { it.startsWith(prefix) && it != wildcard && it != SlatePermissions.ANIMATION_SKIP }
                .toSet()
            assertEquals(expected, reachable(wildcard, permissions), wildcard)
        }
    }

    @Test
    fun `declares every permission node Slate checks with a description and a default`() {
        val permissions = permissions()
        val leaves = permissions.keys.filterNot { it.endsWith(".*") }.toSet()
        assertEquals(slatePermissionNodes(), leaves)
        permissions.forEach { (name, body) ->
            val entry = body as Map<*, *>
            assertTrue((entry["description"] as? String)?.isNotBlank() == true, "$name description")
            assertNotNull(PermissionDefault.getByName(entry["default"].toString()), "$name default")
        }
        val skip = permissions.getValue(SlatePermissions.ANIMATION_SKIP) as Map<*, *>
        assertEquals(PermissionDefault.FALSE, PermissionDefault.getByName(skip["default"].toString()))
    }

    @Test
    fun `player nodes default to everyone, the animation skip to no one and every other node to operators`() {
        val expected = permissions().keys.associateWith { name ->
            when (name) {
                SlatePermissions.ANIMATION_SKIP -> PermissionDefault.FALSE
                PLAYER_WILDCARD, in PLAYER_NODES -> PermissionDefault.TRUE
                else -> PermissionDefault.OP
            }
        }
        assertEquals(expected, defaults())
    }

    @Test
    fun `a player who holds only the default nodes reaches every crates and keys command`() {
        val granted = defaults().filterValues { it.getValue(false) }.keys
        val source = sourceWith(granted)
        listOf(CratesCommand.node(), PlayerKeysCommand.node()).forEach { root ->
            val refused = descendants(root).filterNot { it.requirement.test(source) }.map { it.name }
            assertTrue(refused.isEmpty(), "/${root.name} nodes refused to a player with the default nodes: $refused")
            assertFalse(root.requirement.test(sourceWith(emptySet())), "/${root.name} without permissions")
        }
    }

    private fun permissions(): Map<String, Any?> = section(descriptor, "permissions")

    private fun defaults(): Map<String, PermissionDefault> =
        permissions().mapValues { (name, body) ->
            checkNotNull(PermissionDefault.getByName((body as Map<*, *>)["default"].toString())) { "$name default" }
        }

    private fun descendants(root: CommandNode<CommandSourceStack>): List<CommandNode<CommandSourceStack>> =
        listOf(root) + root.children.flatMap(::descendants)

    private fun sourceWith(permissions: Set<String>): CommandSourceStack {
        val sender = mockk<CommandSender>()
        every { sender.hasPermission(any<String>()) } answers { firstArg<String>() in permissions }
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        return source
    }

    private fun children(body: Any?): Map<String, Any?> =
        ((body as Map<*, *>)["children"] as? Map<*, *>).orEmpty().entries.associate { (key, value) -> key as String to value }

    private fun reachable(node: String, permissions: Map<String, Any?>): Set<String> {
        val seen = mutableSetOf<String>()
        val pending = ArrayDeque(children(permissions[node]).keys)
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            if (seen.add(next)) pending.addAll(children(permissions[next]).keys)
        }
        return seen
    }

    @Suppress("UNCHECKED_CAST")
    private fun section(map: Map<String, Any?>, key: String): Map<String, Any?> =
        checkNotNull(map[key] as? Map<String, Any?>) { "Missing $key section" }

    private fun slatePermissionNodes(): Set<String> =
        SlatePermissions::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .map { it.get(null) as String }
            .filterNot { it.endsWith(".") }
            .toSet()

    private fun probedPluginNames(): Set<String> =
        Files.walk(MAIN_SOURCES).use { paths ->
            paths.asSequence()
                .filter { it.extension == "kt" || it.extension == "java" }
                .flatMap { file -> PLUGIN_PROBE.findAll(file.readText()).map { it.groupValues[1] } }
                .toSet()
        }

    private companion object {
        val DESCRIPTOR: Path = Path.of("src", "main", "resources", "paper-plugin.yml")
        val GRADLE_PROPERTIES: Path = Path.of("gradle.properties")
        val MAIN_SOURCES: Path = Path.of("src", "main")

        const val PLAYER_WILDCARD = "slate.player.*"

        val PLAYER_NODES = setOf(
            SlatePermissions.PLAYER_MENU,
            SlatePermissions.PLAYER_LIST,
            SlatePermissions.PLAYER_PREVIEW,
            SlatePermissions.PLAYER_OPEN,
            SlatePermissions.PLAYER_CLAIM,
            SlatePermissions.PLAYER_LOCATE,
            SlatePermissions.PLAYER_HISTORY,
            SlatePermissions.PLAYER_PITY,
            SlatePermissions.PLAYER_KEYS,
        )

        /** Plugin names passed to getPlugin or isPluginEnabled, or given to an item provider as its pluginName. */
        val PLUGIN_PROBE = Regex("""(?:getPlugin\(|isPluginEnabled\(|pluginName\s*=\s*)"(\w+)"""")

        val INTEGRATIONS = setOf(
            "Vault",
            "PlaceholderAPI",
            "WorldGuard",
            "WorldEdit",
            "Nexo",
            "ItemsAdder",
            "Oraxen",
            "CraftEngine",
            "MMOItems",
            "HeadDatabase",
            "CrazyCrates",
            "floodgate",
            "Geyser-Spigot",
        )
    }
}
