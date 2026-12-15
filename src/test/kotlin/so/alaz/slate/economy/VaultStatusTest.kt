package so.alaz.slate.economy

import io.mockk.every
import io.mockk.mockk
import java.util.logging.Logger
import net.milkbowl.vault.economy.Economy
import org.bukkit.Server
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.RegisteredServiceProvider
import org.bukkit.plugin.ServicesManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import so.alaz.taffy.hooks.HookState
import so.alaz.taffy.hooks.VaultOptions
import so.alaz.taffy.platform.ErrorReports

class VaultStatusTest {
    private val pluginManager = mockk<PluginManager>()
    private val servicesManager = mockk<ServicesManager>()
    private val server = mockk<Server>()
    private val owner = mockk<Plugin>()

    init {
        every { server.pluginManager } returns pluginManager
        every { server.servicesManager } returns servicesManager
        every { owner.server } returns server
        every { owner.logger } returns Logger.getLogger("VaultStatusTest")
        every { pluginManager.getPlugin("Vault") } returns null
        every { servicesManager.getRegistration(Economy::class.java) } returns null
    }

    private fun vaultStatus(
        switchedOn: Boolean = true,
        folia: Boolean = false,
        paysThroughVault: Boolean = true,
        switchedOnInConfig: () -> Boolean = { switchedOn },
    ) = VaultStatus(
        options = { VaultOptions.of(owner, ErrorReports(), folia).switchedOn(it) },
        switchedOnAtEnable = switchedOn,
        switchedOnInConfig = switchedOnInConfig,
        paysThroughVault = { paysThroughVault },
    )

    private fun status(switchedOn: Boolean = true, folia: Boolean = false) = vaultStatus(switchedOn, folia).lookUp()

    private fun registerEconomy() {
        val registration = mockk<RegisteredServiceProvider<Economy>>()
        every { registration.provider } returns mockk<Economy>()
        every { registration.plugin } returns mockk<Plugin>(relaxed = true)
        every { servicesManager.getRegistration(Economy::class.java) } returns registration
    }

    private fun installVault() {
        val vault = mockk<Plugin>(relaxed = true)
        every { vault.pluginMeta.version } returns "1.7.3"
        every { pluginManager.getPlugin("Vault") } returns vault
    }

    @Test
    fun `Vault with no economy registered says so and how to fix it`() {
        installVault()
        val status = status()
        assertEquals(HookState.NOT_REGISTERED, status.state())
        assertEquals(
            "Vault 1.7.3 has nothing registered with it. Vault is installed, but no economy plugin has registered " +
                "with it. Install one, such as EssentialsX.",
            status.line(),
        )
    }

    @Test
    fun `Vault with no economy registered on Folia names VaultUnlocked`() {
        installVault()
        assertEquals(
            "Vault 1.7.3 has nothing registered with it. VaultUnlocked is installed, but no economy plugin that " +
                "supports Folia has registered with it. Install one.",
            status(folia = true).line(),
        )
    }

    @Test
    fun `Vault with an economy registered reads on`() {
        installVault()
        registerEconomy()
        assertEquals("Vault on", status().line())
    }

    @Test
    fun `Vault that is not installed says what to install`() {
        assertEquals(
            "Vault not installed. Vault and an economy plugin, such as EssentialsX, are needed. Install both.",
            status().line(),
        )
    }

    @Test
    fun `a Vault economy switched off in the config reads switched off`() {
        installVault()
        assertEquals("Vault switched off", status(switchedOn = false).line())
    }

    @Test
    fun `each lookup reads the registration again`() {
        installVault()
        val vault = vaultStatus()
        assertEquals(HookState.NOT_REGISTERED, vault.lookUp().state())
        registerEconomy()
        assertEquals(HookState.ON, vault.lookUp().state())
    }

    @Test
    fun `an economy Slate does not pay through reads failed and says how to fix it`() {
        installVault()
        registerEconomy()
        val status = vaultStatus(paysThroughVault = false).lookUp()
        assertEquals(HookState.FAILED, status.state())
        assertEquals("Vault 1.7.3 could not be hooked. ${VaultStatus.NOT_IN_USE}", status.line())
    }

    @Test
    fun `a Vault with no economy is reported as it is when Slate does not pay through it`() {
        installVault()
        assertEquals(HookState.NOT_REGISTERED, vaultStatus(paysThroughVault = false).lookUp().state())
    }

    @Test
    fun `a Vault economy switched off by a reload keeps the status Slate pays through and says to restart`() {
        installVault()
        registerEconomy()
        var inConfig = true
        val vault = vaultStatus(switchedOnInConfig = { inConfig })
        assertEquals("Vault on", vault.lookUp().line())
        inConfig = false
        val status = vault.lookUp()
        assertEquals(HookState.ON, status.state())
        assertEquals("Vault on. ${VaultStatus.restartToSwitch(false)}", status.line())
    }

    @Test
    fun `a Vault economy switched on by a reload stays switched off and says to restart`() {
        installVault()
        registerEconomy()
        val status = vaultStatus(switchedOn = false, paysThroughVault = false, switchedOnInConfig = { true }).lookUp()
        assertEquals(HookState.SWITCHED_OFF, status.state())
        assertEquals(
            "Vault switched off. The currency.vault.enabled setting in config.yml was changed to true after Slate " +
                "enabled. Slate keeps the value it enabled with, false, until the server restarts.",
            status.line(),
        )
    }

    @Test
    fun `a switch change after enable is added to the reason the status already gives`() {
        installVault()
        registerEconomy()
        val status = vaultStatus(paysThroughVault = false, switchedOnInConfig = { false }).lookUp()
        assertEquals(HookState.FAILED, status.state())
        assertEquals("${VaultStatus.NOT_IN_USE} ${VaultStatus.restartToSwitch(false)}", status.reason())
    }
}
