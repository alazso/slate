package so.alaz.slate.command.sub

import com.mojang.brigadier.CommandDispatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import io.papermc.paper.command.brigadier.CommandSourceStack
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.UnsafeValues
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import so.alaz.slate.SlatePlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.crate.mockCrateWrites
import so.alaz.slate.item.ItemFactory
import so.alaz.slate.item.toItemBuildRequest
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.ErrorReports

/**
 * `/slate crate addreward <crate> hand <reward>` writes the held stack to the crate file as a `serialized:<base64>`
 * reference of the bytes the server serialized it to, with its amount. The server's item codec is
 * `Bukkit.getUnsafe()`, mocked to map the bytes to stacks.
 */
class AddRewardCommandTest {
    private val tempDir = Files.createTempDirectory("slate-add-reward-command-test")
    private val crateFile = tempDir.resolve("crates").resolve("alpha.yml")
    private val messages = mockk<SlateMessages>(relaxed = true)
    private val player = mockk<Player>(relaxed = true)
    private val unsafe = mockk<UnsafeValues>()

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI, Material.DIAMOND_SWORD)
        unmockkStatic(Bukkit::class)
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports().apply { clear() })
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `addreward hand writes the held stack as a serialized reference of its bytes with its amount`() {
        val bytes = byteArrayOf(31, -117, 8, 0, 0, 0, 0, 0, 0, 0, 7)
        val hand = heldStack()
        every { hand.serializeAsBytes() } returns bytes
        val decoded = mockk<ItemStack>()
        every { decoded.amount } returns 3
        every { decoded.amount = 3 } returns Unit
        every { unsafe.deserializeItem(match { it.contentEquals(bytes) }) } answers { decoded }
        val manager = crateManager()

        execute("crate addreward alpha hand gem")

        val reference = "serialized:" + Base64.getEncoder().encodeToString(bytes)
        val written = YamlConfiguration().apply { loadFromString(Files.readString(crateFile)) }
        assertEquals(listOf(mapOf("serialized" to reference, "amount" to 3)), written.getMapList("prizes.gem.items"))
        val items = requireNotNull(manager.byId("alpha")).prizes.single { it.id == "gem" }.items
        assertEquals(listOf(PrizeItem(serialized = reference, amount = 3)), items)
        assertSame(decoded, ItemFactory.build(items.single().toItemBuildRequest()))
        verify { messages.send(player, MessageKeys.CRATE_ADDREWARD_ADDED, mapOf("reward" to "gem", "crate" to "alpha")) }
    }

    @Test
    fun `addreward hand with a stack the server cannot serialize writes nothing and logs why`() {
        val reported = CopyOnWriteArrayList<String>()
        LogUtil.init(
            Logger.getAnonymousLogger().apply { useParentHandlers = false },
            ErrorReports().apply { install { source, _ -> reported += source } },
        )
        val hand = heldStack()
        every { hand.serializeAsBytes() } throws IllegalArgumentException("Cannot serialize this item")
        crateManager()
        val before = Files.readString(crateFile)

        val result = execute("crate addreward alpha hand gem")

        assertEquals(0, result)
        assertEquals(before, Files.readString(crateFile))
        assertEquals(listOf("item"), reported.toList())
        verify(exactly = 0) { messages.send(player, MessageKeys.CRATE_ADDREWARD_ADDED, any()) }
    }

    /** A stack of 3 diamond swords the player holds in the main hand, which clones to itself. */
    private fun heldStack(): ItemStack {
        mockkObject(Material.DIAMOND_SWORD)
        every { Material.DIAMOND_SWORD.isAir } returns false
        val hand = mockk<ItemStack>()
        every { hand.type } returns Material.DIAMOND_SWORD
        every { hand.clone() } returns hand
        every { hand.amount } returns 3
        every { player.inventory.itemInMainHand } returns hand
        return hand
    }

    private fun execute(command: String): Int {
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(CrateProbabilityCommand.node())
        every { player.hasPermission(any<String>()) } returns true
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns player
        return dispatcher.execute(command, source)
    }

    private fun crateManager(): CrateManager {
        mockkStatic(Bukkit::class)
        every { Bukkit.getUnsafe() } returns unsafe
        Files.createDirectories(crateFile.parent)
        Files.writeString(
            crateFile,
            """
            config-version: 2
            name: Alpha
            required-keys: 1
            key:
              material: TRIPWIRE_HOOK
            prizes:
              p1:
                weight: 1
                items:
                  - DIAMOND
            """.trimIndent() + "\n",
        )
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
}
