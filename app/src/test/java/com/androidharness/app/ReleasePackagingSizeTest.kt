package com.androidharness.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pins for release APK size packaging.
 *
 * Measured on the delivered 4.1-90 APK (69.9 MB): stored native
 * libraries were 28.5 MB of it and deflate to ~11 MB, Bouncy
 * Castle's Picnic parameter matrices added ~1.2 MB of
 * incompressible jar resources the app never reads, and
 * resources.arsc (12.1 MB, 21 locales) is stored by AGP with no
 * supported flag to compress it. These pins keep the two real
 * wins from being reverted by accident; the trade-off (native
 * libraries extract at install instead of mmap-ing from the APK)
 * is recorded beside the flag in build.gradle.kts.
 */
class ReleasePackagingSizeTest {
    private val buildFile = File("build.gradle.kts").readText()

    @Test
    fun nativeLibrariesCompressInApk() {
        assertTrue(buildFile.contains("jniLibs.useLegacyPackaging = true"))
        assertFalse(buildFile.contains("jniLibs.useLegacyPackaging = false"))
        // The GPU backend still ships separately, never in the APK.
        assertTrue(buildFile.contains("jniLibs.excludes += \"**/libggml-vulkan.so\""))
    }

    @Test
    fun unreadDependencyResourcesAreExcluded() {
        // BC is used only for the ADB pairing certificate (AdbKey).
        assertTrue(buildFile.contains("\"org/bouncycastle/pqc/legacy/picnic/**\""))
        assertTrue(buildFile.contains("\"DebugProbesKt.bin\""))
        assertTrue(buildFile.contains("\"kotlin-tooling-metadata.json\""))
        assertTrue(buildFile.contains("\"google/protobuf/*.proto\""))
    }

    @Test
    fun singleAbiFilterStays() {
        // The other half of the size story: one ABI, arm64-v8a,
        // unless the CI emulator property swaps it for device tests.
        assertTrue(buildFile.contains("ndk { abiFilters += listOf(appAbi) }"))
        assertTrue(buildFile.contains("val appAbi = ciTestAbi ?: \"arm64-v8a\""))
    }
}
