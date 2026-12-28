package so.alaz.slate.gui.editor

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.nio.file.Files
import java.time.Instant
import java.util.logging.Logger
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Material
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.SlatePlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateAnimationConfig
import so.alaz.slate.crate.CrateCost
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateLeftClickAction
import so.alaz.slate.crate.CrateLifecycleConfig
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.CrateState
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.SeasonalWindow
import so.alaz.slate.crate.mockCrateWrites
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiSounds
import so.alaz.slate.message.SlateMessages

/** Each field of the crate editor's tabs, set through its mutation, changes the crate as it is parsed again. */
class CrateEditorFieldsTest {
    private val tempDir = Files.createTempDirectory("slate-editor-fields-test")
    private val crateFile = tempDir.resolve("crates").resolve("alpha.yml").toFile()
    private val messages = mockk<SlateMessages>(relaxed = true)
    private val player = mockk<Player>(relaxed = true)
    private lateinit var manager: CrateManager

    /** The answer each prompt gets. */
    private var answer = ""

    /** The text each prompt started with. */
    private val initials = mutableListOf<String>()

    /** The reasons the refusal of each prompt gave, as plain text; a refused prompt ends without an answer. */
    private val refusals = mutableListOf<String>()

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI, EditorPromptSupport, GuiSounds)
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `the general fields change the parsed crate`() = runTest {
        editor()

        set("Shiny") { GeneralMutationSupport.promptName(it, ID) }
        set("3") { GeneralMutationSupport.promptRequiredKeys(it, ID) }
        set("5m") { GeneralMutationSupport.promptCooldown(it, ID) }
        set("40") { GeneralMutationSupport.promptMaxPulls(it, ID) }
        set("world_nether, lobby") { GeneralMutationSupport.promptAllowedWorlds(it, ID) }

        val crate = crate()
        assertEquals("Shiny", crate.name)
        assertEquals(3, crate.requiredKeys)
        assertEquals(5.minutes, crate.cooldown)
        assertEquals(40, crate.maxPulls)
        assertTrue("lobby" in crate.allowedWorlds && "world_nether" in crate.allowedWorlds, crate.allowedWorlds.toString())
        assertFalse("world" in crate.allowedWorlds, crate.allowedWorlds.toString())
    }

    @Test
    fun `the status field changes the parsed state`() = runTest {
        editor()

        set { GeneralMutationSupport.cycleState(it, ID) }

        assertEquals(CrateState.DISABLED, crate().lifecycle.state)
        assertEquals("disabled", file().getString("state"))
    }

    @Test
    fun `the status field skips seasonal on a crate without seasonal windows`() = runTest {
        editor(extra = "state: hidden\n")

        assertEquals(CrateState.ARCHIVED, GeneralMutationSupport.nextState(crate()))
        set { GeneralMutationSupport.cycleState(it, ID) }

        assertEquals(CrateState.ARCHIVED, crate().lifecycle.state)
    }

    @Test
    fun `the status field offers seasonal on a crate with a seasonal window`() = runTest {
        editor(extra = "state: hidden\n$WINDOWS")

        set { GeneralMutationSupport.cycleState(it, ID) }

        val crate = crate()
        assertEquals(CrateState.SEASONAL, crate.lifecycle.state)
        assertEquals(
            listOf(SeasonalWindow(Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2027-01-06T00:00:00Z"))),
            crate.lifecycle.seasonalWindows,
        )
        assertEquals(CrateState.ARCHIVED, GeneralMutationSupport.nextState(crate))
    }

    @Test
    fun `the status field goes through every state in order`() {
        val withWindows = crateOf(CrateState.ACTIVE, windows = true)
        val visited = generateSequence(withWindows) { it.copy(lifecycle = it.lifecycle.copy(state = GeneralMutationSupport.nextState(it))) }
            .take(5)
            .map { it.lifecycle.state }
            .toList()
        assertEquals(
            listOf(CrateState.ACTIVE, CrateState.DISABLED, CrateState.HIDDEN, CrateState.SEASONAL, CrateState.ARCHIVED),
            visited,
        )
        assertEquals(CrateState.ACTIVE, GeneralMutationSupport.nextState(crateOf(CrateState.ARCHIVED, windows = false)))
    }

    @Test
    fun `the left click field writes left-click and the crate opens the preview on a left click`() = runTest {
        editor()

        set { GeneralMutationSupport.cycleLeftClick(it, ID) }

        assertEquals(CrateLeftClickAction.OPEN_PREVIEW, crate().interaction.leftClickAction)
        assertEquals("open-preview", file().getString("left-click"))

        set { GeneralMutationSupport.cycleLeftClick(it, ID) }

        assertEquals(CrateLeftClickAction.NONE, crate().interaction.leftClickAction)
        assertEquals("none", file().getString("left-click"))
    }

    @Test
    fun `the left click field removes the older settings the crate would read in its place`() = runTest {
        editor(extra = "left-click-preview: true\ninteraction:\n  left-click: open-preview\n")
        assertEquals(CrateLeftClickAction.OPEN_PREVIEW, crate().interaction.leftClickAction)

        set { GeneralMutationSupport.cycleLeftClick(it, ID) }

        assertEquals(CrateLeftClickAction.NONE, crate().interaction.leftClickAction)
        val written = file()
        assertFalse(written.contains("left-click-preview"))
        assertFalse(written.contains("interaction"))
    }

    @Test
    fun `the cost fields change the parsed costs`() = runTest {
        editor()

        set("12.50") { CostMutationSupport.promptAddCurrency(it, ID) }
        set("3") { CostMutationSupport.promptAddCurrency(it, ID) }
        assertEquals(listOf("12.5", "3"), amounts())

        set("7.25") { CostMutationSupport.promptEditAmount(it, ID, 1) }
        assertEquals(listOf("12.5", "7.25"), amounts())

        set { CostMutationSupport.removeCost(it, ID, 0) }
        assertEquals(listOf("7.25"), amounts())
    }

    @Test
    fun `the animation fields change the parsed animation`() = runTest {
        editor()

        set { AnimationMutationSupport.toggleEnabled(it, ID) }
        set { AnimationMutationSupport.cycleTemplate(it, ID) }
        set("120") { AnimationMutationSupport.promptDurationTicks(it, ID) }
        set("2") { AnimationMutationSupport.promptTickInterval(it, ID) }
        set("1.5") { AnimationMutationSupport.promptSpinSpeed(it, ID) }
        set("12") { AnimationMutationSupport.promptDecoyCount(it, ID) }
        set("9") { AnimationMutationSupport.promptRevealTail(it, ID) }
        set("vip.skip") { AnimationMutationSupport.promptSkipPermission(it, ID) }
        set("0.8") { AnimationMutationSupport.promptVolume(it, ID, AnimationMutationSupport.SoundField.TICK) }
        set("1.25") { AnimationMutationSupport.promptPitch(it, ID, AnimationMutationSupport.SoundField.TICK) }
        set("-0.5") { AnimationMutationSupport.promptPitchRise(it, ID) }
        set("0.6") { AnimationMutationSupport.promptVolume(it, ID, AnimationMutationSupport.SoundField.REVEAL) }
        set("1.75") { AnimationMutationSupport.promptPitch(it, ID, AnimationMutationSupport.SoundField.REVEAL) }

        val animation = requireNotNull(crate().animation)
        assertEquals(
            CrateAnimationConfig(
                enabled = true,
                template = "slot-machine",
                tickInterval = 2,
                durationTicks = 120,
                spinSpeedMultiplier = 1.5,
                revealTailTicks = 9,
                soundTickVolume = 0.8f,
                soundTickPitch = 1.25f,
                soundTickPitchRise = -0.5f,
                soundRevealVolume = 0.6f,
                soundRevealPitch = 1.75f,
                skipPermission = "vip.skip",
                decoyCount = 12,
            ),
            animation,
        )
    }

    @Test
    fun `the hotbar messages of the sound fields name the sound with the messages of the locale file`() = runTest {
        editor()
        every { messages.render(any<String>(), any()) } answers { Component.text("[${firstArg<String>()}]") }
        val tick = AnimationMutationSupport.SoundField.TICK
        val reveal = AnimationMutationSupport.SoundField.REVEAL

        set("UI_BUTTON_CLICK") { AnimationMutationSupport.promptSound(it, ID, tick) }
        set("") { AnimationMutationSupport.promptSound(it, ID, reveal) }
        set("0.8") { AnimationMutationSupport.promptVolume(it, ID, reveal) }
        set("1.25") { AnimationMutationSupport.promptPitch(it, ID, tick) }

        verify { messages.sendActionBar(player, SOUND_SET, mapOf("which" to word("sound_name.tick"), "sound" to "UI_BUTTON_CLICK")) }
        verify { messages.sendActionBar(player, SOUND_SET, mapOf("which" to word("sound_name.reveal"), "sound" to word("no_sound"))) }
        verify { messages.sendActionBar(player, VOLUME_SET, mapOf("which" to word("sound_name.reveal"), "volume" to 0.8)) }
        verify { messages.sendActionBar(player, PITCH_SET, mapOf("which" to word("sound_name.tick"), "pitch" to 1.25)) }
    }

    @Test
    fun `the template field goes through the templates the validator takes`() = runTest {
        editor()
        val seen = mutableListOf(crate().animation?.template)

        repeat(CrateAnimationConfig.TEMPLATES.size) {
            set { AnimationMutationSupport.cycleTemplate(it, ID) }
            seen += crate().animation?.template
        }

        assertEquals(listOf("csgo", "slot-machine", "agency-pick", "csgo"), seen)
    }

    @Test
    fun `the template field moves a template the crate file does not take to the first template`() = runTest {
        editor(template = "wheel")

        set { AnimationMutationSupport.cycleTemplate(it, ID) }

        assertEquals("csgo", crate().animation?.template)
    }

    @Test
    fun `the new animation prompts start from the current value`() = runTest {
        editor()

        set("9") { AnimationMutationSupport.promptRevealTail(it, ID) }
        set("vip.skip") { AnimationMutationSupport.promptSkipPermission(it, ID) }
        set("0.8") { AnimationMutationSupport.promptVolume(it, ID, AnimationMutationSupport.SoundField.TICK) }
        set("1.25") { AnimationMutationSupport.promptPitch(it, ID, AnimationMutationSupport.SoundField.REVEAL) }
        set("0.5") { AnimationMutationSupport.promptPitchRise(it, ID) }

        assertEquals(listOf("5", "slate.animation.skip", "1.0", "1.0", "0.0"), initials)
    }

    @Test
    fun `the general, cost, animation and eligibility prompts start from the current value`() = runTest {
        editor(extra = "requirements:\n  permissions:\n    open:\n      - vip\n      - staff\n  regions:\n    deny:\n      - spawn\n")
        set("12.50") { CostMutationSupport.promptAddCurrency(it, ID) }
        val before = crate()
        initials.clear()

        set("Alpha") { GeneralMutationSupport.promptName(it, ID) }
        set("1") { GeneralMutationSupport.promptRequiredKeys(it, ID) }
        set("0s") { GeneralMutationSupport.promptCooldown(it, ID) }
        set("-1") { GeneralMutationSupport.promptMaxPulls(it, ID) }
        set("world") { GeneralMutationSupport.promptAllowedWorlds(it, ID) }
        set("7.25") { CostMutationSupport.promptEditAmount(it, ID, 0) }
        set("120") { AnimationMutationSupport.promptDurationTicks(it, ID) }
        set("vip, staff") {
            EligibilityMutationSupport.promptSetPermissions(it, ID, EligibilityMutationSupport.PermissionScope.OPEN)
        }
        set("spawn") { EligibilityMutationSupport.promptSetRegions(it, ID, EligibilityMutationSupport.RegionScope.DENY) }

        val duration = requireNotNull(before.animation).durationTicks.toString()
        assertEquals(
            listOf("Alpha", "1", GeneralMutationSupport.formatCooldown(before.cooldown), "-1", "world", "12.5", duration),
            initials.take(7),
        )
        assertEquals(setOf("vip", "staff"), initials[7].split(", ").toSet())
        assertEquals("spawn", initials[8])
    }

    @Test
    fun `the allowed worlds start from the worlds the crate file names, without the aliases the crate reads`() {
        editor(extra = "")
        val read = manager.byId(ID)?.allowedWorlds.orEmpty()
        assertTrue("minecraft:overworld" in read, read.toString())

        assertEquals(listOf("world"), GeneralMutationSupport.declaredWorlds(read))
        assertEquals(
            listOf("world_nether", "lobby", "custom:dim"),
            GeneralMutationSupport.declaredWorlds(
                setOf(
                    "world_nether",
                    "minecraft:world_nether",
                    "minecraft:the_nether",
                    "lobby",
                    "minecraft:lobby",
                    "custom:dim",
                ),
            ),
        )
    }

    @Test
    fun `the new animation prompts refuse a value the crate does not take and write nothing`() = runTest {
        editor()
        val before = crateFile.readText()
        val tick = AnimationMutationSupport.SoundField.TICK

        refuse("0") { AnimationMutationSupport.promptRevealTail(it, ID) }
        refuse("") { AnimationMutationSupport.promptSkipPermission(it, ID) }
        refuse("vip skip") { AnimationMutationSupport.promptSkipPermission(it, ID) }
        refuse("-0.1") { AnimationMutationSupport.promptVolume(it, ID, tick) }
        refuse("NaN") { AnimationMutationSupport.promptVolume(it, ID, tick) }
        refuse("0.4") { AnimationMutationSupport.promptPitch(it, ID, tick) }
        refuse("2.1") { AnimationMutationSupport.promptPitch(it, ID, tick) }
        refuse("1.6") { AnimationMutationSupport.promptPitchRise(it, ID) }
        refuse("loud") { AnimationMutationSupport.promptVolume(it, ID, tick) }

        assertEquals(9, refusals.size, refusals.toString())
        assertEquals(before, crateFile.readText())
    }

    @Test
    fun `the eligibility fields change the parsed requirements`() = runTest {
        editor()
        val permissions = EligibilityMutationSupport.PermissionScope.entries
        val regions = EligibilityMutationSupport.RegionScope.entries

        permissions.forEach { scope ->
            set("crates.${scope.yamlKey}, vip") { EligibilityMutationSupport.promptSetPermissions(it, ID, scope) }
        }
        regions.forEach { scope ->
            set("${scope.yamlKey}_a, ${scope.yamlKey}_b") { EligibilityMutationSupport.promptSetRegions(it, ID, scope) }
        }
        set { EligibilityMutationSupport.toggleRequireWorldGuard(it, ID) }

        val requirements = crate().requirements
        assertEquals(setOf("crates.open", "vip"), requirements.permissions.open)
        assertEquals(setOf("crates.preview", "vip"), requirements.permissions.preview)
        assertEquals(setOf("crates.list", "vip"), requirements.permissions.list)
        assertEquals(setOf("allow_a", "allow_b"), requirements.regions.allow)
        assertEquals(setOf("deny_a", "deny_b"), requirements.regions.deny)
        assertTrue(requirements.regions.requireWorldGuard)
    }

    @Test
    fun `a field with a blank answer clears its list`() = runTest {
        editor(extra = "requirements:\n  permissions:\n    open:\n      - vip\n")

        set("") { EligibilityMutationSupport.promptSetPermissions(it, ID, EligibilityMutationSupport.PermissionScope.OPEN) }
        set("") { GeneralMutationSupport.promptAllowedWorlds(it, ID) }

        val crate = crate()
        assertEquals(emptySet<String>(), crate.requirements.permissions.open)
        assertEquals(emptySet<String>(), crate.allowedWorlds)
    }

    /** Runs [field] with [input] as the answer to its prompt and checks that it wrote the crate file. */
    private suspend fun set(input: String = "", field: suspend (GuiClickContext) -> Boolean) {
        answer = input
        val refused = refusals.size
        assertTrue(field(clickContext()), "the field refused '$input': ${refusals.drop(refused)}")
    }

    /** Runs [field] with [input] as the answer to its prompt and checks that the prompt refused it. */
    private suspend fun refuse(input: String, field: suspend (GuiClickContext) -> Boolean) {
        answer = input
        val refused = refusals.size
        assertFalse(field(clickContext()), "the field took '$input'")
        assertEquals(refused + 1, refusals.size, "the prompt did not refuse '$input'")
    }

    private fun crate(): CrateDefinition = requireNotNull(manager.byId(ID))

    private fun file(): YamlConfiguration = YamlConfiguration.loadConfiguration(crateFile)

    /** The amounts of the currency costs of the crate, without trailing zeros. */
    private fun amounts(): List<String> =
        crate().costs.filterIsInstance<CrateCost.CurrencyCost>().map { it.amount.stripTrailingZeros().toPlainString() }

    private fun editor(extra: String = "", template: String = "csgo") {
        crateFile.parentFile.mkdirs()
        crateFile.writeText(crateYaml(template) + "\n" + extra)
        val plugin = mockk<SlatePlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        manager.reload()
        assertNotNull(manager.byId(ID), "the crate file of the test does not load")

        mockkObject(SlateAPI, EditorPromptSupport, GuiSounds)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.configManager() } returns null
        every { SlateAPI.crateManager() } returns manager
        every { SlateAPI.messages() } returns messages
        mockCrateWrites(manager, tempDir)
        coEvery { EditorPromptSupport.prompt(any(), any(), any(), any(), any()) } answers {
            initials += arg<String>(3)
            val reason = arg<(String) -> Component?>(4)(answer)
            if (reason == null) {
                answer.trim()
            } else {
                refusals += PlainTextComponentSerializer.plainText().serialize(reason)
                null
            }
        }
        every { EditorPromptSupport.reason(any(), any()) } answers { Component.text(firstArg<String>()) }
        every { GuiSounds.success(any()) } returns Unit
        every { GuiSounds.denied(any()) } returns Unit
        every { GuiSounds.click(any()) } returns Unit
    }

    /** A crate in [state], with one seasonal window when [windows] is true. */
    private fun crateOf(state: CrateState, windows: Boolean): CrateDefinition {
        val window = SeasonalWindow(Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2027-01-06T00:00:00Z"))
        return CrateDefinition(
            id = ID,
            name = "Alpha",
            lifecycle = CrateLifecycleConfig(state, if (windows) listOf(window) else emptyList()),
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
        )
    }

    private fun clickContext() = GuiClickContext(player, mockk(relaxed = true), 30, ClickType.LEFT)

    /** The message under `messages.gui.editor.animation.[key]` as the messages of the test render it. */
    private fun word(key: String): Component = Component.text("[messages.gui.editor.animation.$key]")

    private fun crateYaml(template: String): String = """
        config-version: 2
        name: Alpha
        required-keys: 1
        max-pulls: -1
        cooldown: 0s
        allowed-worlds:
          - world
        animation:
          enabled: false
          template: $template
        key:
          material: TRIPWIRE_HOOK
        prizes:
          p1:
            weight: 1
            items:
              - DIAMOND

    """.trimIndent()

    private companion object {
        const val ID = "alpha"
        const val SOUND_SET = "messages.gui.editor.animation.sound"
        const val VOLUME_SET = "messages.gui.editor.animation.volume"
        const val PITCH_SET = "messages.gui.editor.animation.pitch"

        val WINDOWS = """
            seasonal:
              windows:
                - starts: "2026-12-01T00:00:00Z"
                  ends: "2027-01-06T00:00:00Z"

        """.trimIndent()
    }
}
