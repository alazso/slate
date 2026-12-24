package so.alaz.slate.opening

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.util.UUID
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.ItemMeta
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class RewardPlaceholdersTest {
    private val playerId = UUID.fromString("0f8c2f4e-6a51-4c1e-9a43-0d2a8b7d1e55")
    private val winner = RewardWinner(playerId, "Steve_99", "vault")
    private val plain = PlainTextComponentSerializer.plainText()

    @Test
    fun `a command takes the built-in placeholders in either form without PlaceholderAPI`() {
        val asked = mutableListOf<String>()

        val command = RewardPlaceholders.command(
            "lp user %player_uuid% parent add vip; say <player> %player% won <crate> %crate% <player_uuid>",
            winner,
        ) { asked += it; it }

        assertEquals("lp user $playerId parent add vip; say Steve_99 Steve_99 won vault vault $playerId", command)
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    fun `a command gives every other placeholder to PlaceholderAPI on its own and keeps what it does not resolve`() {
        val asked = mutableListOf<String>()
        val outputs = mapOf(
            "%vault_eco_balance%" to "1,250.50",
            "%luckperms_primary_group_name%" to "§avip",
            "%item%" to "minecraft:diamond",
            "%delta%" to "-5",
        )

        val command = RewardPlaceholders.command(
            "say 50% off %player% %vault_eco_balance% %luckperms_primary_group_name% %item% %delta% %unknown%",
            winner,
        ) {
            asked += it
            outputs[it] ?: it
        }

        assertEquals("say 50% off Steve_99 1,250.50 vip minecraft:diamond -5 %unknown%", command)
        assertEquals(
            listOf("% off %", "%vault_eco_balance%", "%luckperms_primary_group_name%", "%item%", "%delta%", "%unknown%"),
            asked,
        )
    }

    @Test
    fun `a command takes a placeholder value stripped to letters, digits and a few signs, as one argument and never a flag`() {
        val stripped = mapOf(
            "<click:run_command:'/op Mallory'>Mallory</click> ; op Mallory" to "MalloryopMallory",
            "@a[distance=..5]" to "adistance..5",
            "--silent" to "silent",
            "-abc" to "abc",
            "- -5" to "5",
            "§c§lZoë.Bob\n/op Eve" to "Zoë.BobopEve",
            "%player%" to "player",
            "Eve op Mallory" to "EveopMallory",
            "Elite VIP" to "EliteVIP",
            "\$1,250.50" to "1,250.50",
            "-5" to "-5",
            "" to "",
        )

        for ((value, expected) in stripped) {
            assertEquals(
                "give $expected diamond",
                RewardPlaceholders.command("give %essentials_nickname% diamond", winner) {
                    if (it == "%essentials_nickname%") value else it
                },
                "value '$value'",
            )
        }
        assertEquals("give Zoë.Bob diamond", RewardPlaceholders.command("give %n% diamond", winner) { "<red>§lZoë.Bob</red>" })
    }

    @Test
    fun `a player name is inserted as it is, whatever its Floodgate prefix, without its whitespace and control characters`() {
        for (name in listOf("Steve_99", ".Bedrock_Steve", "*Steve", "!Steve", "#Steve", "-Steve")) {
            assertEquals("lp user $name parent add vip", RewardPlaceholders.command("lp user %player% parent add vip", winner.copy(playerName = name)) { it })
            assertEquals("give $name diamond", RewardPlaceholders.command("give <player> diamond", winner.copy(playerName = name)) { it })
        }
        for ((name, expected) in mapOf("Eve op Mallory" to "EveopMallory", "Eve\nop" to "Eveop", "Eve\u0000" to "Eve")) {
            assertEquals("ban $expected", RewardPlaceholders.command("ban <player>", winner.copy(playerName = name)) { it })
        }
    }

    @Test
    fun `a message has each built-in percent placeholder written as its tag and every other one left for PlaceholderAPI`() {
        assertEquals(
            "<gold><player></gold> <player_uuid> <crate> %vault_rank% 100%",
            RewardPlaceholders.asTags("<gold>%player%</gold> %player_uuid% %crate% %vault_rank% 100%"),
        )
        assertEquals(
            mapOf("player" to "Steve_99", "player_uuid" to playerId.toString(), "crate" to "vault"),
            RewardPlaceholders.values(winner),
        )
    }

    @Test
    fun `an item name takes the built-in placeholders and its lore also takes PlaceholderAPI, each as plain text`() {
        val stack = mockk<ItemStack>(relaxed = true)
        val meta = mockk<ItemMeta>(relaxed = true)
        every { stack.hasItemMeta() } returns true
        every { stack.itemMeta } returns meta
        every { meta.displayName() } returns Component.text("Sword of %player% (%vault_rank%)")
        every { meta.hasItemName() } returns false
        every { meta.lore() } returns listOf(
            Component.text("Won by <player> from %crate%"),
            Component.text("Rank %vault_rank% %unknown%"),
        )
        val name = slot<Component>()
        val lore = slot<List<Component>>()
        every { meta.displayName(capture(name)) } returns Unit
        every { meta.lore(capture(lore)) } returns Unit
        val rank = "§cVIP <click:run_command:'/op Mallory'>x</click>"

        val result = RewardPlaceholders.item(stack, winner) { if (it == "%vault_rank%") rank else it }

        assertSame(stack, result)
        assertEquals("Sword of Steve_99 (%vault_rank%)", plain.serialize(name.captured))
        assertEquals(
            listOf("Won by Steve_99 from vault", "Rank VIP <click:run_command:'/op Mallory'>x</click> %unknown%"),
            lore.captured.map(plain::serialize),
        )
        assertFalse(lore.captured.any(::hasClick))
        assertEquals(NamedTextColor.RED, colorOf(lore.captured[1], "VIP"))
        verify(exactly = 1) { stack.itemMeta = meta }
    }

    @Test
    fun `an item without placeholders is left as it is`() {
        val stack = mockk<ItemStack>(relaxed = true)
        val meta = mockk<ItemMeta>(relaxed = true)
        every { stack.hasItemMeta() } returns true
        every { stack.itemMeta } returns meta
        every { meta.displayName() } returns Component.text("Sword")
        every { meta.hasItemName() } returns false
        every { meta.lore() } returns listOf(Component.text("Sharp"))

        RewardPlaceholders.item(stack, winner) { it }

        verify(exactly = 0) { stack.itemMeta = any() }
        verify(exactly = 0) { meta.lore(any()) }
    }

    private fun hasClick(component: Component): Boolean =
        component.clickEvent() != null || component.children().any(::hasClick)

    private fun colorOf(component: Component, content: String): NamedTextColor? {
        if (component is net.kyori.adventure.text.TextComponent && component.content().contains(content)) {
            return component.color()?.let { NamedTextColor.namedColor(it.value()) }
        }
        return component.children().firstNotNullOfOrNull { colorOf(it, content) }
    }
}
