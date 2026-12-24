package com.androidharness.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pins for the CI device-test ABI swap in app/build.gradle.kts.
 *
 * The instrumented suite can only run in CI on x86_64 emulators, but the
 * shipped app is arm64-v8a only. `-Pah2.ciTestAbi=x86_64` is the one
 * sanctioned swap, and these pins keep it from quietly becoming a way to
 * build a wrong-ABI release: the default stays arm64-v8a, x86_64 is the
 * only accepted value, release packaging refuses the property, and the
 * GPU-runtime packaging follows the same ABI the filter built (a
 * hard-coded arm64-v8a there would fail every emulator test build at
 * prepareGpuRuntimeDebug, since only x86_64 native code exists).
 */
class CiTestAbiBuildTest {
    private val buildFile = File("build.gradle.kts").readText()

    @Test
    fun ciTestAbiDefaultsToArm64AndAcceptsOnlyX86_64() {
        assertTrue(buildFile.contains("providers.gradleProperty(\"ah2.ciTestAbi\")"))
        assertTrue(buildFile.contains("ciTestAbi == null || ciTestAbi == \"x86_64\""))
        assertTrue(buildFile.contains("val appAbi = ciTestAbi ?: \"arm64-v8a\""))
        assertTrue(buildFile.contains("ndk { abiFilters += listOf(appAbi) }"))
        // No second hard-coded filter may sneak the release ABI back in
        // or widen the shipped APK beyond the one selected ABI.
        assertFalse(buildFile.contains("abiFilters += listOf(\"arm64-v8a\")"))
    }

    @Test
    fun ciTestAbiRefusesReleasePackaging() {
        assertTrue(buildFile.contains("\"assembleRelease\", \"bundleRelease\", \"packageRelease\""))
        assertTrue(buildFile.contains("\"installRelease\", \"assembleUnsignedRelease\""))
        assertTrue(buildFile.contains("refusing to \" +\n            \"package a release APK/AAB"))
    }

    @Test
    fun gpuRuntimePackagingFollowsSelectedAbi() {
        assertTrue(buildFile.contains("@get:Input abstract val gpuAbi: Property<String>"))
        assertTrue(buildFile.contains("for (abi in listOf(gpuAbi.get()))"))
        assertTrue(buildFile.contains("gpuAbi.set(appAbi)"))
        assertFalse(buildFile.contains("for (abi in listOf(\"arm64-v8a\"))"))
    }

    @Test
    fun connectedTestsRunWithAnimationsDisabled() {
        assertTrue(buildFile.contains("animationsDisabled = true"))
    }
}
