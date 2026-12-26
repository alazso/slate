package so.alaz.slate.gui.editor

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.math.BigDecimal
import java.nio.file.Files
import java.util.logging.Logger
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.test.runTest
import org.bukkit.Material
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.SlatePlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.sub.RewardMutationSupport
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateContentHash
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.Prize
import so.alaz.slate.crate.PrizeGrant
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.crate.testCrateWriter
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiService
import so.alaz.slate.gui.GuiSounds
import so.alaz.slate.gui.SlateGui
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages

class RewardEditorSaveTest {
    private val tempDir = Files.createTempDirectory("slate-reward-editor-save-test")
    private val crateFile = tempDir.resolve("crates").resolve("alpha.yml")
    private val messages = mockk<SlateMessages>(relaxed = true)
    private val player = mockk<Player>(relaxed = true)
    private val guiService = mockk<GuiService>()
    private val opened = mutableListOf<SlateGui>()

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI, GuiSounds)
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `saving a percent crate with grants from the reward editor leaves the file valid and the grants intact`() = runTest {
        val manager = crateManager(PERCENT_CRATE)
        val before = fileYaml()
        val gui = RewardEditorGui(requireNotNull(manager.byId("alpha")), "coins")
        val draft = gui.draft()
        assertTrue(draft.setSelectedName("Coins").success)
        assertTrue(draft.setSelectedCommands(listOf("say won")).success)

        gui.saveDraft(GuiClickContext(player, mockk(relaxed = true), 44, ClickType.LEFT))

        verify(exactly = 0) { messages.send(player, MessageKeys.CRATE_WRITE_INVALID, any()) }
        verify { messages.sendActionBar(player, MessageKeys.GUI_REWARD_EDITOR_SAVE_OK, mapOf("crate" to "alpha")) }
        val crate = requireNotNull(manager.byId("alpha"))
        assertEquals(CrateContentHash.of(Files.readAllBytes(crateFile)), crate.contentHash)
        val coins = crate.prizes.single { it.id == "coins" }
        assertEquals("Coins", coins.name)
        assertEquals(listOf("say won"), coins.commands)
        assertEquals(40.0, coins.chance)
        val grant = coins.grants.single() as PrizeGrant.CurrencyGrant
        assertEquals(0, BigDecimal("250.50").compareTo(grant.amount))
        val yaml = fileYaml()
        assertEquals(before.getMapList("prizes.coins.grants"), yaml.getMapList("prizes.coins.grants"))
        assertFalse(yaml.contains("prizes.coins.weight"))
        assertFalse(yaml.contains("prizes.gem.weight"))
        assertEquals(before.getConfigurationSection("prizes.gem")?.getValues(true), yaml.getConfigurationSection("prizes.gem")?.getValues(true))
        assertTrue(opened.single() is RewardEditorGui, opened.toString())
    }

    @Test
    fun `changing the chance of a reward with grants on a percent crate with allow-empty keeps the grants`() = runTest {
        val manager = crateManager(PERCENT_CRATE.replace("mode: percent", "mode: percent\n  allow-empty: true"))
        val before = fileYaml()
        val gui = RewardEditorGui(requireNotNull(manager.byId("alpha")), "coins")
        assertTrue(gui.draft().setSelectedChance(30.0).success)

        gui.saveDraft(GuiClickContext(player, mockk(relaxed = true), 44, ClickType.LEFT))

        verify(exactly = 0) { messages.send(player, MessageKeys.CRATE_WRITE_INVALID, any()) }
        val crate = requireNotNull(manager.byId("alpha"))
        assertEquals(CrateContentHash.of(Files.readAllBytes(crateFile)), crate.contentHash)
        val coins = crate.prizes.single { it.id == "coins" }
        assertEquals(30.0, coins.chance)
        assertEquals(1, coins.grants.size)
        val yaml = fileYaml()
        assertEquals(before.getMapList("prizes.coins.grants"), yaml.getMapList("prizes.coins.grants"))
        assertFalse(yaml.contains("prizes.coins.weight"))
        assertEquals(60.0, yaml.getDouble("prizes.gem.chance"))
    }

    @Test
    fun `the last item of a reward is removed only when the reward has a command, a message or a grant`() {
        val grant = PrizeGrant.CurrencyGrant(BigDecimal("10"), "prizes.coins.grants[0].amount")
        val withGrant = RewardEditorDraft.fromCrate(crate(prize("coins", listOf(PrizeItem(material = "GOLD_INGOT")), emptyList(), emptyList(), listOf(grant))))
        val withMessage = RewardEditorDraft.fromCrate(crate(prize("gem", listOf(PrizeItem(material = "DIAMOND")), emptyList(), listOf("won"))))
        val itemOnly = RewardEditorDraft.fromCrate(crate(prize("rock", listOf(PrizeItem(material = "STONE")), emptyList(), emptyList())))

        assertTrue(withGrant.setSelectedItemAt(0, null).success)
        assertTrue(withMessage.setSelectedItemAt(0, null).success)
        assertEquals(
            RewardMutationSupport.MutationResult(false, RewardMutationSupport.Error.CONTENT_REQUIRED),
            itemOnly.setSelectedItemAt(0, null),
        )

        assertEquals(emptyList<PrizeItem>(), withGrant.selectedReward()?.items)
        assertEquals(listOf(RewardPart.Grant(0, grant)), withGrant.selectedParts())
        assertEquals(listOf(PrizeItem(material = "STONE")), itemOnly.selectedReward()?.items)
    }

    @Test
    fun `the last command or message of a reward is removed only when the reward has something else to give`() {
        val grant = PrizeGrant.CurrencyGrant(BigDecimal("10"), "prizes.coins.grants[0].amount")
        val withGrant = RewardEditorDraft.fromCrate(crate(prize("coins", emptyList(), listOf("say hi"), emptyList(), listOf(grant))))
        val commandOnly = RewardEditorDraft.fromCrate(crate(prize("cmd", emptyList(), listOf("say hi"), emptyList())))
        val messageOnly = RewardEditorDraft.fromCrate(crate(prize("msg", emptyList(), emptyList(), listOf("won"))))
        val refused = RewardMutationSupport.MutationResult(false, RewardMutationSupport.Error.CONTENT_REQUIRED)

        assertTrue(withGrant.setSelectedCommandAt(0, null).success)
        assertEquals(refused, commandOnly.setSelectedCommandAt(0, null))
        assertEquals(refused, messageOnly.setSelectedMessageAt(0, " "))

        assertEquals(listOf(RewardPart.Grant(0, grant)), withGrant.selectedParts())
        assertEquals(listOf("say hi"), commandOnly.selectedReward()?.commands)
        assertEquals(listOf("won"), messageOnly.selectedReward()?.messages)
        assertFalse(commandOnly.dirty)
    }

    @Test
    fun `the reward editor lists every item, command and message of the reward, then its grants`() {
        val items = (1..5).map { PrizeItem(material = "STONE", amount = it) }
        val commands = (1..4).map { "say $it" }
        val messages = (1..3).map { "<gray>line $it</gray>" }
        val grant = PrizeGrant.CurrencyGrant(BigDecimal("10"), "prizes.big.grants[0].amount")
        val draft = RewardEditorDraft.fromCrate(crate(prize("big", items, commands, messages, listOf(grant))))

        val parts = draft.selectedParts()

        assertEquals(
            items.mapIndexed(RewardPart::Item) +
                commands.mapIndexed(RewardPart::Command) +
                messages.mapIndexed(RewardPart::Message) +
                RewardPart.Grant(0, grant),
            parts,
        )
    }

    @Test
    fun `each item, command and message of the reward is replaced or removed at its index`() {
        val items = listOf(PrizeItem(material = "STONE"), PrizeItem(material = "DIRT"), PrizeItem(material = "SAND"))
        val draft = RewardEditorDraft.fromCrate(
            crate(prize("big", items, listOf("say a", "say b", "say c"), listOf("one", "two", "three"))),
        )

        assertTrue(draft.setSelectedItemAt(2, PrizeItem(material = "GOLD_BLOCK")).success)
        assertTrue(draft.setSelectedItemAt(0, null).success)
        assertTrue(draft.setSelectedCommandAt(2, "say z").success)
        assertTrue(draft.setSelectedCommandAt(1, null).success)
        assertTrue(draft.setSelectedMessageAt(1, "deux").success)
        assertTrue(draft.setSelectedMessageAt(0, " ").success)
        assertFalse(draft.setSelectedItemAt(5, null).success)

        val reward = requireNotNull(draft.selectedReward())
        assertEquals(listOf(PrizeItem(material = "DIRT"), PrizeItem(material = "GOLD_BLOCK")), reward.items)
        assertEquals(listOf("say a", "say z"), reward.commands)
        assertEquals(listOf("deux", "three"), reward.messages)
        assertTrue(draft.dirty)
    }

    /** The draft of the reward editor. */
    private fun RewardEditorGui.draft(): RewardEditorDraft =
        RewardEditorGui::class.java.getDeclaredField("draft")
            .apply { isAccessible = true }
            .get(this) as RewardEditorDraft

    /** Calls the private suspending `saveDraft` of the reward editor. */
    private suspend fun RewardEditorGui.saveDraft(context: GuiClickContext) {
        val method = RewardEditorGui::class.java
            .getDeclaredMethod("saveDraft", GuiClickContext::class.java, Continuation::class.java)
            .apply { isAccessible = true }
        suspendCoroutineUninterceptedOrReturn<Unit> { continuation -> method.invoke(this, context, continuation) }
    }

    private fun fileYaml(): YamlConfiguration =
        YamlConfiguration().apply { loadFromString(Files.readString(crateFile)) }

    private fun crateManager(text: String): CrateManager {
        Files.createDirectories(crateFile.parent)
        Files.writeString(crateFile, text)
        val plugin = mockk<SlatePlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        manager.load()
        check(manager.byId("alpha") != null) { "The crate file of the test does not load" }

        mockkObject(SlateAPI, GuiSounds)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.configManager() } returns null
        every { SlateAPI.crateManager() } returns manager
        every { SlateAPI.messages() } returns messages
        every { SlateAPI.guiService() } returns guiService
        every { SlateAPI.crateWriter() } returns testCrateWriter(manager, tempDir)
        coEvery { guiService.openGui(player, any()) } answers { opened += secondArg<SlateGui>() }
        every { GuiSounds.success(any()) } returns Unit
        every { GuiSounds.denied(any()) } returns Unit
        return manager
    }

    private fun prize(
        id: String,
        items: List<PrizeItem>,
        commands: List<String>,
        messages: List<String>,
        grants: List<PrizeGrant> = emptyList(),
    ) = Prize(
        id = id,
        name = id,
        tier = null,
        weight = 1,
        broadcast = false,
        broadcastMessage = "",
        items = items,
        commands = commands,
        messages = messages,
        grants = grants,
    )

    private fun crate(prize: Prize) = CrateDefinition(
        id = "astral",
        name = "Astral",
        keyDefinition = KeyDefinition("Key", emptyList(), Material.TRIPWIRE_HOOK, emptyList(), null, KeyProvider.Vanilla, null, false),
        prizes = listOf(prize),
    )

    private companion object {
        val PERCENT_CRATE = """
            config-version: 2
            name: Alpha
            required-keys: 1
            key:
              material: TRIPWIRE_HOOK
            selection:
              mode: percent
            prizes:
              coins:
                chance: 40
                grants:
                  - type: currency
                    provider: vault
                    amount: 250.50
              gem:
                chance: 60
                items:
                  - DIAMOND
        """.trimIndent() + "\n"
    }
}
