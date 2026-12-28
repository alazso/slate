package so.alaz.slate.command.sub

import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TierMutationSupportTest {
    @Test
    fun `renameTier updates reward tier references`() {
        val yaml = baseYaml()
        val state = TierMutationSupport.fromYaml(yaml)

        val result = TierMutationSupport.renameTier(state, "common", "starter")

        assertTrue(result.success)
        assertEquals("starter", state.rewardTierAssignments["reward-a"])
        assertTrue(state.tiers.containsKey("starter"))
        assertFalse(state.tiers.containsKey("common"))
    }

    @Test
    fun `deleteTier blocks referenced tiers`() {
        val yaml = baseYaml()
        val state = TierMutationSupport.fromYaml(yaml)

        val result = TierMutationSupport.deleteTier(state, "common")

        assertFalse(result.success)
        assertEquals(TierMutationSupport.Error.TIER_REFERENCED, result.error)
        assertEquals(listOf("reward-a"), result.referencedRewards)
    }

    @Test
    fun `writeToYaml rewrites tiers and prize assignments`() {
        val yaml = baseYaml()
        val state = TierMutationSupport.fromYaml(yaml)

        TierMutationSupport.setTierName(state, "rare", "Rare+")
        TierMutationSupport.setTierWeight(state, "rare", 9)
        TierMutationSupport.renameTier(state, "common", "starter")
        TierMutationSupport.writeToYaml(state, yaml)

        assertEquals("Rare+", yaml.getString("tiers.rare.name"))
        assertEquals(9, yaml.getInt("tiers.rare.weight"))
        assertEquals("starter", yaml.getString("prizes.reward-a.tier"))
        assertEquals("rare", yaml.getString("prizes.reward-b.tier"))
        assertFalse(yaml.contains("tiers.common"))
    }

    @Test
    fun `renaming the guaranteed tier of pity writes the new id to pity guaranteed-tier`() {
        val yaml = baseYaml().apply { set("pity.guaranteed-tier", "rare") }
        val state = TierMutationSupport.fromYaml(yaml)

        TierMutationSupport.renameTier(state, "rare", "epic")
        TierMutationSupport.writeToYaml(state, yaml)

        assertEquals("epic", yaml.getString("pity.guaranteed-tier"))
        assertEquals("epic", yaml.getString("prizes.reward-b.tier"))
    }

    @Test
    fun `writeToYaml adds no pity setting to a crate file without one`() {
        val yaml = baseYaml()
        val state = TierMutationSupport.fromYaml(yaml)

        TierMutationSupport.renameTier(state, "rare", "epic")
        TierMutationSupport.writeToYaml(state, yaml)

        assertFalse(yaml.contains("pity"))
    }

    @Test
    fun `assignReward moves a reward to a tier and refuses an unknown reward or tier`() {
        val state = TierMutationSupport.fromYaml(baseYaml())

        assertTrue(TierMutationSupport.assignReward(state, "reward-a", "rare").success)
        assertEquals(TierMutationSupport.Error.UNKNOWN_REWARD, TierMutationSupport.assignReward(state, "reward-c", "rare").error)
        assertEquals(TierMutationSupport.Error.UNKNOWN_TIER, TierMutationSupport.assignReward(state, "reward-b", "epic").error)

        assertEquals(listOf("reward-a", "reward-b"), TierMutationSupport.rewardsUsingTier(state, "rare"))
    }

    private fun baseYaml(): YamlConfiguration =
        YamlConfiguration().apply {
            set("tiers.common.name", "Common")
            set("tiers.common.weight", 5)
            set("tiers.rare.name", "Rare")
            set("tiers.rare.weight", 2)
            set("prizes.reward-a.tier", "common")
            set("prizes.reward-b.tier", "rare")
        }
}
