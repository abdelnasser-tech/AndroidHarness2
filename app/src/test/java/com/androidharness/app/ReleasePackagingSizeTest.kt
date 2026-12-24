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
    // Comment lines stripped before pinning: a comment naming a
    // forbidden flag/block must not trip a pin, and a comment
    // naming a required one must not satisfy it.
    private fun codeOnly(path: String): String =
        File(path).readLines()
            .filterNot {
                val line = it.trimStart()
                line.startsWith("#") || line.startsWith("//") ||
                    line.startsWith("<!--")
            }
            .joinToString("\n")

    private val buildFile = codeOnly("build.gradle.kts")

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

    @Test
    fun legacyPackagingNotUndoneByManifestOrSplits() {
        // useLegacyPackaging=true makes AGP emit extractNativeLibs=true
        // in the merged manifest; a source-manifest false would fight
        // it and break loadLibrary on the compressed libraries.
        val manifest = codeOnly("src/main/AndroidManifest.xml")
        assertFalse(manifest.contains("extractNativeLibs=\"false\""))
        // Single-ABI APK: no ABI splits block may reappear beside the
        // abiFilters pin above.
        assertFalse(buildFile.contains("splits {"))
        // The Play dynamic feature carries only the Vulkan backend and
        // must stay arm64-v8a like the base APK.
        val localGpu = codeOnly("../local_gpu/build.gradle.kts")
        assertTrue(localGpu.contains("abiFilters += listOf(\"arm64-v8a\")"))
    }

    @Test
    fun nativeLoadPathsSurviveExtraction() {
        // Legacy packaging extracts libraries at install; every load
        // must go through System.loadLibrary (linker search path over
        // the extracted directory) or an explicit filesDir path, never
        // System.load of a path inside the APK.
        val sources = File("src/main/java").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.path to it.readText() }
            .toList()
        val offenders = sources.filter { it.second.contains("System.load(") }.map { it.first }
        assertTrue("System.load( in: $offenders", offenders.isEmpty())
        for (lib in listOf("harness_local", "harness_device", "harness_pty", "harness_adb")) {
            assertTrue(lib, sources.any { it.second.contains("System.loadLibrary(\"$lib\")") })
        }
    }

    @Test
    fun sixteenKbPageAlignmentPinnedInSourceAndCi() {
        // Own CMake targets link 16 KB aligned, and the flexible-page
        // flag covers the FetchContent ggml/llama targets.
        val cmake = codeOnly("src/main/cpp/CMakeLists.txt")
        for (target in listOf(
            "harness_device", "harness_pty", "harness_adb",
            "harness_local", "harness_gpu_unavailable", "ggml-vulkan",
        )) {
            assertTrue(
                target,
                cmake.contains(
                    "target_link_options($target PRIVATE \"-Wl,-z,max-page-size=16384\")"
                ) || cmake.contains(
                    "target_link_options($target PRIVATE \"-Wl,-soname,libggml-vulkan.so\" \"-Wl,-z,max-page-size=16384\")"
                )
            )
        }
        assertTrue(buildFile.contains("-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"))
        // Dependency AAR libraries are invisible to source pins, so the
        // signed-APK identity gate checks PT_LOAD alignment and that
        // legacy packaging actually deflated the .so entries.
        val workflow = codeOnly("../.github/workflows/androidharness2-build.yml")
        assertTrue(workflow.contains("PT_LOAD p_align"))
        assertTrue(workflow.contains("min(aligns) < 16384"))
        assertTrue(workflow.contains("jniLibs.useLegacyPackaging regressed"))
    }
}
