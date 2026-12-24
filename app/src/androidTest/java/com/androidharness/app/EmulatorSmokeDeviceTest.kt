package com.androidharness.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The install/start smoke test for the nightly emulator job
 * (.github/workflows/device-smoke.yml).
 *
 * Deliberately trivial and dependency-free: no network, no model, no
 * Shizuku, no credentials, no UI driving. If this fails on the
 * emulator, the APK did not install, the Application did not start,
 * or app-private storage is broken — the three failures every other
 * device test would then report as noise. Real behaviour coverage
 * belongs in the named device tests beside it in the smoke set.
 */
@RunWith(AndroidJUnit4::class)
class EmulatorSmokeDeviceTest {
    private val context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun appInstallsStartsAndOwnsItsStorage() {
        // Side-by-side identity: the emulator must be running AH2, not
        // the upstream com.androidharness.app it forks.
        assertEquals("com.androidharness.app2", context.packageName)

        // Application.onCreate ran and built the container; a crash or
        // hang in startup wiring fails here instead of in every test
        // that touches the container.
        val app = context.applicationContext as HarnessApp
        assertNotNull(app.container)

        // App-private storage is writable and readable back.
        val probe = File(context.cacheDir, "emulator-smoke-probe.txt")
        try {
            probe.writeText("smoke")
            assertEquals("smoke", probe.readText())
        } finally {
            probe.delete()
        }
        assertTrue(context.filesDir.isDirectory)
    }
}
