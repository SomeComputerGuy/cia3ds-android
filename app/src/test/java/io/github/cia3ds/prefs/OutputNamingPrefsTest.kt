// SPDX-License-Identifier: GPL-3.0-only

package io.github.cia3ds.prefs

import io.github.cia3ds.jni.OutputFormat
import org.junit.Assert.assertEquals
import org.junit.Test

class OutputNamingPrefsTest {

    @Test
    fun insertedNameIsNotRescannedForTokens() {
        // A file literally named "{format}" is data, not template:
        // the default template must keep it intact instead of
        // substituting the token inside the inserted name.
        assertEquals(
            "{format}-decrypted.cia",
            applyTemplate("{name}-decrypted", "{format}", OutputFormat.Cia),
        )
        assertEquals(
            "a{format}b-cia.cia",
            applyTemplate("{name}-{format}", "a{format}b", OutputFormat.Cia),
        )
        assertEquals(
            "{name}-decrypted.cia",
            applyTemplate("{name}-decrypted", "{name}", OutputFormat.Cia),
        )
    }

    @Test
    fun templateTokensStillSubstituteAndTrailingExtensionStrips() {
        assertEquals(
            "Game-decrypted.cia",
            applyTemplate("{name}-decrypted", "Game", OutputFormat.Cia),
        )
        assertEquals(
            "Game.cia",
            applyTemplate("{name}.{format}", "Game", OutputFormat.Cia),
        )
        assertEquals(
            "Game.cia",
            applyTemplate("{name}.cia", "Game", OutputFormat.Cia),
        )
    }
}
