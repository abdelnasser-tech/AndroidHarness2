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
    // Comment lines are stripped before pinning: bare-word pins
    // false-positived on workflow comments twice (a comment
    // mentioning a forbidden thing is not the thing), and a
    // comment mentioning a required thing must not satisfy a pin
    // whose code was deleted.
    private fun codeOnly(path: String): String =
        File(path).readLines()
            .filterNot { it.trimStart().startsWith("#") }
            .joinToString("\n")

    private val workflow = codeOnly("../.github/workflows/device-smoke.yml")
    private val prBuild = codeOnly("../.github/workflows/pr-build.yml")

    @Test
    fun smokeRunsManualAndNightlyOnlyNeverOnPullRequests() {
        assertTrue(workflow.contains("workflow_dispatch:"))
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
                "./gradlew :app:connectedDebugAndroidTest \\" +
                    "\n            -Pah2.ciTestAbi=x86_64",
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
                // Round 9 expansion: each audited deterministic and
                // dependency-free on a bare google_apis image (no
                // network/model/Shizuku/pushed fixture/credentials).
                "com.androidharness.app.ui.chat.ChatHistoryPagingDeviceTest",
                "com.androidharness.app.data.MemoryReliabilityDeviceTest",
                "com.androidharness.app.data.SettingsBackupDeviceTest",
                "com.androidharness.app.tools.ToolReliabilityDeviceTest",
                "com.androidharness.app.tools.IntentHandlersDeviceTest",
            ),
            filter?.split(","),
        )
        // The smoke set stays a smoke set: a handful of classes, not
        // a drift toward the full androidTest suite.
        assertTrue(filter!!.split(",").size <= 10)
        // Every named class must exist, so a rename fails this unit
        // test in PR CI instead of failing the nightly emulator run
        // with "no tests found".
        for (fqcn in filter!!.split(",")) {
            val path = "src/androidTest/java/" +
                fqcn.replace('.', '/') + ".kt"
            assertTrue("$fqcn missing at $path", File(path).isFile)
            // A smoke class that is ignored, or that assumes an
            // externally pushed fixture, would report green on the
            // nightly while testing nothing.
            // Comment lines stripped: a comment mentioning
            // @Ignore/@Test is not an annotation.
            val source = File(path).readLines()
                .filterNot {
                    val line = it.trimStart()
                    line.startsWith("//") || line.startsWith("*")
                }
                .joinToString("\n")
            assertFalse("$fqcn must not be @Ignore-d", source.contains("@Ignore"))
            assertFalse(
                "$fqcn must not assume a pushed fixture",
                source.contains("Push the") || source.contains("push the"),
            )
            assertTrue("$fqcn has no @Test", source.contains("@Test"))
        }
    }

    @Test
    fun emulatorBootIsAcceleratedBoundedAndFirstParty() {
        // KVM or the boot eats the job; a boot deadline or a dead
        // emulator hangs to the job timeout with no log.
        assertTrue(workflow.contains("99-kvm4all.rules"))
        assertTrue(workflow.contains("sys.boot_completed"))
        assertTrue(workflow.contains("deadline=\$((SECONDS + 600))"))
        assertTrue(workflow.contains("timeout-minutes: 120"))
        // Preferred image named in the fallback candidates; the
        // installed package is built from the chosen API level.
        assertTrue(workflow.contains("candidates=\"35 34\""))
        assertTrue(
            workflow.contains(
                "system-images;android-\$api;google_apis;x86_64",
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
                // NDK cache, same action/key as the main build.
                "actions/cache@v4",
                "actions/upload-artifact@v7",
            ),
            actions,
        )
        assertTrue(workflow.contains("persist-credentials: false"))
    }

    @Test
    fun firstRunHardeningTimeoutsFallbackAndLogCapture() {
        // API fallback: auto tries 35 then 34; explicit choice exact.
        assertTrue(workflow.contains("api-level:"))
        assertTrue(workflow.contains("AH2_SMOKE_API"))
        assertTrue(workflow.contains("No emulator system image"))
        // No unbounded waits: adb and sdkmanager are timeout-wrapped
        // and every long step carries its own timeout inside the
        // job cap. The adb-appearance wait is a deadline loop
        // that also watches the emulator PID, so an instantly
        // crashed emulator fails fast instead of sitting out a
        // plain wait-for-device.
        assertTrue(workflow.contains("deadline=\$((SECONDS + 180))"))
        assertTrue(workflow.contains("Emulator process died before adb saw it"))
        assertTrue(workflow.contains("timeout 600"))
        assertTrue(
            Regex("timeout-minutes:").findAll(workflow).count() >= 8,
        )
        // Failure diagnostics survive the runner: emulator log,
        // logcat, device props, and the Gradle log are uploaded.
        assertTrue(workflow.contains("Capture emulator logs"))
        assertTrue(workflow.contains("logcat -d -t 20000"))
        for (name in listOf(
            "emulator.log", "logcat.txt",
            "device-props.txt", "gradle-smoke.log",
        )) {
            assertTrue(name, workflow.contains("runner.temp }}/$name"))
        }
    }

    @Test
    fun dispatchReadinessBootFallbackAndFailFast() {
        // Boot failure falls back too, not just install failure:
        // auto mode retries API 34 when 35 installs but won't boot,
        // preserving the 35 log; explicit choice keeps its failure.
        assertTrue(workflow.contains("try_boot()"))
        assertTrue(workflow.contains("installed but did not boot"))
        assertTrue(workflow.contains("emulator-first-attempt.log"))
        assertTrue(
            workflow.contains(
                "runner.temp }}/emulator-first-attempt.log",
            ),
        )
        // KVM absence fails in seconds, not after image installs:
        // -accel on cannot boot without it.
        assertTrue(workflow.contains("/dev/kvm missing"))
        // Booted image is verified (API + ABI), not just printed,
        // and device state is deterministic for instrumentation.
        assertTrue(workflow.contains("Expected API"))
        assertTrue(workflow.contains("Expected x86_64 ABI"))
        assertTrue(workflow.contains("window_animation_scale"))
        assertTrue(workflow.contains("-memory 4096"))
        // A manual dispatch queues behind the nightly instead of
        // cancelling it mid-boot and losing its diagnostics.
        assertTrue(workflow.contains("cancel-in-progress: false"))
        assertFalse(workflow.contains("cancel-in-progress: true"))
        // Every step is time-bounded inside the job cap, including
        // checkout/setup and the emulator stop.
        assertTrue(
            Regex("timeout-minutes:").findAll(workflow).count() >= 13,
        )
        assertTrue(workflow.contains("timeout 30"))
        assertTrue(workflow.contains("timeout 120"))
        // Summary + placeholder logs: first dispatch outcome is
        // readable without downloading the artifact.
        assertTrue(workflow.contains("GITHUB_STEP_SUMMARY"))
        assertTrue(workflow.contains("not captured"))
    }

    @Test
    fun firstRunPrebuildRetryAndRerunSafety() {
        // APKs build before any emulator spend, so a compile
        // failure surfaces without the image download/boot and
        // the native build never competes with the emulator RAM.
        assertTrue(
            workflow.indexOf("Prebuild app and test APKs") <
                workflow.indexOf("Install emulator and system image"),
        )
        assertTrue(workflow.contains(":app:assembleDebugAndroidTest"))
        assertTrue(workflow.contains("gradle-prebuild.log"))
        // No fallback applies -> one same-API boot retry, first
        // attempt's log preserved either way.
        assertTrue(workflow.contains("retrying once"))
        assertTrue(workflow.contains("failed to boot after retry"))
        // Every adb call in the boot path is timeout-wrapped: a
        // hung adb must not defeat the boot deadline checks.
        assertTrue(
            workflow.contains(
                "timeout 10 \"\$SDK/platform-tools/adb\" shell getprop sys.boot_completed",
            ),
        )
        // Install candidates fit the step cap (120 + 480 + 480).
        assertTrue(workflow.contains("timeout 480"))
        // Re-running a failed attempt replaces the report instead
        // of failing on an artifact name conflict, and the job
        // stays secret-free and read-only.
        assertTrue(workflow.contains("overwrite: true"))
        assertFalse(workflow.contains("secrets."))
        // Shared NDK cache key with the main build workflow.
        assertTrue(
            workflow.contains(
                "key: ndk-27.2.12479018-\${{ runner.os }}",
            ),
        )
    }

    @Test
    fun packageServiceReadinessShellTimeoutsAndTestCounts() {
        // boot_completed precedes PackageManager readiness;
        // installing into that gap flakes the first run.
        assertTrue(workflow.contains("service check package"))
        assertTrue(workflow.contains("Package service not ready"))
        // Shell timeouts inside the step caps: a hung Gradle or
        // hung instrumented test ends as a failed step with logs
        // captured, not a job-cap kill eating the capture steps.
        assertTrue(workflow.contains("timeout 3300 ./gradlew"))
        assertTrue(workflow.contains("timeout 2400 ./gradlew"))
        // Summary carries executed-test counts so a green job
        // cannot hide "zero tests ran".
        assertTrue(workflow.contains("Tests executed:"))
        assertTrue(workflow.contains("androidTest-results"))
    }

    @Test
    fun zeroExecutedTestsFailTheJobNotJustTheSummary() {
        // The capture-step counts only print; the verify step is
        // the fail-capable gate. Its expected list must match the
        // class filter exactly, or a class could drop out of one
        // list and silently stop being checked.
        assertTrue(workflow.contains("Verify smoke tests actually executed"))
        assertTrue(
            workflow.contains("zero smoke tests executed"),
        )
        assertTrue(
            workflow.contains("Smoke classes with zero executed tests"),
        )
        val filter = Regex(
            """testInstrumentationRunnerArguments\.class=([^\s]+)""",
        ).find(workflow)?.groupValues?.get(1)?.split(",")
        val verifyBlock = workflow.substringAfter(
            "Verify smoke tests actually executed",
        ).substringBefore("Capture emulator logs")
        val expected = Regex(
            "\"(com\\.androidharness\\.[A-Za-z0-9_.]+DeviceTest)\"",
        ).findAll(verifyBlock).map { it.groupValues[1] }.toList()
        assertEquals(filter, expected)
        // Skipped-only classes count as zero executed, and XML
        // failures fail even if the Gradle step reported green.
        assertTrue(verifyBlock.contains("skipped"))
        assertTrue(verifyBlock.contains("androidTest-results"))
        // Report artifact is bound to the dispatched commit, and
        // the boot retry waits for the old emulator to actually
        // exit before recreating the AVD under it.
        assertTrue(
            workflow.contains(
                "name: device-smoke-report-\${{ github.sha }}",
            ),
        )
        assertTrue(workflow.contains("seq 1 20"))
    }
}
