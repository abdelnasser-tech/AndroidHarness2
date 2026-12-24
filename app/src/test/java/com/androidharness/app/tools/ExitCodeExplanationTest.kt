package com.androidharness.app.tools

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExitCodeExplanationTest {
    @Test fun knownCodesExplainedPlainly() {
        assertTrue(exitCodeExplanation(126)!!.contains("not executable"))
        assertTrue(exitCodeExplanation(127)!!.contains("command not found"))
        assertTrue(exitCodeExplanation(130)!!.contains("SIGINT"))
        assertTrue(exitCodeExplanation(137)!!.contains("SIGKILL"))
        // Device case: dumpsys | head exit 141 is the consumer closing
        // the pipe, not the producer failing.
        val pipe = exitCodeExplanation(141)!!
        assertTrue(pipe.contains("SIGPIPE"))
        assertTrue(pipe.contains("did not necessarily fail"))
        assertTrue(pipe.contains("redirect to a file"))
    }

    @Test fun ordinaryCodesStayLean() {
        for (code in listOf(0, 1, 2, 128, 255, -1)) {
            assertNull("code $code", exitCodeExplanation(code))
        }
    }
}
