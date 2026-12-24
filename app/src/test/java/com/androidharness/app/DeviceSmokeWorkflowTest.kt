package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pins for the emulator device-smoke workflow.
 *
 * The instrumented suite historically never ran in CI: the shipped
 * APK is arm64-v8a and GitHub's runners accelerate x86_64 only. The
 * `-Pah2.ciTestAbi=x86_64` swap (pinned by CiTestAbiBuildTest) made
 * an emulator job possible; this workflow is that job. The pins keep
 * its two load-bearing properties from rotting:
 *
 * 1. Manual/nightly only. Emulator boot plus the x86_64 native build
 *    must never gate a pull request — PR CI cost and signal stay
 *    exactly as they were.
 * 2. Smoke set only. The class filter names a few deterministic,
 *    dependency-free classes. Widening it toward the full 140-class
 *    suite (models, Shizuku, network, credentials) is a conscious
 *    edit here and in the workflow, never a silent drift.
 */
class DeviceSmokeWorkflowTest {
    private val workflow =
        File("../.github/workflows/device-smoke.yml").readText()
    private val prBuild =
        File("../.github/workflows/pr-build.yml").readText()

    @Test
    fun smokeRunsManualAndNightlyOnlyNeverOnPullRequests() {
        assertTrue(workflow.contains("workflow_dispatch: {}"))
        assertTrue(workflow.contains("schedule:"))
        assertTrue(workflow.contains("cron: \"0 4 * * *\""))
        // No PR or push trigger may sneak the emulator into the
        // per-change path.
        assertFalse(workflow.contains("pull_request:"))
        assertFalse(workflow.contains("\n  push:"))
        // And the PR workflow itself must stay emulator-free.
        assertFalse(prBuild.contains("connectedDebugAndroidTest"))
        assertFalse(prBuild.contains("emulator"))
        assertFalse(prBuild.contains("ciTestAbi"))
    }

    @Test
    fun smokeUsesTheSanctionedX8664SwapAndStaysReadOnly() {
        assertTrue(workflow.contains("contents: read"))
        assertFalse(workflow.contains("contents: write"))
        assertTrue(
            workflow.contains(
                "./gradlew :app:connectedDebugAndroidTest\n" +
                    "          -Pah2.ciTestAbi=x86_64",
            ),
        )
        // The debug variant only: ciTestAbi refuses release packaging,
        // and this workflow must never try.
        assertFalse(workflow.contains("assembleRelease"))
        assertFalse(workflow.contains("assembleUnsignedRelease"))
        assertFalse(workflow.contains("bundleRelease"))
    }

    @Test
    fun smokeClassFilterIsExactlyTheSmokeSet() {
        val filter = Regex(
            """testInstrumentationRunnerArguments\.class=([^\s]+)""",
        ).find(workflow)?.groupValues?.get(1)
        assertEquals(
            listOf(
                "com.androidharness.app.EmulatorSmokeDeviceTest",
                "com.androidharness.app.data.UntouchedChatPruneDeviceTest",
                "com.androidharness.app.tools.FileSearchCompatibilityDeviceTest",
            ),
            filter?.split(","),
        )
        // Every named class must exist, so a rename fails this unit
        // test in PR CI instead of failing the nightly emulator run
        // with "no tests found".
        for (fqcn in filter!!.split(",")) {
            val path = "src/androidTest/java/" +
                fqcn.replace('.', '/') + ".kt"
            assertTrue("$fqcn missing at $path", File(path).isFile)
        }
    }

    @Test
    fun emulatorBootIsAcceleratedBoundedAndFirstParty() {
        // KVM or the boot eats the job; a boot deadline or a dead
        // emulator hangs to the 90-minute timeout with no log.
        assertTrue(workflow.contains("99-kvm4all.rules"))
        assertTrue(workflow.contains("sys.boot_completed"))
        assertTrue(workflow.contains("deadline=\$((SECONDS + 600))"))
        assertTrue(workflow.contains("timeout-minutes: 90"))
        assertTrue(
            workflow.contains(
                "system-images;android-35;google_apis;x86_64",
            ),
        )
        assertTrue(workflow.contains("-no-window"))
        assertTrue(workflow.contains("-gpu swiftshader_indirect"))
        // Only actions the repo already uses; no third-party emulator
        // action joins the supply chain for this job.
        val actions = Regex("""(?m)^\s*uses:\s*(\S+)""")
            .findAll(workflow).map { it.groupValues[1] }.toSet()
        assertEquals(
            setOf(
                "actions/checkout@v7",
                "actions/setup-java@v6",
                "gradle/actions/setup-gradle@v6",
                "actions/upload-artifact@v7",
            ),
            actions,
        )
        assertTrue(workflow.contains("persist-credentials: false"))
    }
}
