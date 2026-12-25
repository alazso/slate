package so.alaz.slate.command.sub

import com.mojang.brigadier.CommandDispatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.papermc.paper.command.brigadier.CommandSourceStack
import java.math.BigDecimal
import java.nio.file.Files
import java.util.logging.Logger
import org.bukkit.command.CommandSender
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.SlatePlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateContentHash
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.PrizeGrant
import so.alaz.slate.crate.mockCrateWrites
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages

class RewardCommandWriteTest {
    private val tempDir = Files.createTempDirectory("slate-reward-command-write-test")
    private val crateFile = tempDir.resolve("crates").resolve("alpha.yml")
    private val messages = mockk<SlateMessages>(relaxed = true)
    private val sender = mockk<CommandSender>(relaxed = true)

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI)
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `reward chance on a percent crate with grants leaves the file valid and the grants intact`() {
        val manager = crateManager(PERCENT_CRATE)
        val grants = fileYaml().getMapList("prizes.coins.grants")

        execute("reward chance alpha coins 50")

        verify { messages.send(sender, MessageKeys.REWARD_CHANCE_SET, any()) }
        val crate = requireNotNull(manager.byId("alpha"))
        assertEquals(CrateContentHash.of(Files.readAllBytes(crateFile)), crate.contentHash)
        val coins = crate.prizes.single { it.id == "coins" }
        assertEquals(50.0, coins.chance)
        val grant = coins.grants.single() as PrizeGrant.CurrencyGrant
        assertEquals(0, BigDecimal("250.50").compareTo(grant.amount))
        val yaml = fileYaml()
        assertEquals(grants, yaml.getMapList("prizes.coins.grants"))
        assertFalse(yaml.contains("prizes.coins.weight"))
        assertFalse(yaml.contains("prizes.gem.weight"))
        assertTrue(Files.readString(crateFile).contains("# Paid through Vault."), Files.readString(crateFile))
    }

    @Test
    fun `reward weight keeps the grants of the reward and leaves the other rewards as they are`() {
        val manager = crateManager(WEIGHTED_CRATE)
        val before = fileYaml()

        execute("reward weight alpha coins 5")

        verify { messages.send(sender, MessageKeys.REWARD_WEIGHT_SET, any()) }
        val crate = requireNotNull(manager.byId("alpha"))
        assertEquals(CrateContentHash.of(Files.readAllBytes(crateFile)), crate.contentHash)
        assertEquals(5, crate.prizes.single { it.id == "coins" }.weight)
        assertEquals(1, crate.prizes.single { it.id == "coins" }.grants.size)
        val yaml = fileYaml()
        assertEquals(before.getMapList("prizes.coins.grants"), yaml.getMapList("prizes.coins.grants"))
        assertEquals(
            before.getConfigurationSection("prizes.gem")?.getValues(true),
            yaml.getConfigurationSection("prizes.gem")?.getValues(true),
        )
        assertEquals(setOf("weight", "grants"), yaml.getConfigurationSection("prizes.coins")?.getKeys(false))
    }

    private fun fileYaml(): YamlConfiguration =
        YamlConfiguration().apply { loadFromString(Files.readString(crateFile)) }

    private fun execute(command: String): Int {
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(RewardProbabilityCommand.node())
        every { sender.hasPermission(any<String>()) } returns true
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        return dispatcher.execute(command, source)
    }

    private fun crateManager(text: String): CrateManager {
        Files.createDirectories(crateFile.parent)
        Files.writeString(crateFile, text)
        val plugin = mockk<SlatePlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        manager.load()
        check(manager.byId("alpha") != null) { "The crate file of the test does not load" }

        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.configManager() } returns null
        every { SlateAPI.crateManager() } returns manager
        every { SlateAPI.messages() } returns messages
        mockCrateWrites(manager, tempDir)
        return manager
    }

    private companion object {
        val PERCENT_CRATE = """
            config-version: 2
            name: Alpha
            required-keys: 1
            key:
              material: TRIPWIRE_HOOK
            selection:
              mode: percent
              allow-empty: true
            prizes:
              coins:
                chance: 40
                # Paid through Vault.
                grants:
                  - type: currency
                    provider: vault
                    amount: 250.50
              gem:
                chance: 30
                items:
                  - DIAMOND
        """.trimIndent() + "\n"

        val WEIGHTED_CRATE = """
            config-version: 2
            name: Alpha
            required-keys: 1
            key:
              material: TRIPWIRE_HOOK
            prizes:
              coins:
                weight: 1
                grants:
                  - type: currency
                    amount: 100
              gem:
                weight: 3
                items:
                  - DIAMOND
        """.trimIndent() + "\n"
    }
}
