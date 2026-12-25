package so.alaz.slate.crate

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.File
import java.io.IOException
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.Logger
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.SlatePlugin
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.util.LogUtil

class CrateAmountUnitsTest {
    private val dataFolder = Files.createTempDirectory("slate-amount-units-test")
    private val cratesFolder = dataFolder.resolve("crates").also { Files.createDirectories(it) }
    private val record = cratesFolder.resolve(CrateAmountUnits.FILE_NAME)

    @AfterEach
    fun tearDown() {
        dataFolder.toFile().deleteRecursively()
    }

    @Test
    fun `a 0_6_0 folder records its decimals before it converts and deletes the record once every file is converted`() {
        Files.writeString(dataFolder.resolve("config.yml"), "config-version: 1\ncurrency:\n  vault:\n    decimals: 3\n")
        Files.writeString(cratesFolder.resolve("alpha.yml"), currencyCrate(cost = "1050"))

        val units = CrateAmountUnits.start(dataFolder)

        assertEquals(3, YamlConfiguration.loadConfiguration(record.toFile()).get("decimals"))
        assertEquals(AmountConversion(3, 3, refuseUnversioned = false), units.conversion())

        val manager = load(dataFolder, units)

        assertCost(manager, "alpha", "1.05")
        assertFalse(Files.exists(record))
        assertNull(units.conversion().decimals)
    }

    @Test
    fun `a 0_6_0 folder without config-version or decimals converts with two decimal places`() {
        Files.writeString(dataFolder.resolve("config.yml"), "debug: false\n")
        Files.writeString(cratesFolder.resolve("alpha.yml"), currencyCrate(cost = "1050"))

        val manager = load(dataFolder, CrateAmountUnits.start(dataFolder))

        assertCost(manager, "alpha", "10.5")
    }

    @Test
    fun `a folder whose conversion finished does not stop the conversion of another folder`() {
        val other = dataFolder.resolve("other")
        Files.createDirectories(other.resolve("crates"))
        listOf(dataFolder, other).forEach { data ->
            Files.writeString(data.resolve("config.yml"), "config-version: 1\n")
            Files.writeString(data.resolve("crates/alpha.yml"), currencyCrate(cost = "1050"))
        }
        val finished = load(other, CrateAmountUnits.start(other))
        assertCost(finished, "alpha", "10.5")
        assertFalse(Files.exists(other.resolve("crates/${CrateAmountUnits.FILE_NAME}")))

        val manager = load(dataFolder, CrateAmountUnits.start(dataFolder))

        assertCost(manager, "alpha", "10.5")
    }

    @Test
    fun `a fresh install converts nothing and refuses a file with an amount and no config-version`() {
        Files.writeString(cratesFolder.resolve("alpha.yml"), currencyCrate(cost = "1050"))
        Files.writeString(cratesFolder.resolve("beta.yml"), "config-version: 1\n" + currencyCrate(cost = "12.5"))
        Files.writeString(cratesFolder.resolve("gamma.yml"), "config-version: 0\n" + currencyCrate(cost = "1050"))
        Files.writeString(cratesFolder.resolve("delta.yml"), crateYaml())

        val units = CrateAmountUnits.start(dataFolder)
        val manager = CrateManager(plugin(dataFolder), ConfigValidator(), units) { PluginConfig() }
        val summary = manager.load()

        assertFalse(Files.exists(record))
        assertNull(manager.byId("alpha"))
        val details = summary.fileOutcomes.getValue(File(cratesFolder.toFile(), "alpha.yml").path).details.orEmpty()
        assertTrue(
            details.startsWith("costs[0].amount is a currency amount and the file has no config-version"),
            details,
        )
        assertTrue("config-version: 0" in details && "config-version: 1" in details, details)
        assertFalse(Files.exists(cratesFolder.resolve("alpha.yml.v0.bak")))
        assertCost(manager, "beta", "12.5")
        assertCost(manager, "gamma", "10.5")
        assertTrue(manager.byId("delta") != null)
    }

    @Test
    fun `a version 2 config with the record converts a retried version 0 file with the recorded decimals`() {
        Files.writeString(dataFolder.resolve("config.yml"), "config-version: 2\n")
        Files.writeString(dataFolder.resolve("config.yml.v1.bak"), "config-version: 1\ncurrency:\n  vault:\n    decimals: 2\n")
        Files.writeString(record, "decimals: 3\n")
        Files.writeString(cratesFolder.resolve("alpha.yml"), currencyCrate(cost = "1050"))

        val units = CrateAmountUnits.start(dataFolder)
        val manager = load(dataFolder, units)

        assertCost(manager, "alpha", "1.05")
        assertFalse(Files.exists(record))
    }

    @Test
    fun `a version 2 config without the record stamps a file without config-version and does not convert it`() {
        Files.writeString(dataFolder.resolve("config.yml"), "config-version: 2\n")
        val file = cratesFolder.resolve("alpha.yml")
        Files.writeString(file, currencyCrate(cost = "1050"))
        mockkObject(LogUtil)
        val manager = try {
            load(dataFolder, CrateAmountUnits.start(dataFolder)).also {
                verify(exactly = 1) {
                    LogUtil.warn(match { it.startsWith("${file.toFile().path}: has no config-version") && "costs[0].amount" in it })
                }
            }
        } finally {
            unmockkObject(LogUtil)
        }

        assertCost(manager, "alpha", "1050")
        assertEquals(CrateFileUpgrades.CURRENT_VERSION, YamlConfiguration.loadConfiguration(file.toFile()).get("config-version"))
        assertFalse(Files.exists(record))
    }

    @Test
    fun `the record stays while a version 0 file in a subfolder is not loaded and is deleted once it is`() {
        Files.writeString(dataFolder.resolve("config.yml"), "config-version: 1\n")
        Files.writeString(cratesFolder.resolve("alpha.yml"), currencyCrate(cost = "1050"))
        Files.createDirectories(cratesFolder.resolve("rare"))
        Files.writeString(cratesFolder.resolve("rare/beta.yml"), currencyCrate(cost = "1000"))

        mockkObject(LogUtil)
        try {
            load(dataFolder, CrateAmountUnits.start(dataFolder))
            verify(exactly = 1) { LogUtil.warn(match { "crate-scan-recursive" in it && "rare/beta.yml" in it }) }
        } finally {
            unmockkObject(LogUtil)
        }
        assertTrue(Files.exists(record))

        Files.writeString(dataFolder.resolve("config.yml"), "config-version: 2\n")
        val units = CrateAmountUnits.start(dataFolder)
        val manager = load(dataFolder, units, recursive = true)

        assertCost(manager, "alpha", "10.5")
        assertCost(manager, "beta", "10")
        assertFalse(Files.exists(record))
        assertEquals(AmountConversion(null, CrateAmountUnits.DEFAULT_DECIMALS, false), units.conversion())
    }

    @Test
    fun `a reload after the record is deleted stamps a later file without converting it`() {
        Files.writeString(dataFolder.resolve("config.yml"), "config-version: 1\n")
        Files.writeString(cratesFolder.resolve("alpha.yml"), currencyCrate(cost = "1050"))
        val manager = load(dataFolder, CrateAmountUnits.start(dataFolder))
        Files.writeString(cratesFolder.resolve("beta.yml"), currencyCrate(cost = "1050"))

        manager.reload()

        assertCost(manager, "alpha", "10.5")
        assertCost(manager, "beta", "1050")
    }

    @Test
    fun `a record that cannot be written fails the start`() {
        Files.writeString(dataFolder.resolve("config.yml"), "config-version: 1\n")
        Files.delete(cratesFolder)
        Files.writeString(cratesFolder, "not a folder")

        assertThrows(IOException::class.java) { CrateAmountUnits.start(dataFolder) }
    }

    @Test
    fun `the decimals are read from a config yml older than version 2 only`() {
        val config = dataFolder.resolve("config.yml")
        assertNull(CrateAmountUnits.legacyDecimals(config))

        Files.writeString(config, "config-version: 1\ncurrency:\n  vault:\n    decimals: 3\n")
        assertEquals(3, CrateAmountUnits.legacyDecimals(config))

        Files.writeString(config, "currency:\n  vault:\n    enabled: true\n")
        assertEquals(CrateAmountUnits.DEFAULT_DECIMALS, CrateAmountUnits.legacyDecimals(config))

        Files.writeString(config, "config-version: 1\ncurrency:\n  vault:\n    decimals: twelve\n")
        assertEquals(CrateAmountUnits.DEFAULT_DECIMALS, CrateAmountUnits.legacyDecimals(config))

        Files.writeString(config, "config-version: 2\ncurrency:\n  vault:\n    decimals: 3\n")
        assertNull(CrateAmountUnits.legacyDecimals(config))

        Files.writeString(dataFolder.resolve("config.yml.v1.bak"), "config-version: 1\ncurrency:\n  vault:\n    decimals: 0\n")
        assertEquals(0, CrateAmountUnits.legacyDecimals(config))
    }

    /** Loads the crates of [data] once with [units]. */
    private fun load(data: Path, units: CrateAmountUnits, recursive: Boolean = false): CrateManager =
        CrateManager(plugin(data), ConfigValidator(), units) { PluginConfig(crateScanRecursive = recursive) }
            .also { it.load() }

    private fun plugin(data: Path): SlatePlugin = mockk<SlatePlugin>().also {
        every { it.dataFolder } returns data.toFile()
        every { it.logger } returns Logger.getAnonymousLogger()
    }

    private fun assertCost(manager: CrateManager, id: String, expected: String) {
        val cost = checkNotNull(manager.byId(id)) { "crate $id did not load" }.costs.single() as CrateCost.CurrencyCost
        assertEquals(0, BigDecimal(expected).compareTo(cost.amount), "$id costs ${cost.amount}")
    }

    /** A crate file with no `config-version` and one currency cost of [cost]. */
    private fun currencyCrate(cost: String): String = crateYaml() + "costs:\n  - type: currency\n    amount: $cost\n"

    private fun crateYaml(): String = """
        name: Alpha
        required-keys: 1
        cooldown: 0s
        key:
          material: TRIPWIRE_HOOK
        prizes:
          p1:
            weight: 1
            items:
              - DIAMOND
    """.trimIndent() + "\n"
}
