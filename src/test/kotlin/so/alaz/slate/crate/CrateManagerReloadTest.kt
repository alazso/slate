package so.alaz.slate.crate

import io.mockk.every
import io.mockk.mockk
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateLeftClickAction
import so.alaz.slate.display.DisplayFactory
import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.CustomItemPlugin
import so.alaz.taffy.platform.Durations
import so.alaz.taffy.platform.ErrorReports

class CrateManagerReloadTest {
    private val tempDir = Files.createTempDirectory("slate-crate-reload-test")
    private val cratesDir = tempDir.resolve("crates")

    @AfterEach
    fun tearDown() {
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `reload retains last known good when file becomes invalid`() {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        cratesDir.toFile().mkdirs()

        val crateFile = cratesDir.resolve("alpha.yml")
        crateFile.toFile().writeText(validCrateYaml())

        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        val first = manager.reload()
        assertEquals(1, first.filesUpdated)
        assertEquals(1, first.cratesLoaded)
        assertNotNull(manager.byId("alpha"))
        assertEquals(setOf("world", "minecraft:world", "minecraft:overworld"), manager.byId("alpha")?.allowedWorlds)

        crateFile.toFile().writeText("name: Broken\nkey:\n  material: TRIPWIRE_HOOK\n")
        val second = manager.reload()

        assertEquals(1, second.filesRetained)
        assertEquals(0, second.filesFailed)
        assertEquals(1, second.cratesLoaded)
        assertEquals(ReloadFileStatus.RETAINED_LAST_GOOD, second.fileOutcomes[crateFile.toFile().path]?.status)

        crateFile.toFile().delete()
        val third = manager.reload()
        assertEquals(1, third.filesRemoved)
        assertEquals(0, third.cratesLoaded)
    }

    @Test
    fun `a loaded crate holds the SHA-256 of its file bytes, and a reload of a changed file holds the new hash`() {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        cratesDir.toFile().mkdirs()
        val crateFile = cratesDir.resolve("alpha.yml")
        crateFile.toFile().writeText(validCrateYaml())
        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }

        manager.reload()
        val first = manager.byId("alpha")?.contentHash
        val expected = java.util.HexFormat.of().formatHex(
            java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(crateFile)),
        )
        assertEquals(expected, first)
        assertEquals(64, first?.length)

        crateFile.toFile().appendText("\n# edited\n")
        manager.reload()
        val second = manager.byId("alpha")?.contentHash

        assertEquals(CrateContentHash.of(crateFile), second)
        assertTrue(first != second)
    }

    @Test
    fun `reload parses crate display config`() {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        cratesDir.toFile().mkdirs()
        cratesDir.resolve("alpha.yml").toFile().writeText(
            validCrateYaml() + """

                display:
                  enabled: true
                  view-range: 48
                  billboard: center
                  item:
                    enabled: true
                    material: ENDER_CHEST
                    height-offset: 2.0
                    scale: 0.9
                  lines:
                    - "<gold>{crate_name}</gold>"
                    - "<gray>{key_amount}x {key_name}</gray>"
            """.trimIndent(),
        )

        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        val summary = manager.reload()
        val crate = manager.byId("alpha")

        assertEquals(1, summary.cratesLoaded)
        assertEquals(true, crate?.display?.enabled)
        assertEquals(48.0f, crate?.display?.viewRange)
        assertEquals(org.bukkit.Material.ENDER_CHEST, crate?.display?.item?.material)
        assertEquals(2, crate?.display?.lines?.size)
    }

    @Test
    fun `reload parses lifecycle version and requirements`() {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        cratesDir.toFile().mkdirs()
        cratesDir.resolve("alpha.yml").toFile().writeText(
            validCrateYaml() + """

                crate-version: 1
                state: hidden
                requirements:
                  permissions:
                    open:
                      - slate.crate.alpha.open
                    list:
                      - slate.crate.alpha.list
                  regions:
                    allow:
                      - spawn
                    deny:
                      - no_crates
                    require-worldguard: true
            """.trimIndent(),
        )
        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        val summary = manager.reload()
        val crate = manager.byId("alpha")

        assertEquals(1, summary.cratesLoaded)
        assertEquals(2, crate?.crateVersion)
        assertEquals(CrateState.HIDDEN, crate?.lifecycle?.state)
        assertEquals(setOf("slate.crate.alpha.open"), crate?.requirements?.permissions?.open)
        assertEquals(setOf("slate.crate.alpha.list"), crate?.requirements?.permissions?.list)
        assertEquals(setOf("spawn"), crate?.requirements?.regions?.allow)
        assertEquals(setOf("no_crates"), crate?.requirements?.regions?.deny)
        assertEquals(true, crate?.requirements?.regions?.requireWorldGuard)
    }

    @Test
    fun `reload parses preview and animation config`() {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        cratesDir.toFile().mkdirs()
        cratesDir.resolve("alpha.yml").toFile().writeText(
            validCrateYaml() + """

                animation:
                  enabled: true
                  template: csgo
                  tick-interval: 2
                  duration-ticks: 60
                  spin-speed-multiplier: 2.0
                  reveal-tail-ticks: 6
                  sound-tick-volume: 0.5
                  sound-tick-pitch: 0.8
                  sound-tick-pitch-rise: 0.6
                  sound-reveal-volume: 1.5
                  sound-reveal-pitch: 3.0
                  skip-permission: slate.animation.skip
                  decoy-count: 10
                preview:
                  enabled: true
                  rows: 6
                  border-material: BLACK_STAINED_GLASS_PANE
                  content-slots: "10-16,19-25"
                  nav-prev-slot: 48
                  nav-next-slot: 50
                  nav-close-slot: 49
                  info-slot: 4
            """.trimIndent(),
        )

        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        val summary = manager.reload()
        val crate = manager.byId("alpha")

        assertEquals(1, summary.cratesLoaded)
        assertEquals(true, crate?.animation?.enabled)
        assertEquals("csgo", crate?.animation?.template)
        assertEquals(2, crate?.animation?.tickInterval)
        assertEquals(60, crate?.animation?.durationTicks)
        assertEquals(2.0, crate?.animation?.spinSpeedMultiplier)
        assertEquals(6, crate?.animation?.revealTailTicks)
        assertEquals(0.5f, crate?.animation?.soundTickVolume)
        assertEquals(0.8f, crate?.animation?.soundTickPitch)
        assertEquals(0.6f, crate?.animation?.soundTickPitchRise)
        assertEquals(1.5f, crate?.animation?.soundRevealVolume)
        assertEquals(2.0f, crate?.animation?.soundRevealPitch)
        assertEquals(true, crate?.preview?.enabled)
        assertEquals(6, crate?.preview?.rows)
        assertEquals(14, crate?.preview?.contentSlots?.size)
    }

    @Test
    fun `reload parses left click interaction aliases`() {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        cratesDir.toFile().mkdirs()
        cratesDir.resolve("alpha.yml").toFile().writeText(
            validCrateYaml() + """

                left-click-preview: true
            """.trimIndent(),
        )
        cratesDir.resolve("beta.yml").toFile().writeText(
            validCrateYaml().replace("name: Alpha", "name: Beta") + """

                left-click: open-preview
            """.trimIndent(),
        )

        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        val summary = manager.reload()

        assertEquals(2, summary.cratesLoaded)
        assertEquals(CrateLeftClickAction.OPEN_PREVIEW, manager.byId("alpha")?.interaction?.leftClickAction)
        assertEquals(CrateLeftClickAction.OPEN_PREVIEW, manager.byId("beta")?.interaction?.leftClickAction)
    }

    @Test
    fun `a 1d cooldown loads`() {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        cratesDir.toFile().mkdirs()
        cratesDir.resolve("alpha.yml").toFile().writeText(validCrateYaml().replace("cooldown: 0s", "cooldown: 1d"))

        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        val summary = manager.reload()

        assertEquals(1, summary.cratesLoaded)
        assertEquals(1.days, manager.byId("alpha")?.cooldown)
    }

    @Test
    fun `crate files with s, m and h cooldowns load unchanged`() {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        cratesDir.toFile().mkdirs()
        val cooldowns = mapOf(
            "seconds" to ("45s" to 45.seconds),
            "minutes" to ("30m" to 30.minutes),
            "hours" to ("12h" to 12.hours),
            "upper" to ("2H" to 2.hours),
        )
        cooldowns.forEach { (id, cooldown) ->
            cratesDir.resolve("$id.yml").toFile()
                .writeText(validCrateYaml().replace("cooldown: 0s", "cooldown: ${cooldown.first}"))
        }

        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        val summary = manager.reload()

        assertEquals(cooldowns.size, summary.cratesLoaded)
        assertEquals(0, summary.filesFailed)
        cooldowns.forEach { (id, cooldown) ->
            assertEquals(cooldown.second, manager.byId(id)?.cooldown, id)
            assertTrue(cratesDir.resolve("$id.yml").toFile().readLines().contains("cooldown: ${cooldown.first}"), id)
        }
    }

    @Test
    fun `bundled crate cooldowns load as written`() {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        cratesDir.toFile().mkdirs()
        bundledDefaultCrates.forEach { fileName ->
            val stream = checkNotNull(javaClass.classLoader.getResourceAsStream("crates/$fileName"))
            cratesDir.resolve(fileName).toFile().writeText(stream.reader().readText())
        }

        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        manager.reload()

        val expected = mapOf(
            "nebula_vault" to 2.seconds,
            "inferno_cache" to 3.seconds,
            "gilded_jackpot" to 1.seconds,
            "deepsea_slots" to 2.seconds,
            "shadow_contract" to 2.seconds,
            "verdant_choice" to 1.seconds,
        )
        expected.forEach { (id, cooldown) -> assertEquals(cooldown, manager.byId(id)?.cooldown, id) }
    }

    @Test
    fun `a cooldown written in milliseconds loads`() {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        cratesDir.toFile().mkdirs()
        cratesDir.resolve("alpha.yml").toFile().writeText(validCrateYaml().replace("cooldown: 0s", "cooldown: 5400000ms"))

        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        val summary = manager.reload()

        assertEquals(1, summary.cratesLoaded)
        assertEquals(90.minutes, manager.byId("alpha")?.cooldown)
    }

    @Test
    fun `a crate whose cooldown Durations rejects fails to load and names the accepted form`() {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        cratesDir.toFile().mkdirs()
        val crateFile = cratesDir.resolve("alpha.yml").toFile()
        crateFile.writeText(validCrateYaml().replace("cooldown: 0s", "cooldown: -5s"))

        val summary = CrateManager(plugin, ConfigValidator()) { PluginConfig() }.reload()

        assertEquals(1, summary.filesFailed)
        assertEquals("cooldown must be ${Durations.EXPECTED}", summary.fileOutcomes[crateFile.path]?.details)
    }

    @Test
    fun `docs demo crate stays loadable`() {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        cratesDir.toFile().mkdirs()
        cratesDir.resolve("astral.yml").toFile().writeText(exampleAstralLikeCrateYaml())

        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        val summary = manager.reload()
        val crate = manager.byId("astral")

        assertEquals(1, summary.cratesLoaded)
        assertEquals(0, summary.cratesFailed)
        assertEquals("<gold>Astral Reliquary</gold>", crate?.name)
        assertEquals(2, crate?.prizes?.size)
        assertEquals(true, crate?.display?.enabled)
        assertEquals(true, crate?.pityConfig?.enabled)
    }

    @Test
    fun `all bundled default crates are loadable`() {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        cratesDir.toFile().mkdirs()
        bundledDefaultCrates.forEach { fileName ->
            val resourcePath = "crates/$fileName"
            val stream = checkNotNull(javaClass.classLoader.getResourceAsStream(resourcePath)) {
                "Missing bundled crate resource: $resourcePath"
            }
            cratesDir.resolve(fileName).toFile().writeText(stream.reader().readText())
        }

        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        val summary = manager.reload()

        assertEquals(bundledDefaultCrates.size, summary.cratesLoaded)
        assertEquals(0, summary.cratesFailed)
        assertEquals("csgo", manager.byId("nebula_vault")?.animation?.template)
        assertEquals("csgo", manager.byId("inferno_cache")?.animation?.template)
        assertEquals("slot-machine", manager.byId("gilded_jackpot")?.animation?.template)
        assertEquals("slot-machine", manager.byId("deepsea_slots")?.animation?.template)
        assertEquals("agency-pick", manager.byId("shadow_contract")?.animation?.template)
        assertEquals("agency-pick", manager.byId("verdant_choice")?.animation?.template)
    }

    @Test
    fun `crate display name placeholder uses configured name when filename and id differ`() {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        cratesDir.toFile().mkdirs()
        cratesDir.resolve("astral_reliquary.yml").toFile().writeText(
            validCrateYaml() + """

                id: demo
                name: "<gold>Astral Reliquary</gold>"
                display:
                  enabled: true
                  lines:
                    - "{crate_name}"
                    - "{crate_id}"
            """.trimIndent(),
        )

        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        val summary = manager.reload()
        val crate = manager.byId("astral_reliquary")

        assertEquals(1, summary.cratesLoaded)
        assertEquals("<gold>Astral Reliquary</gold>", crate?.let { DisplayFactory().renderCratePlaceholders(it, "{crate_name}") })
        assertEquals("astral_reliquary", crate?.let { DisplayFactory().renderCratePlaceholders(it, "{crate_id}") })
        assertEquals(
            "<gold>Astral Reliquary</gold>",
            crate?.copy(name = crate.id)?.let { DisplayFactory().renderCratePlaceholders(it, "{crate_name}") },
        )
    }

    @Test
    fun `a crate whose key provider is not installed loads with a warning and without an error report`() {
        val reported = CopyOnWriteArrayList<String>()
        val reports = ErrorReports().apply { install { source, _ -> reported += source } }
        LogUtil.init(Logger.getAnonymousLogger().apply { useParentHandlers = false }, reports)
        try {
            val plugin = mockk<JavaPlugin>()
            every { plugin.dataFolder } returns tempDir.toFile()
            every { plugin.logger } returns Logger.getAnonymousLogger()
            cratesDir.toFile().mkdirs()
            val crateFile = cratesDir.resolve("alpha.yml").toFile()
            crateFile.writeText(
                validCrateYaml().replace(
                    "  material: TRIPWIRE_HOOK",
                    "  material: TRIPWIRE_HOOK\n  provider: itemsadder\n  item-id: itemsadder:keys/alpha",
                ),
            )

            val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
            val summary = manager.reload()

            assertEquals(0, summary.filesFailed)
            assertNotNull(manager.byId("alpha"))
            val warning = summary.cratePerFileResults[crateFile.path]?.warnings.orEmpty().single()
            assertEquals("key.item-id", warning.keyPath)
            assertEquals(
                "itemsadder:keys/alpha was not built: " +
                    "ItemsAdder is not installed, not enabled or not visible to Slate (PLUGIN_OFF); " +
                    "menus show a placeholder in its place",
                warning.message,
            )
            assertEquals(emptyList<String>(), reported.toList())
        } finally {
            LogUtil.init(Logger.getLogger("Slate"), ErrorReports().apply { clear() })
        }
    }

    @Test
    fun `a crate key with an item id that names its plugin and no provider is built by that plugin`() {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        cratesDir.toFile().mkdirs()
        cratesDir.resolve("alpha.yml").toFile().writeText(
            validCrateYaml().replace("  material: TRIPWIRE_HOOK", "  material: TRIPWIRE_HOOK\n  item-id: nexo:ruby_key"),
        )

        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        manager.reload()

        val key = checkNotNull(manager.byId("alpha")).keyDefinition
        assertEquals(KeyProvider.Nexo, key.provider)
        assertEquals(CustomItemReference(CustomItemPlugin.NEXO, "ruby_key"), key.customItem())
    }

    private val bundledDefaultCrates = listOf(
        "nebula_vault.yml",
        "inferno_cache.yml",
        "gilded_jackpot.yml",
        "deepsea_slots.yml",
        "shadow_contract.yml",
        "verdant_choice.yml",
    )

    private fun validCrateYaml(): String = """
        name: Alpha
        required-keys: 1
        max-pulls: -1
        cooldown: 0s
        allowed-worlds:
          - world
        key:
          material: TRIPWIRE_HOOK
        prizes:
          p1:
            weight: 1
            items:
              - DIAMOND
    """.trimIndent()

    private fun exampleAstralLikeCrateYaml(): String = """
        name: "<gold>Astral Reliquary</gold>"
        required-keys: 1
        key:
          material: TRIPWIRE_HOOK
        selection:
          structure: tiers
        pity:
          enabled: true
          opens-required: 10
          guaranteed-tier: rare
        display:
          enabled: true
          item:
            material: ENDER_CHEST
        tiers:
          common:
            weight: 90
          rare:
            weight: 10
        prizes:
          common:
            tier: common
            weight: 1
            messages:
              - "<gray>Common prize</gray>"
          rare:
            tier: rare
            weight: 1
            messages:
              - "<gold>Rare prize</gold>"
    """.trimIndent()
}
