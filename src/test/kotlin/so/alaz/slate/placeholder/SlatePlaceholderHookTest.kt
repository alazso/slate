package so.alaz.slate.placeholder

import io.mockk.every
import io.mockk.mockk
import java.lang.reflect.InvocationTargetException
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import so.alaz.taffy.hooks.HookState

class SlatePlaceholderHookTest {
    private var enabled = true
    private val placeholderApi = mockk<Plugin>(relaxed = true).also { plugin ->
        every { plugin.isEnabled } answers { enabled }
        every { plugin.pluginMeta.version } returns "2.11.6"
    }

    @Test
    fun `there is no status before registration`() {
        assertNull(SlatePlaceholderHook().status())
    }

    @Test
    fun `a registered expansion reads on`() {
        val hook = SlatePlaceholderHook()
        hook.register({ placeholderApi }, { Any() }, { true })
        assertEquals("PlaceholderAPI on", hook.status()?.line())
    }

    @Test
    fun `PlaceholderAPI not installed reads not installed`() {
        val hook = SlatePlaceholderHook()
        var created = false
        hook.register({ null }, { created = true; Any() }, { true })
        assertEquals("PlaceholderAPI not installed", hook.status()?.line())
        assertEquals(false, created)
    }

    @Test
    fun `PlaceholderAPI that is not enabled reads not enabled`() {
        enabled = false
        val hook = SlatePlaceholderHook()
        hook.register({ placeholderApi }, { Any() }, { true })
        assertEquals("PlaceholderAPI installed but not enabled", hook.status()?.line())
    }

    @Test
    fun `a registration that was on reads not enabled while PlaceholderAPI is disabled`() {
        val hook = SlatePlaceholderHook()
        hook.register({ placeholderApi }, { Any() }, { true })
        enabled = false
        assertEquals(HookState.NOT_ENABLED, hook.status()?.state())
        enabled = true
        assertEquals(HookState.ON, hook.status()?.state())
    }

    @Test
    fun `a refused registration says the placeholders are not filled in`() {
        val hook = SlatePlaceholderHook()
        hook.register({ placeholderApi }, { Any() }, { false })
        assertEquals(
            "PlaceholderAPI 2.11.6 could not be hooked. PlaceholderAPI refused to register Slate's %slate_*% " +
                "placeholders, so they are not filled in.",
            hook.status()?.line(),
        )
    }

    @Test
    fun `an expansion that cannot load quotes the error`() {
        val hook = SlatePlaceholderHook()
        hook.register(
            { placeholderApi },
            { throw InvocationTargetException(NoClassDefFoundError("me/clip/placeholderapi/PlaceholderAPI")) },
            { true },
        )
        assertEquals(
            "PlaceholderAPI 2.11.6 could not be hooked. Slate could not load its %slate_*% placeholders " +
                "(java.lang.NoClassDefFoundError: me/clip/placeholderapi/PlaceholderAPI). The full error is in the " +
                "server log.",
            hook.status()?.line(),
        )
    }

    @Test
    fun `a registration that throws quotes the error`() {
        val hook = SlatePlaceholderHook()
        hook.register({ placeholderApi }, { Any() }, { throw IllegalStateException("closed") })
        assertEquals(
            "PlaceholderAPI 2.11.6 could not be hooked. Slate could not register its %slate_*% placeholders " +
                "(java.lang.IllegalStateException: closed). The full error is in the server log.",
            hook.status()?.line(),
        )
    }
}
