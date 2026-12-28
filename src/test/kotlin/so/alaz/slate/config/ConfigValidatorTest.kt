package so.alaz.slate.config

import java.io.File
import java.io.InputStreamReader
import kotlin.io.path.createTempFile
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.taffy.platform.Durations

class ConfigValidatorTest {
    private val validator = ConfigValidator()

    @Test
    fun `collects multiple errors from invalid crate config`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "")
        yaml.set("required-keys", 0)
        yaml.set("max-pulls", -2)
        yaml.set("cooldown", "bad")
        yaml.set("key.material", "NOT_A_MATERIAL")

        val result = validator.validate(file, yaml)
        assertFalse(result.isValid)
        assertTrue(result.errors.size >= 4)
    }

    @Test
    fun `cooldown accepts every unit Durations reads`() {
        listOf("0s", "250ms", "90s", "30m", "12h", "1d", "2H", " 45s ").forEach { cooldown ->
            val result = validator.validate(createTempFile(suffix = ".yml").toFile(), crateWithCooldown(cooldown))
            assertTrue(result.errors.none { it.keyPath == "cooldown" }, "$cooldown: ${result.errors}")
        }
    }

    @Test
    fun `cooldown rejects what Durations rejects and names the accepted form`() {
        listOf("-5s", "+5s", "1.5h", "5 m", "90", "1h30m", "PT1H", "bad").forEach { cooldown ->
            val result = validator.validate(createTempFile(suffix = ".yml").toFile(), crateWithCooldown(cooldown))
            val error = result.errors.singleOrNull { it.keyPath == "cooldown" }
            assertEquals("cooldown must be ${Durations.EXPECTED}", error?.message, cooldown)
        }
    }

    @Test
    fun `valid root config passes`() {
        val file = File("config.yml")
        val yaml = YamlConfiguration()
        yaml.set("config-version", 1)
        yaml.set("database.type", "sqlite")
        yaml.set("max-bulk-open-amount", 10)
        val result = validator.validate(file, yaml)
        assertTrue(result.isValid)
    }

    @Test
    fun `keys inventory-full accepts drop and virtual and rejects any other value`() {
        val file = File("config.yml")
        fun errors(value: Any?): List<String> {
            val yaml = YamlConfiguration()
            yaml.set("config-version", 3)
            yaml.set("database.type", "sqlite")
            yaml.set("keys.inventory-full", value)
            return validator.validate(file, yaml).errors.filter { it.keyPath == "keys.inventory-full" }.map { it.message }
        }

        listOf(null, "drop", "virtual", "VIRTUAL", " drop ").forEach { assertEquals(emptyList<String>(), errors(it), "$it") }
        listOf("delete", "", "physical", 1, true).forEach {
            assertEquals(listOf("keys.inventory-full must be drop or virtual"), errors(it), "$it")
        }
    }

    @Test
    fun `root config rejects invalid config version`() {
        val file = File("config.yml")
        val yaml = YamlConfiguration()
        yaml.set("config-version", 0)
        yaml.set("database.type", "sqlite")
        yaml.set("max-bulk-open-amount", 10)
        val result = validator.validate(file, yaml)
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it.keyPath == "config-version" })
    }

    @Test
    fun `root config rejects invalid gui menu rows`() {
        val file = File("config.yml")
        val yaml = YamlConfiguration()
        yaml.set("config-version", 1)
        yaml.set("database.type", "sqlite")
        yaml.set("max-bulk-open-amount", 10)
        yaml.set("gui.menu.rows", 8)
        val result = validator.validate(file, yaml)
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it.keyPath == "gui.menu.rows" })
    }

    @Test
    fun `root config rejects non positive max bulk open`() {
        val file = File("config.yml")
        val yaml = YamlConfiguration()
        yaml.set("database.type", "sqlite")
        yaml.set("max-bulk-open-amount", 0)
        val result = validator.validate(file, yaml)
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it.keyPath == "max-bulk-open-amount" })
    }

    @Test
    fun `root config rejects non positive anchor break confirmation window`() {
        val file = File("config.yml")
        val yaml = YamlConfiguration()
        yaml.set("database.type", "sqlite")
        yaml.set("max-bulk-open-amount", 10)
        yaml.set("anchors.break-confirmation.window-seconds", 0)
        val result = validator.validate(file, yaml)
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it.keyPath == "anchors.break-confirmation.window-seconds" })
    }

    @Test
    fun `root config ignores the currency keys of an older config`() {
        val yaml = YamlConfiguration()
        yaml.set("config-version", 1)
        yaml.set("database.type", "sqlite")
        yaml.set("max-bulk-open-amount", 10)
        yaml.set("currency.default-provider", "ledger")
        yaml.set("currency.default-currency", "BadCurrency")
        yaml.set("currency.format.standard", "mars")
        val result = validator.validate(File("config.yml"), yaml)
        assertTrue(result.isValid, result.errors.toString())
    }

    @Test
    fun `shipped config passes validation and keeps only the vault switch under currency`() {
        val stream = requireNotNull(javaClass.getResourceAsStream("/config.yml"))
        val yaml = InputStreamReader(stream, Charsets.UTF_8).use(YamlConfiguration::loadConfiguration)
        val result = validator.validate(File("config.yml"), yaml)
        assertTrue(result.isValid, result.errors.toString())
        assertEquals(setOf("currency.vault", "currency.vault.enabled"), yaml.getConfigurationSection("currency")!!.getKeys(true).map { "currency.$it" }.toSet())
    }

    @Test
    fun `invalid key custom-model-data type fails validation`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("key.custom-model-data", "bad-value")
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.messages", listOf("<green>ok</green>"))

        val result = validator.validate(file, yaml)
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it.keyPath == "key.custom-model-data" })
    }

    @Test
    fun `malformed key item-model emits warning`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("key.item-model", "INVALID*VALUE")
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.messages", listOf("<green>ok</green>"))

        val result = validator.validate(file, yaml)
        assertTrue(result.warnings.any { it.keyPath == "key.item-model" })
    }

    @Test
    fun `invalid key provider fails validation`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("key.provider", "invalid")
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.messages", listOf("<green>ok</green>"))

        val result = validator.validate(file, yaml)
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it.keyPath == "key.provider" })
    }

    @Test
    fun `nexo provider requires key item-id`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("key.provider", "nexo")
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.messages", listOf("<green>ok</green>"))

        val result = validator.validate(file, yaml)
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it.keyPath == "key.item-id" })
    }

    @Test
    fun `itemsadder provider requires key item-id`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("key.provider", "itemsadder")
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.messages", listOf("<green>ok</green>"))

        val result = validator.validate(file, yaml)
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it.keyPath == "key.item-id" })
    }

    @Test
    fun `itemsadder provider with key item-id passes strict key validation`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("key.provider", "itemsadder")
        yaml.set("key.item-id", "itemsadder:keys/demo_key")
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.messages", listOf("<green>ok</green>"))

        val result = validator.validate(file, yaml)
        assertTrue(result.errors.none { it.keyPath == "key.provider" || it.keyPath == "key.item-id" })
    }

    @Test
    fun `a craftengine key id without a namespace is a load error naming the expected form`() {
        val yaml = crateWithCooldown("0s")
        yaml.set("key.provider", "craftengine")
        yaml.set("key.item-id", "topaz")

        val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

        val error = result.errors.single { it.keyPath == "key.item-id" }
        assertEquals(
            "key.item-id: 'craftengine:topaz' has no namespace; expected craftengine:<namespace>:<id>, " +
                "such as craftengine:default:topaz",
            error.message,
        )
    }

    @Test
    fun `a key item-id that names its plugin needs no key provider, as a reward item-id needs none`() {
        val yaml = crateWithCooldown("0s")
        yaml.set("key.item-id", "craftengine:topaz")

        val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

        assertEquals(
            "key.item-id: 'craftengine:topaz' has no namespace; expected craftengine:<namespace>:<id>, " +
                "such as craftengine:default:topaz",
            result.errors.single { it.keyPath == "key.item-id" }.message,
        )
        yaml.set("key.item-id", "nexo:ruby")
        val valid = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)
        assertTrue(valid.errors.none { it.keyPath.startsWith("key.") }, valid.errors.toString())
        assertTrue(valid.warnings.none { it.keyPath.startsWith("key.") }, valid.warnings.toString())
    }

    @Test
    fun `a key item-id that names no plugin is ignored with a warning, worded for a missing or a vanilla provider`() {
        val yaml = crateWithCooldown("0s")
        yaml.set("key.item-id", "ruby")

        val missing = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)
        yaml.set("key.provider", "vanilla")
        val vanilla = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

        assertEquals(
            "key.item-id 'ruby' names no item plugin and is ignored; write it as <plugin>:<id>, such as nexo:ruby, " +
                "or set key.provider",
            missing.warnings.single { it.keyPath == "key.item-id" }.message,
        )
        assertEquals(
            "key.item-id is ignored when key.provider is vanilla",
            vanilla.warnings.single { it.keyPath == "key.item-id" }.message,
        )
        assertTrue(missing.errors.none { it.keyPath.startsWith("key.") }, missing.errors.toString())
    }

    @Test
    fun `a craftengine key id with a namespace passes`() {
        val yaml = crateWithCooldown("0s")
        yaml.set("key.provider", "craftengine")
        yaml.set("key.item-id", "craftengine:default:topaz")

        val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

        assertTrue(result.errors.none { it.keyPath.startsWith("key.") }, result.errors.toString())
    }

    @Test
    fun `a key of every provider and alias passes in each id form`() {
        val keys = listOf(
            "nexo" to "ruby_key",
            "itemsadder" to "keys:ruby_key",
            "ia" to "ia:keys:ruby_key",
            "oraxen" to "ruby_key",
            "oraxen" to "oraxen:ruby_key",
            "craftengine" to "default:ruby_key",
            "mmoitems" to "MISCELLANEOUS:CRATE_KEY",
            "mmoitems" to "mmoitems:MISCELLANEOUS:CRATE_KEY",
            "headdatabase" to "1234",
            "hdb" to "1234",
            "hdb" to "hdb:1234",
            "HeadDatabase" to "headdatabase:1234",
        )
        keys.forEach { (provider, id) ->
            val yaml = crateWithCooldown("0s")
            yaml.set("key.provider", provider)
            yaml.set("key.item-id", id)

            val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

            assertTrue(result.errors.none { it.keyPath.startsWith("key.") }, "$provider $id: ${result.errors}")
        }
    }

    @Test
    fun `an oraxen, mmoitems or headdatabase key without an id names the expected form`() {
        val expected = mapOf(
            "oraxen" to "oraxen:<id>",
            "mmoitems" to "mmoitems:<TYPE>:<ID>",
            "hdb" to "hdb:<id>",
        )
        expected.forEach { (provider, form) ->
            val yaml = crateWithCooldown("0s")
            yaml.set("key.provider", provider)

            val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

            val error = result.errors.single { it.keyPath == "key.item-id" }
            assertEquals(
                "key.item-id is required when key.provider is '${provider.replace("hdb", "headdatabase")}'; expected $form",
                error.message,
            )
        }
    }

    @Test
    fun `an mmoitems key id without a type is a load error naming the expected form`() {
        val yaml = crateWithCooldown("0s")
        yaml.set("key.provider", "mmoitems")
        yaml.set("key.item-id", "CRATE_KEY")

        val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

        val error = result.errors.single { it.keyPath == "key.item-id" }
        assertEquals(
            "key.item-id: 'mmoitems:CRATE_KEY' has no item type; expected mmoitems:<TYPE>:<ID>, " +
                "such as mmoitems:SWORD:CUTLASS",
            error.message,
        )
    }

    @Test
    fun `an unknown key provider names every provider and alias`() {
        val yaml = crateWithCooldown("0s")
        yaml.set("key.provider", "mythic")

        val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

        val error = result.errors.single { it.keyPath == "key.provider" }
        assertEquals(
            "key.provider must be one of: vanilla, nexo, itemsadder (or ia), oraxen, craftengine, mmoitems, " +
                "headdatabase (or hdb)",
            error.message,
        )
    }

    @Test
    fun `a reward craftengine id without a namespace is a load error naming the expected form`() {
        val yaml = crateWithCooldown("0s")
        yaml.set("prizes.p1.items", listOf(mapOf("provider" to "craftengine", "item-id" to "topaz")))

        val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

        val error = result.errors.single { it.keyPath == "prizes.p1.items[0].item-id" }
        assertTrue(error.message.contains("craftengine:<namespace>:<id>"), error.message)
        assertTrue(result.errors.none { it.keyPath == "prizes.p1.items[0]" }, result.errors.toString())
    }

    @Test
    fun `a reward mmoitems id without a type is a load error naming the expected form`() {
        val yaml = crateWithCooldown("0s")
        yaml.set("prizes.p1.items", listOf(mapOf("item-id" to "mmoitems:CUTLASS")))

        val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

        val error = result.errors.single { it.keyPath == "prizes.p1.items[0].item-id" }
        assertEquals(
            "prizes.p1.items[0].item-id: 'mmoitems:CUTLASS' has no item type; expected mmoitems:<TYPE>:<ID>, " +
                "such as mmoitems:SWORD:CUTLASS",
            error.message,
        )
    }

    @Test
    fun `reward items of every plugin in either form pass`() {
        val yaml = crateWithCooldown("0s")
        yaml.set(
            "prizes.p1.items",
            listOf(
                mapOf("item-id" to "nexo:ruby"),
                mapOf("item-id" to "ia:gems:ruby"),
                mapOf("provider" to "itemsadder", "item-id" to "gems:ruby"),
                mapOf("item-id" to "oraxen:ruby"),
                mapOf("provider" to "craftengine", "item-id" to "default:topaz"),
                mapOf("item-id" to "mmoitems:SWORD:CUTLASS"),
                mapOf("item-id" to "hdb:1234"),
            ),
        )

        val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

        assertTrue(result.errors.none { it.keyPath.startsWith("prizes.p1.items") }, result.errors.toString())
    }

    @Test
    fun `a reward provider that names no item plugin is an error under the provider key path`() {
        val yaml = crateWithCooldown("0s")
        yaml.set("prizes.p1.items", listOf(mapOf("provider" to "mythic", "item-id" to "ruby")))

        val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

        val error = result.errors.single { it.keyPath == "prizes.p1.items[0].provider" }
        assertTrue(error.message.contains("'mythic' names no item plugin"), error.message)
        assertTrue(result.errors.none { it.keyPath == "prizes.p1.items[0].item-id" }, result.errors.toString())
    }

    @Test
    fun `a reward item-model that is not a namespaced key is ignored with a warning`() {
        val yaml = crateWithCooldown("0s")
        yaml.set(
            "prizes.p1.items",
            listOf(mapOf("material" to "DIAMOND", "item-model" to "INVALID*VALUE"), mapOf("material" to "DIAMOND", "item-model" to "minecraft:diamond")),
        )

        val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

        assertTrue(result.errors.none { it.keyPath.startsWith("prizes.p1.items") }, result.errors.toString())
        assertEquals(
            listOf("prizes.p1.items[0].item-model"),
            result.warnings.filter { it.keyPath.startsWith("prizes.p1.items") }.map { it.keyPath },
        )
    }

    @Test
    fun `a reward custom-model-data that is not a number or a list of numbers is named in a warning`() {
        val yaml = crateWithCooldown("0s")
        yaml.set(
            "prizes.p1.items",
            listOf(
                mapOf("material" to "DIAMOND", "custom-model-data" to 26301),
                mapOf("material" to "DIAMOND", "custom-model-data" to listOf(1, 2.5)),
                mapOf("material" to "DIAMOND", "custom-model-data" to "26301"),
                mapOf("material" to "DIAMOND", "custom-model-data" to listOf(1, "two")),
            ),
        )

        val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

        assertTrue(result.errors.none { it.keyPath.startsWith("prizes.p1.items") }, result.errors.toString())
        assertEquals(
            listOf("prizes.p1.items[2].custom-model-data", "prizes.p1.items[3].custom-model-data"),
            result.warnings.filter { it.keyPath.startsWith("prizes.p1.items") }.map { it.keyPath },
        )
    }

    @Test
    fun `a reward item-id that names no plugin beside a material is ignored with a warning`() {
        val yaml = crateWithCooldown("0s")
        yaml.set("prizes.p1.items", listOf(mapOf("material" to "DIAMOND", "item-id" to "gems:ruby")))

        val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

        assertTrue(result.errors.none { it.keyPath.startsWith("prizes.p1.items") }, result.errors.toString())
        assertTrue(result.warnings.any { it.keyPath == "prizes.p1.items[0].item-id" }, result.warnings.toString())
    }

    @Test
    fun `percent mode requires chance total to equal 100 when empty disabled`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("selection.mode", "percent")
        yaml.set("selection.structure", "flat")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("prizes.p1.chance", 70.0)
        yaml.set("prizes.p1.messages", listOf("ok"))
        yaml.set("prizes.p2.chance", 20.0)
        yaml.set("prizes.p2.messages", listOf("ok"))

        val result = validator.validate(file, yaml)
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it.keyPath == "prizes" && it.message.contains("total chance") })
    }

    @Test
    fun `tiered weighted requires reward tiers and tier weights`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("selection.mode", "weighted")
        yaml.set("selection.structure", "tiers")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("tiers.common.weight", 100)
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.messages", listOf("ok"))

        val result = validator.validate(file, yaml)
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it.keyPath == "prizes.p1.tier" })
    }

    @Test
    fun `pity on a tiered crate whose guaranteed tier has rewards passes`() {
        val result = validator.validate(createTempFile(suffix = ".yml").toFile(), tieredPityCrate(guaranteedTier = "rare"))

        assertTrue(result.isValid, result.errors.toString())
    }

    @Test
    fun `pity on a flat crate is rejected with the fix`() {
        val yaml = crateWithCooldown("0s")
        yaml.set("pity.enabled", true)
        yaml.set("pity.opens-required", 10)
        yaml.set("pity.guaranteed-tier", "rare")

        val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

        val error = result.errors.single { it.keyPath.startsWith("pity") }
        assertEquals("pity.enabled", error.keyPath)
        assertTrue(error.message.contains("set selection.structure to tiers"), error.message)
        assertTrue(error.message.contains("set pity.enabled to false"), error.message)
    }

    @Test
    fun `disabled pity on a flat crate passes`() {
        val yaml = crateWithCooldown("0s")
        yaml.set("pity.enabled", false)
        yaml.set("pity.guaranteed-tier", "rare")

        assertTrue(validator.validate(createTempFile(suffix = ".yml").toFile(), yaml).isValid)
    }

    @Test
    fun `a guaranteed tier with no rewards is rejected with the tiers that have rewards`() {
        val yaml = tieredPityCrate(guaranteedTier = "legendary")
        yaml.set("tiers.legendary.weight", 1)

        val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

        val error = result.errors.single { it.keyPath == "pity.guaranteed-tier" }
        assertEquals(
            "pity.guaranteed-tier 'legendary' has no rewards; add a reward with tier: legendary, or set it to one of common, rare",
            error.message,
        )
    }

    @Test
    fun `a guaranteed tier that is not a tier, or is not set, is rejected with the fix`() {
        val unknown = validator.validate(createTempFile(suffix = ".yml").toFile(), tieredPityCrate(guaranteedTier = "mythic"))
        assertEquals(
            "pity.guaranteed-tier 'mythic' is not a tier of this crate; set it to one of common, rare, " +
                "or add 'mythic' under tiers with at least one reward",
            unknown.errors.single { it.keyPath == "pity.guaranteed-tier" }.message,
        )

        val unset = validator.validate(createTempFile(suffix = ".yml").toFile(), tieredPityCrate(guaranteedTier = null))
        assertEquals(
            "pity.guaranteed-tier is required when pity is enabled; set it to one of common, rare",
            unset.errors.single { it.keyPath == "pity.guaranteed-tier" }.message,
        )
    }

    @Test
    fun `seasonal crate requires valid windows`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("state", "seasonal")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.messages", listOf("ok"))

        val result = validator.validate(file, yaml)
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it.keyPath == "seasonal.windows" })
    }

    @Test
    fun `requirements reject blank permission nodes`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("requirements.permissions.open", listOf(" ", "slate.crate.demo.open"))
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.messages", listOf("ok"))

        val result = validator.validate(file, yaml)
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it.keyPath == "requirements.permissions.open" })
    }

    @Test
    fun `preview rejects out of bounds content slots`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.messages", listOf("ok"))
        yaml.set("preview.rows", 3)
        yaml.set("preview.content-slots", "10-50")

        val result = validator.validate(file, yaml)
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it.keyPath == "preview.content-slots" })
    }

    @Test
    fun `animation rejects invalid template`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.messages", listOf("ok"))
        yaml.set("animation.enabled", true)
        yaml.set("animation.template", "roulette")

        val result = validator.validate(file, yaml)
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it.keyPath == "animation.template" })
    }

    @Test
    fun `animation rejects non positive spin speed multiplier`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.messages", listOf("ok"))
        yaml.set("animation.enabled", true)
        yaml.set("animation.template", "csgo")
        yaml.set("animation.spin-speed-multiplier", 0.0)

        val result = validator.validate(file, yaml)
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it.keyPath == "animation.spin-speed-multiplier" })
    }

    @Test
    fun `animation warns about sound volume and pitch out of range`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.messages", listOf("ok"))
        yaml.set("animation.enabled", true)
        yaml.set("animation.template", "csgo")
        yaml.set("animation.sound-tick-volume", -1.0)
        yaml.set("animation.sound-tick-pitch", 1.2)
        yaml.set("animation.sound-reveal-pitch", 2.5)
        yaml.set("animation.sound-tick-pitch-rise", 4.0)
        yaml.set("animation.sound-reveal-volume", "loud")

        val result = validator.validate(file, yaml)
        val warned = result.warnings.map { it.keyPath }.toSet()
        assertTrue("animation.sound-tick-volume" in warned)
        assertTrue("animation.sound-reveal-pitch" in warned)
        assertTrue("animation.sound-tick-pitch-rise" in warned)
        assertTrue("animation.sound-reveal-volume" in warned)
        assertFalse("animation.sound-tick-pitch" in warned)
    }

    @Test
    fun `animation rejects non positive reveal tail ticks`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.messages", listOf("ok"))
        yaml.set("animation.enabled", true)
        yaml.set("animation.template", "csgo")
        yaml.set("animation.reveal-tail-ticks", 0)

        val result = validator.validate(file, yaml)
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it.keyPath == "animation.reveal-tail-ticks" })
    }

    @Test
    fun `serialized reward item map is accepted`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("selection.mode", "weighted")
        yaml.set("selection.structure", "flat")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.items", listOf(mapOf("serialized" to "dGVzdA==")))

        val result = validator.validate(file, yaml)
        assertTrue(result.isValid)
    }

    @Test
    fun `invalid left click action fails crate validation`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.messages", listOf("ok"))
        yaml.set("left-click", "launch-rocket")

        val result = validator.validate(file, yaml)
        assertFalse(result.isValid)
        assertTrue(result.errors.any { it.keyPath == "left-click" })
    }

    @Test
    fun `crate config validates currency costs and grants`() {
        val file = createTempFile(suffix = ".yml").toFile()
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("costs", listOf(mapOf("type" to "currency", "provider" to "vault", "currency" to "money", "amount" to 25)))
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.grants", listOf(mapOf("type" to "currency", "provider" to "default", "currency" to "money", "amount" to 100)))

        val result = validator.validate(file, yaml)
        assertTrue(result.isValid)
    }

    @Test
    fun `crate config accepts a currency cost and grant with no provider, no currency and a decimal amount`() {
        val yaml = currencyCrate(costAmount = "12.50", grantAmount = 0.0001)

        val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

        assertTrue(result.isValid, result.errors.toString())
    }

    @Test
    fun `crate config rejects a provider other than vault and names the key`() {
        val yaml = currencyCrate()
        yaml.set("costs", listOf(mapOf("type" to "currency", "provider" to "slate", "amount" to 25)))
        yaml.set("prizes.p1.grants", listOf(mapOf("type" to "currency", "provider" to "playerpoints", "amount" to 100)))

        val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

        assertFalse(result.isValid)
        val costError = result.errors.single { it.keyPath == "costs[0].provider" }
        assertTrue(costError.message.contains("leave provider out, or set it to 'vault'"), costError.message)
        assertTrue(result.errors.any { it.keyPath == "prizes.p1.grants[0].provider" })
    }

    @Test
    fun `crate config rejects an amount that is not positive or rounds to zero and names the file and the key`() {
        val file = createTempFile(suffix = ".yml").toFile()
        listOf<Any>(0, -5, "0.00004", "abc", "NaN", 0.00004).forEach { amount ->
            val yaml = currencyCrate()
            yaml.set("costs", listOf(mapOf("type" to "currency", "amount" to amount)))
            yaml.set("prizes.p1.grants", listOf(mapOf("type" to "currency", "amount" to amount)))

            val result = validator.validate(file, yaml)

            assertFalse(result.isValid, "amount $amount")
            val costError = result.errors.single { it.keyPath == "costs[0].amount" }
            assertEquals(file.path, costError.filePath, "amount $amount")
            assertTrue(result.errors.any { it.keyPath == "prizes.p1.grants[0].amount" }, "amount $amount")
        }
    }

    @Test
    fun `crate config accepts an amount that rounds to above zero at four decimal places`() {
        val yaml = currencyCrate(costAmount = "0.00006")

        val result = validator.validate(createTempFile(suffix = ".yml").toFile(), yaml)

        assertTrue(result.errors.none { it.keyPath == "costs[0].amount" }, result.errors.toString())
    }

    private fun currencyCrate(costAmount: Any = 25, grantAmount: Any = 100): YamlConfiguration {
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("costs", listOf(mapOf("type" to "currency", "amount" to costAmount)))
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.grants", listOf(mapOf("type" to "currency", "amount" to grantAmount)))
        return yaml
    }

    @Test
    fun `root config with a leftover redis section still validates`() {
        val file = File("config.yml")
        val yaml = YamlConfiguration()
        yaml.set("config-version", 1)
        yaml.set("database.type", "sqlite")
        yaml.set("max-bulk-open-amount", 10)
        yaml.set("cluster.redis.enabled", true)
        yaml.set("cluster.redis.host", "")
        yaml.set("cluster.redis.port", 0)

        val result = validator.validate(file, yaml)
        assertTrue(result.isValid)
    }

    @Test
    fun `root config accepts the four database types and postgres in any letter case`() {
        listOf("sqlite", "mysql", "mariadb", "postgresql", "postgres", "MySQL", "PostgreSQL", " mariadb ").forEach { type ->
            val result = validator.validate(File("config.yml"), databaseConfig(type))
            assertTrue(result.isValid, "$type: ${result.errors}")
        }
    }

    @Test
    fun `root config rejects an unknown database type with an error that names database type`() {
        listOf("mysqll", "h2", "").forEach { type ->
            val result = validator.validate(File("config.yml"), databaseConfig(type))

            val error = result.errors.single()
            assertEquals("database.type", error.keyPath, type)
            assertEquals("database.type must be one of: sqlite, mysql, mariadb, postgresql", error.message, type)
        }
    }

    @Test
    fun `root config accepts every ssl mode and async threads up to the pool size`() {
        listOf("disable", "prefer", "trust", "verify-full", "VERIFY-FULL").forEach { mode ->
            val yaml = databaseConfig("mysql")
            yaml.set("database.ssl-mode", mode)
            yaml.set("database.pool-size", 3)
            yaml.set("database.async-threads", 3)
            val result = validator.validate(File("config.yml"), yaml)
            assertTrue(result.isValid, "$mode: ${result.errors}")
        }
    }

    @Test
    fun `root config rejects server database values out of range with an error that names each key`() {
        val yaml = databaseConfig("postgresql")
        yaml.set("database.host", "")
        yaml.set("database.port", 65536)
        yaml.set("database.ssl-mode", "require")
        yaml.set("database.connection-timeout-ms", 249)
        yaml.set("database.pool-size", 4)
        yaml.set("database.async-threads", 5)

        val errors = validator.validate(File("config.yml"), yaml).errors.associate { it.keyPath to it.message }

        assertEquals(
            mapOf(
                "database.host" to "database.host is required for postgresql",
                "database.port" to "database.port must be between 0 and 65535",
                "database.ssl-mode" to "database.ssl-mode must be one of: disable, prefer, trust, verify-full",
                "database.connection-timeout-ms" to "database.connection-timeout-ms must be >= 250",
                "database.async-threads" to "database.async-threads must not be above database.pool-size (4)",
            ),
            errors,
        )
    }

    @Test
    fun `root config rejects an empty pool and no database threads`() {
        val yaml = databaseConfig("mariadb")
        yaml.set("database.pool-size", 0)
        yaml.set("database.async-threads", 0)

        val errors = validator.validate(File("config.yml"), yaml).errors.associate { it.keyPath to it.message }

        assertEquals(
            mapOf(
                "database.pool-size" to "database.pool-size must be >= 1",
                "database.async-threads" to "database.async-threads must be >= 1",
            ),
            errors,
        )
    }

    @Test
    fun `root config does not check the server keys of sqlite`() {
        val yaml = databaseConfig("sqlite")
        yaml.set("database.host", "")
        yaml.set("database.port", -1)
        yaml.set("database.ssl-mode", "require")
        yaml.set("database.pool-size", 1)
        yaml.set("database.async-threads", 2)

        val result = validator.validate(File("config.yml"), yaml)
        assertTrue(result.isValid, result.errors.toString())
    }

    private fun databaseConfig(type: String): YamlConfiguration {
        val yaml = YamlConfiguration()
        yaml.set("config-version", 2)
        yaml.set("max-bulk-open-amount", 10)
        yaml.set("database.type", type)
        yaml.set("database.host", "localhost")
        yaml.set("database.port", 0)
        yaml.set("database.name", "slate")
        yaml.set("database.user", "slate")
        yaml.set("database.password", "")
        return yaml
    }

    private fun tieredPityCrate(guaranteedTier: String?): YamlConfiguration {
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("selection.mode", "weighted")
        yaml.set("selection.structure", "tiers")
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("tiers.common.weight", 90)
        yaml.set("tiers.rare.weight", 10)
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.tier", "common")
        yaml.set("prizes.p1.messages", listOf("ok"))
        yaml.set("prizes.p2.weight", 1)
        yaml.set("prizes.p2.tier", "rare")
        yaml.set("prizes.p2.messages", listOf("ok"))
        yaml.set("pity.enabled", true)
        yaml.set("pity.opens-required", 10)
        yaml.set("pity.guaranteed-tier", guaranteedTier)
        return yaml
    }

    private fun crateWithCooldown(cooldown: String): YamlConfiguration {
        val yaml = YamlConfiguration()
        yaml.set("name", "Demo")
        yaml.set("cooldown", cooldown)
        yaml.set("key.material", "TRIPWIRE_HOOK")
        yaml.set("prizes.p1.weight", 1)
        yaml.set("prizes.p1.messages", listOf("<green>ok</green>"))
        return yaml
    }
}
