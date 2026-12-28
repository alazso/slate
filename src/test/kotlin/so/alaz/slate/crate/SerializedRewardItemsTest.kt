package so.alaz.slate.crate

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import java.util.logging.Logger
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.UnsafeValues
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import so.alaz.slate.SlatePlugin
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.config.ValidationWarning
import so.alaz.slate.opening.ItemOutcome
import so.alaz.slate.opening.PrizeDelivery
import so.alaz.slate.opening.RewardWinner
import so.alaz.slate.util.ItemUtil
import so.alaz.slate.util.LogUtil

/**
 * Reward items stored as `serialized` stacks: those a 0.6.0 crate file holds as bare base64, and one that does not
 * decode. The server's item codec is `Bukkit.getUnsafe()`, mocked to decode the bytes each test names.
 */
class SerializedRewardItemsTest {
    private val tempDir = Files.createTempDirectory("slate-serialized-items-test")
    private val cratesDir = tempDir.resolve("crates").also { Files.createDirectories(it) }
    private val plugin = mockk<SlatePlugin>().also {
        every { it.dataFolder } returns tempDir.toFile()
        every { it.logger } returns Logger.getAnonymousLogger()
    }
    private val unsafe = mockk<UnsafeValues>()

    @BeforeEach
    fun setUp() {
        mockkStatic(Bukkit::class)
        every { Bukkit.getUnsafe() } returns unsafe
        mockkObject(Material.DIAMOND_SWORD, Material.GOLDEN_APPLE)
        every { Material.DIAMOND_SWORD.maxStackSize } returns 1
        every { Material.GOLDEN_APPLE.maxStackSize } returns 64
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(Material.DIAMOND_SWORD, Material.GOLDEN_APPLE)
        unmockkStatic(Bukkit::class)
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `a 0_6_0 crate with serialized rewards delivers the stacks its stored bytes decode to, unchanged`() {
        val bytes = resource("upgrade/0.6.0/crates/relic_cache.yml")
        Files.write(cratesDir.resolve("relic_cache.yml"), bytes)
        val stored = YamlConfiguration().apply { loadFromString(String(bytes, Charsets.UTF_8)) }
        val bladeText = stored.getMapList("prizes.relic_blade.items").single()["serialized"] as String
        val applesText = stored.getMapList("prizes.golden_apples.items").single()["serialized"] as String
        val blade = Decoded(Material.DIAMOND_SWORD, 1)
        val apples = Decoded(Material.GOLDEN_APPLE, 3)
        decodes(Base64.getDecoder().decode(bladeText), blade)
        decodes(Base64.getDecoder().decode(applesText), apples)

        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        val summary = manager.reload()

        assertEquals(0, summary.filesFailed, summary.fileOutcomes.toString())
        val path = cratesDir.resolve("relic_cache.yml").toFile().path
        assertEquals(emptyList<ValidationWarning>(), summary.cratePerFileResults[path]?.warnings.orEmpty())
        assertArrayEquals(bytes, Files.readAllBytes(cratesDir.resolve("relic_cache.yml.v0.bak")))
        val upgraded = YamlConfiguration.loadConfiguration(cratesDir.resolve("relic_cache.yml").toFile())
        assertEquals(bladeText, upgraded.getMapList("prizes.relic_blade.items").single()["serialized"])
        assertEquals(applesText, upgraded.getMapList("prizes.golden_apples.items").single()["serialized"])
        val crate = checkNotNull(manager.byId("relic_cache"))

        val given = mutableListOf<ItemStack>()
        val player = player(given)
        for ((prizeId, decoded) in listOf("relic_blade" to blade, "golden_apples" to apples)) {
            given.clear()
            val prize = crate.prizes.single { it.id == prizeId }
            val outcomes = PrizeDelivery.giveItems(
                player,
                prize,
                mapOf(0 to null),
                RewardWinner(UUID.randomUUID(), "Steve", crate.id),
            )

            assertEquals(mapOf(0 to ItemOutcome.Placed(given = decoded.amount, left = 0)), outcomes, prizeId)
            assertEquals(decoded.clones, given, prizeId)
            assertEquals(listOf(decoded.amount), given.map { it.amount }, prizeId)
        }
    }

    @Test
    fun `a serialized value that does not decode is named with its file, its key and why, and its crate loads`() {
        val corrupt = byteArrayOf(31, -117, 8, 0, 1, 2, 3)
        every { unsafe.deserializeItem(match { it.contentEquals(corrupt) }) } throws
            IllegalArgumentException("Unexpected end of ZLIB input stream")
        val file = cratesDir.resolve("alpha.yml")
        Files.writeString(
            file,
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
                  - serialized: 'serialized:%%%'
              p2:
                weight: 1
                items:
                  - DIAMOND
                  - material: GOLD_INGOT
                    serialized: ${Base64.getEncoder().encodeToString(corrupt)}
            """.trimIndent() + "\n",
        )
        val logged = mutableListOf<String>()
        mockkObject(LogUtil)
        try {
            every { LogUtil.warn(any<String>()) } answers { logged += firstArg<String>() }

            val summary = CrateManager(plugin, ConfigValidator()) { PluginConfig() }.reload()

            assertEquals(0, summary.filesFailed, summary.fileOutcomes.toString())
            val path = file.toFile().path
            val invalidBase64 = "Item reference holds invalid base64 after 'serialized:': Illegal base64 character 25"
            val refused = "The server refused the bytes of the item reference, which are corrupt or were written by " +
                "a newer data version: Unexpected end of ZLIB input stream"
            assertEquals(
                listOf(
                    ValidationWarning(
                        path,
                        "prizes.p1.items[0].serialized",
                        "serialized item does not decode, so it is not given: $invalidBase64",
                    ),
                    ValidationWarning(
                        path,
                        "prizes.p2.items[1].serialized",
                        "serialized item does not decode, so the item-id or material of the item is given in its " +
                            "place: $refused",
                    ),
                ),
                summary.cratePerFileResults[path]?.warnings,
            )
            assertTrue(
                logged.contains(
                    "[Config] $path :: prizes.p1.items[0].serialized :: serialized item does not decode, so it is " +
                        "not given: $invalidBase64",
                ),
                logged.toString(),
            )
            assertTrue(logged.any { it.startsWith("[Config] $path :: prizes.p2.items[1].serialized :: ") }, logged.toString())
        } finally {
            unmockkObject(LogUtil)
        }
    }

    @Test
    fun `a reward item whose serialized stack does not decode is refused at delivery with the prize and the reason`() {
        every { unsafe.deserializeItem(any()) } throws IllegalArgumentException("Unexpected end of ZLIB input stream")

        val refused = assertThrows<IllegalStateException> {
            ItemUtil.expandPrizeItem(PrizeItem(serialized = "serialized:AQID"), "relic_blade")
        }

        assertEquals(
            "The serialized prize item in prize 'relic_blade' does not decode: The server refused the bytes of the " +
                "item reference, which are corrupt or were written by a newer data version: Unexpected end of ZLIB " +
                "input stream",
            refused.message,
        )
    }

    /** Makes the server decode [bytes] as [decoded]. */
    private fun decodes(bytes: ByteArray, decoded: Decoded) {
        every { unsafe.deserializeItem(match { it.contentEquals(bytes) }) } answers { decoded.stack }
    }

    /** A player whose inventory takes every stack it is given into [given]. */
    private fun player(given: MutableList<ItemStack>): Player {
        val inventory = mockk<PlayerInventory>()
        every { inventory.addItem(*anyVararg()) } answers {
            given += args.flatMap { if (it is Array<*>) it.toList() else listOf(it) }.filterIsInstance<ItemStack>()
            HashMap()
        }
        val player = mockk<Player>()
        every { player.inventory } returns inventory
        return player
    }

    private fun resource(path: String): ByteArray =
        checkNotNull(javaClass.classLoader.getResourceAsStream(path)) { "Missing resource $path" }.use { it.readBytes() }

    /**
     * A stack the server decoded, of [amount] of [type], and the [clones] made of it. Neither it nor a clone answers
     * any call but its type, its amount, `hasItemMeta` and `clone`, so a change to its meta or data fails the test.
     */
    private class Decoded(val type: Material, val amount: Int) {
        val clones = mutableListOf<ItemStack>()
        val stack: ItemStack = stack(amount, record = true)

        private fun stack(initial: Int, record: Boolean): ItemStack {
            var current = initial
            val stack = mockk<ItemStack>()
            every { stack.type } returns type
            every { stack.amount } answers { current }
            every { stack.amount = any() } answers { current = firstArg() }
            every { stack.hasItemMeta() } returns false
            every { stack.clone() } answers { stack(current, record = false).also { if (record) clones += it } }
            return stack
        }
    }
}
