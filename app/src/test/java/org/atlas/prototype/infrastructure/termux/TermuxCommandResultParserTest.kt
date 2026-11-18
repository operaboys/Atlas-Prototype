package org.atlas.prototype.infrastructure.termux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TermuxCommandResultParserTest {
    @Test
    fun parsesSuccessfulStdoutFromRecoveredResultFiles() {
        val raw = """
            Recovered from Termux result files (callback-independent).
            Execution ID: 123e4567-e89b-12d3-a456-426614174000
            Termux internal err: 0
            Exit code: 0

            stdout:
            /data/data/com.termux/files/home/atlas-g2-createdirectory-fixture
        """.trimIndent()

        val parsed = TermuxCommandResultParser.parse(raw)

        assertEquals(0, parsed?.exitCode)
        assertEquals(
            "/data/data/com.termux/files/home/atlas-g2-createdirectory-fixture",
            parsed?.stdout
        )
    }

    @Test
    fun parsesExitCodeAndStdoutWhenStderrIsAlsoPresent() {
        val raw = """
            Recovered from Termux result files.
            Termux internal err: 0
            Exit code: 7

            stdout:
            partial output

            stderr:
            mkdir: cannot create directory
        """.trimIndent()

        val parsed = TermuxCommandResultParser.parse(raw)

        assertEquals(7, parsed?.exitCode)
        assertEquals("partial output", parsed?.stdout)
    }

    @Test
    fun rejectsMissingExitCodeRatherThanGuessingSuccess() {
        assertNull(TermuxCommandResultParser.parse("Recovered from Termux result files.\nstdout:\ndirectory"))
    }
    @Test
    fun rejectsResultFilesFromAnotherStageDirectory() {
        val raw = """
            Recovered from Termux result files.
            Execution ID: 123e4567-e89b-12d3-a456-426614174000
            Termux internal err: 0
            Exit code: 0

            stdout:
            directory
        """.trimIndent()

        assertNull(
            TermuxCommandResultParser.parse(
                raw,
                "123e4567-e89b-12d3-a456-426614174001"
            )
        )
    }

}
