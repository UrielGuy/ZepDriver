package com.zepdriver.pinet

import com.zepdriver.pinet.session.Diagnostics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsTest {
    private fun sh(vararg args: String): Pair<Int, String> {
        val p = ProcessBuilder("sh", *args).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        return p.waitFor() to out
    }

    @Test fun commandIsValidShell() {
        val (code, out) = sh("-n", "-c", Diagnostics.COMMAND)
        assertEquals(out, 0, code)
    }

    /** Runs anywhere, even without NetworkManager: every section prints and the script ends well. */
    @Test fun commandRunsToTheEnd() {
        val (code, out) = sh("-c", Diagnostics.COMMAND)
        assertEquals(out, 0, code)
        for (section in listOf("== general ==", "== device show ==", "== wifi list (rescan) ==", "== profiles (no secrets) ==")) {
            assertTrue("missing $section in:\n$out", section in out)
        }
    }

    @Test fun summaryWithoutDataSaysSo() {
        assertTrue("(nothing loaded)" in Diagnostics.parsedSummary(null, emptyMap()))
    }
}
