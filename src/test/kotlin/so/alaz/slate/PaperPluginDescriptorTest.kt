package so.alaz.slate

import io.papermc.paper.plugin.loader.PluginLoader
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import kotlin.io.path.extension
import kotlin.io.path.readText
import kotlin.streams.asSequence
import org.bukkit.permissions.PermissionDefault
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import so.alaz.slate.command.SlatePermissions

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

    private fun permissions(): Map<String, Any?> = section(descriptor, "permissions")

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
        )
    }
}
