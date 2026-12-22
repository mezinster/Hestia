package kapoue.hestia.data.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NtfySetupTest {
    @Test fun `enabled with a topic uses that topic`() = assertEquals("abc", effectiveNtfyTopic(true, "abc"))

    @Test fun `disabled never uses a topic`() = assertNull(effectiveNtfyTopic(false, "abc"))

    @Test fun `enabled without a topic uses none`() {
        assertNull(effectiveNtfyTopic(true, null))
        assertNull(effectiveNtfyTopic(true, ""))
        assertNull(effectiveNtfyTopic(true, "  "))
    }

    @Test fun `enabling before pasting the topic changes nothing for devices`() =
        assertEquals(effectiveNtfyTopic(false, null), effectiveNtfyTopic(true, null))

    @Test fun `typing a topic while disabled changes nothing for devices`() =
        assertEquals(effectiveNtfyTopic(false, null), effectiveNtfyTopic(false, "abc"))
}
