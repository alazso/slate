package so.alaz.slate.command.sub

import org.bukkit.Material
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.Prize
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.crate.PrizeTier
import so.alaz.slate.probability.SelectionDefinition
import so.alaz.slate.probability.SelectionMode
import so.alaz.slate.probability.SelectionStructure

class RewardMutationSupportTest {
    @Test
    fun `rename reward updates reward map key`() {
        val state = RewardMutationSupport.fromCrate(weightedCrate())
        val result = RewardMutationSupport.renameReward(state, "reward-a", "reward-renamed")
        assertTrue(result.success)
        assertTrue(state.rewards.containsKey("reward-renamed"))
        assertFalse(state.rewards.containsKey("reward-a"))
    }

    @Test
    fun `set chance rejects weighted mode`() {
        val state = RewardMutationSupport.fromCrate(weightedCrate())
        val result = RewardMutationSupport.setRewardChance(state, weightedCrate(), "reward-a", 10.0)
        assertFalse(result.success)
        assertEquals(RewardMutationSupport.Error.INVALID_MODE, result.error)
    }

    @Test
    fun `set tier rejects unknown tier`() {
        val crate = tieredCrate()
        val state = RewardMutationSupport.fromCrate(crate)
        val result = RewardMutationSupport.setRewardTier(state, crate, "reward-a", "unknown")
        assertFalse(result.success)
        assertEquals(RewardMutationSupport.Error.INVALID_TIER, result.error)
    }

    @Test
    fun `writeToYaml persists commands messages and items`() {
        val crate = weightedCrate()
        val state = RewardMutationSupport.fromCrate(crate)
        RewardMutationSupport.setCommands(state, "reward-a", listOf("say hello"))
        RewardMutationSupport.setMessages(state, "reward-a", listOf("<green>won</green>"))
        RewardMutationSupport.setItems(state, "reward-a", listOf(PrizeItem(material = "DIAMOND", amount = 2)))

        val yaml = YamlConfiguration()
        RewardMutationSupport.writeToYaml(state, yaml)

        assertEquals(listOf("say hello"), yaml.getStringList("prizes.reward-a.commands"))
        assertEquals(listOf("<green>won</green>"), yaml.getStringList("prizes.reward-a.messages"))
        val itemMap = yaml.getMapList("prizes.reward-a.items").firstOrNull().orEmpty()
        assertEquals("DIAMOND", itemMap["material"])
    }

    @Test
    fun `an item with model data and an item model is written under the names the key section uses and reads back`() {
        val crate = weightedCrate()
        val state = RewardMutationSupport.fromCrate(crate)
        val item = PrizeItem(
            material = "DIAMOND",
            amount = 1,
            customModelData = listOf(4f),
            itemModel = "minecraft:heart_of_the_sea",
        )
        RewardMutationSupport.setItems(state, "reward-a", listOf(item))

        val yaml = YamlConfiguration()
        RewardMutationSupport.writeToYaml(state, yaml)

        val itemMap = yaml.getMapList("prizes.reward-a.items").single()
        assertEquals(listOf("material", "amount", "custom-model-data", "item-model"), itemMap.keys.toList())
        assertEquals("minecraft:heart_of_the_sea", itemMap["item-model"])
        assertEquals(listOf(item), RewardMutationSupport.fromYaml(yaml).rewards.getValue("reward-a").items)
    }

    @Test
    fun `fromYaml names the items list of a prize whose custom item is refused`() {
        val yaml = YamlConfiguration()
        yaml.set("prizes.reward-a.weight", 1)
        yaml.set("prizes.reward-a.items", listOf(mapOf("item-id" to "craftengine:topaz")))

        val refused = assertThrows<RewardMutationSupport.RefusedItemsException> { RewardMutationSupport.fromYaml(yaml) }

        assertEquals("prizes.reward-a.items", refused.path)
        assertTrue(refused.message.orEmpty().contains("craftengine:<namespace>:<id>"), refused.message)
    }

    @Test
    fun `an item-id that names no custom item is written back unchanged`() {
        val yaml = YamlConfiguration()
        yaml.set(
            "prizes.reward-a.items",
            listOf(
                mapOf("material" to "DIAMOND", "item-id" to "gems:ruby"),
                mapOf("provider" to "vanilla", "material" to "EMERALD", "item-id" to "nexo:ruby"),
                mapOf("material" to "STONE", "item-id" to "nexo:ruby"),
            ),
        )
        val state = RewardMutationSupport.fromYaml(yaml)

        val written = YamlConfiguration()
        RewardMutationSupport.writeToYaml(state, written)

        val items = written.getMapList("prizes.reward-a.items")
        assertEquals("gems:ruby", items[0]["item-id"])
        assertFalse(items[0].containsKey("provider"))
        assertEquals("vanilla", items[1]["provider"])
        assertEquals("nexo:ruby", items[1]["item-id"])
        assertFalse(items[2].containsKey("provider"))
        assertEquals("nexo:ruby", items[2]["item-id"])
        assertEquals(state.rewards, RewardMutationSupport.fromYaml(written).rewards)
    }

    @Test
    fun `a percent crate prize is written with its chance and without a weight, and keeps its grants`() {
        val yaml = yaml(
            """
            selection:
              mode: percent
            prizes:
              coins:
                chance: 40
                # Paid through Vault.
                grants:
                  - type: currency
                    provider: vault
                    amount: 250.5
              gem:
                chance: 60
                items:
                  - DIAMOND
            """,
        )
        val grants = yaml.getMapList("prizes.coins.grants")
        val crate = percentCrate()
        val state = RewardMutationSupport.fromYaml(yaml)
        assertTrue(RewardMutationSupport.setRewardChance(state, crate, "coins", 30.0).success)
        assertTrue(RewardMutationSupport.setRewardChance(state, crate, "gem", 70.0).success)

        RewardMutationSupport.writeToYaml(state, yaml)

        assertFalse(yaml.contains("prizes.coins.weight"))
        assertFalse(yaml.contains("prizes.gem.weight"))
        assertEquals(30.0, yaml.getDouble("prizes.coins.chance"))
        assertEquals(70.0, yaml.getDouble("prizes.gem.chance"))
        assertEquals(grants, yaml.getMapList("prizes.coins.grants"))
        assertEquals(listOf("Paid through Vault."), yaml.getComments("prizes.coins.grants").map { it.trim() })
        assertEquals(setOf("chance", "grants"), yaml.getConfigurationSection("prizes.coins")?.getKeys(false))
    }

    @Test
    fun `a weighted crate prize is written with its weight and without a chance`() {
        val yaml = yaml(
            """
            prizes:
              reward-a:
                weight: 2
                chance: 10
                items:
                  - STONE
            """,
        )
        val state = RewardMutationSupport.fromYaml(yaml)
        assertTrue(RewardMutationSupport.setRewardWeight(state, weightedCrate(), "reward-a", 5).success)

        RewardMutationSupport.writeToYaml(state, yaml)

        assertEquals(5, yaml.getInt("prizes.reward-a.weight"))
        assertFalse(yaml.contains("prizes.reward-a.chance"))
    }

    @Test
    fun `writeToYaml leaves the prizes it does not change as they are written`() {
        val text = """
            prizes:
              coins:
                weight: 1
                grants:
                  - type: currency
                    amount: 100
              gem:
                # The rare one.
                weight: 3
                items:
                  - provider: vanilla
                    material: EMERALD
                    item-id: nexo:ruby
                    glint: true
        """
        val yaml = yaml(text)
        val state = RewardMutationSupport.fromYaml(yaml)
        assertTrue(RewardMutationSupport.setRewardWeight(state, weightedCrate(), "coins", 4).success)

        RewardMutationSupport.writeToYaml(state, yaml)

        val original = yaml(text)
        assertEquals(4, yaml.getInt("prizes.coins.weight"))
        assertEquals(original.getMapList("prizes.coins.grants"), yaml.getMapList("prizes.coins.grants"))
        assertEquals(original.getMapList("prizes.gem.items"), yaml.getMapList("prizes.gem.items"))
        assertEquals(setOf("weight", "items"), yaml.getConfigurationSection("prizes.gem")?.getKeys(false))
        assertEquals(listOf("The rare one."), yaml.getComments("prizes.gem.weight").map { it.trim() })
    }

    @Test
    fun `a renamed reward keeps its grants and comments under its new id`() {
        val yaml = yaml(
            """
            prizes:
              # Money.
              coins:
                weight: 1
                grants:
                  - type: currency
                    amount: 100
            """,
        )
        val grants = yaml.getMapList("prizes.coins.grants")
        val state = RewardMutationSupport.fromYaml(yaml)
        assertTrue(RewardMutationSupport.renameReward(state, "coins", "money").success)

        RewardMutationSupport.writeToYaml(state, yaml)

        assertNull(yaml.getConfigurationSection("prizes.coins"))
        assertEquals(grants, yaml.getMapList("prizes.money.grants"))
        assertEquals("coins", yaml.getString("prizes.money.name"))
        assertEquals(listOf("Money."), yaml.getComments("prizes.money").map { it.trim() })
    }

    @Test
    fun `two rewards that swap ids each keep their own grants`() {
        val yaml = yaml(
            """
            prizes:
              a:
                weight: 1
                grants:
                  - type: currency
                    amount: 1
              b:
                weight: 2
                grants:
                  - type: currency
                    amount: 2
            """,
        )
        val state = RewardMutationSupport.fromYaml(yaml)
        RewardMutationSupport.renameReward(state, "a", "tmp")
        RewardMutationSupport.renameReward(state, "b", "a")
        RewardMutationSupport.renameReward(state, "tmp", "b")

        RewardMutationSupport.writeToYaml(state, yaml)

        assertEquals(2, yaml.getInt("prizes.a.weight"))
        assertEquals(2, yaml.getMapList("prizes.a.grants").single()["amount"])
        assertEquals(1, yaml.getInt("prizes.b.weight"))
        assertEquals(1, yaml.getMapList("prizes.b.grants").single()["amount"])
    }

    @Test
    fun `a deleted reward is removed, and one created under its id has none of its settings`() {
        val yaml = yaml(
            """
            prizes:
              coins:
                weight: 1
                grants:
                  - type: currency
                    amount: 100
              gem:
                weight: 1
                items:
                  - DIAMOND
            """,
        )
        val crate = weightedCrate()
        val state = RewardMutationSupport.fromYaml(yaml)
        assertTrue(RewardMutationSupport.deleteReward(state, "gem").success)
        assertTrue(RewardMutationSupport.deleteReward(state, "coins").success)
        assertTrue(RewardMutationSupport.createReward(state, crate, "coins").success)

        RewardMutationSupport.writeToYaml(state, yaml)

        assertEquals(setOf("coins"), yaml.getConfigurationSection("prizes")?.getKeys(false))
        assertFalse(yaml.contains("prizes.coins.grants"))
        assertEquals(1, yaml.getInt("prizes.coins.weight"))
        assertEquals(listOf("CHEST"), yaml.getList("prizes.coins.items"))
    }

    @Test
    fun `removing the last item of a reward with a message removes its items list`() {
        val yaml = yaml(
            """
            prizes:
              gem:
                weight: 1
                items:
                  - DIAMOND
                messages:
                  - won
            """,
        )
        val state = RewardMutationSupport.fromYaml(yaml)
        assertTrue(RewardMutationSupport.setItems(state, "gem", emptyList()).success)

        RewardMutationSupport.writeToYaml(state, yaml)

        assertFalse(yaml.contains("prizes.gem.items"))
        assertEquals(listOf("won"), yaml.getStringList("prizes.gem.messages"))
    }

    @Test
    fun `an empty items list is refused for a reward with nothing else unless it has grants`() {
        val state = RewardMutationSupport.fromCrate(weightedCrate())

        assertEquals(
            RewardMutationSupport.Error.CONTENT_REQUIRED,
            RewardMutationSupport.setItems(state, "reward-a", emptyList()).error,
        )
        assertEquals(listOf(PrizeItem(material = "STONE")), state.rewards.getValue("reward-a").items)
        assertTrue(RewardMutationSupport.setItems(state, "reward-a", emptyList(), hasGrants = true).success)
    }

    @Test
    fun `the last command or message of a reward is removed only when the reward keeps an item, command, message or grant`() {
        val state = RewardMutationSupport.fromYaml(
            yaml(
                """
                prizes:
                  cmd:
                    weight: 1
                    commands:
                      - say hi
                  msg:
                    weight: 1
                    messages:
                      - won
                  both:
                    weight: 1
                    commands:
                      - say hi
                    messages:
                      - won
                """,
            ),
        )
        val required = RewardMutationSupport.Error.CONTENT_REQUIRED

        assertEquals(required, RewardMutationSupport.setCommands(state, "cmd", listOf(" ")).error)
        assertEquals(listOf("say hi"), state.rewards.getValue("cmd").commands)
        assertTrue(RewardMutationSupport.setCommands(state, "cmd", emptyList(), hasGrants = true).success)
        assertEquals(required, RewardMutationSupport.setMessages(state, "msg", emptyList()).error)
        assertEquals(listOf("won"), state.rewards.getValue("msg").messages)
        assertTrue(RewardMutationSupport.setMessages(state, "msg", emptyList(), hasGrants = true).success)
        assertTrue(RewardMutationSupport.setCommands(state, "both", emptyList()).success)
        assertEquals(required, RewardMutationSupport.setMessages(state, "both", emptyList()).error)
        assertEquals(listOf("won"), state.rewards.getValue("both").messages)
    }

    private fun yaml(text: String): YamlConfiguration =
        YamlConfiguration().apply { loadFromString(text.trimIndent()) }

    private fun percentCrate(): CrateDefinition =
        weightedCrate().copy(
            selection = SelectionDefinition(mode = SelectionMode.PERCENT, structure = SelectionStructure.FLAT),
        )

    private fun weightedCrate(): CrateDefinition =
        CrateDefinition(
            id = "alpha",
            name = "Alpha",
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
            selection = SelectionDefinition(mode = SelectionMode.WEIGHTED, structure = SelectionStructure.FLAT),
            prizes = listOf(
                Prize(
                    id = "reward-a",
                    name = "Reward A",
                    tier = null,
                    weight = 2,
                    chance = null,
                    broadcast = false,
                    broadcastMessage = "",
                    items = listOf(PrizeItem(material = "STONE")),
                    commands = emptyList(),
                    messages = emptyList(),
                ),
            ),
        )

    private fun tieredCrate(): CrateDefinition =
        weightedCrate().copy(
            selection = SelectionDefinition(mode = SelectionMode.WEIGHTED, structure = SelectionStructure.TIERS),
            tiers = mapOf("common" to PrizeTier(id = "common", displayName = "Common", weight = 1)),
            prizes = weightedCrate().prizes.map { it.copy(tier = "common") },
        )
}
