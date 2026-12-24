package so.alaz.slate.command.sub

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CommandFlagUtilTest {
    @Test
    fun `tokenize splits flags safely`() {
        val tokens = CommandFlagUtil.tokenize("--confirm --silent   --reason \"cleanup\"")
        assertEquals(listOf("--confirm", "--silent", "--reason", "\"cleanup\""), tokens)
        assertTrue(CommandFlagUtil.hasFlag(tokens, "--confirm"))
    }

    @Test
    fun `extractReason returns trimmed reason`() {
        assertEquals("cleanup run", CommandFlagUtil.extractReason("--confirm --reason \"cleanup run\""))
    }

    @Test
    fun `extractReason returns null when missing`() {
        assertNull(CommandFlagUtil.extractReason("--confirm"))
    }

    @Test
    fun `extractValue returns the word after its flag in the flags before the reason`() {
        assertEquals("tbx-1", CommandFlagUtil.extractValue("--virtual --TRANSACTION tbx-1 --silent", "--transaction"))
        assertEquals("tbx-2", CommandFlagUtil.extractValue("--transaction tbx-2 --reason store --transaction tbx-3", "--transaction"))
        assertNull(CommandFlagUtil.extractValue("--reason paid --transaction tbx-4", "--transaction"))
        assertNull(CommandFlagUtil.extractValue(null, "--transaction"))
    }

    @Test
    fun `extractValue returns an empty value when no word follows its flag`() {
        assertEquals("", CommandFlagUtil.extractValue("--transaction", "--transaction"))
        assertEquals("", CommandFlagUtil.extractValue("--transaction --virtual", "--transaction"))
    }
}
