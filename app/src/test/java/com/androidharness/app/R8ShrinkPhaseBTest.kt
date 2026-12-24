package com.androidharness.app

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pins for R8 phase B (shrink-only release minification).
 *
 * Release builds shrink dead code and unused resources, but
 * proguard-rules.pro forbids optimization and obfuscation, so nothing
 * is renamed: JNI RegisterNatives lookups, Shizuku/root user-service
 * instantiation by class name, WorkManager's persisted worker names,
 * JavaScript interface methods, and persisted enum names all keep
 * their exact source names, and stack traces stay readable. These
 * pins keep a future edit from quietly enabling obfuscation or
 * dropping a keep rule for a reflectively reached entry point; the
 * OOM history that disabled minify (4-ABI builds, pre-ccache, smaller
 * assemble JVM) is recorded beside the flags in build.gradle.kts.
 */
class R8ShrinkPhaseBTest {
    private val buildFile = File("build.gradle.kts").readText()
    private val rules = File("proguard-rules.pro").readText()
    private val gradleProperties = File("../gradle.properties").readText()

    @Test
    fun releaseShrinksCodeAndResources() {
        assertTrue(buildFile.contains("isMinifyEnabled = true"))
        assertTrue(buildFile.contains("isShrinkResources = true"))
        assertFalse(buildFile.contains("isMinifyEnabled = false"))
        assertFalse(buildFile.contains("isShrinkResources = false"))
        assertTrue(
            buildFile.contains(
                "proguardFiles(getDefaultProguardFile(\"proguard-android-optimize.txt\"), \"proguard-rules.pro\")"
            )
        )
    }

    @Test
    fun shrinkOnlyNoObfuscationNoOptimizationNoFullMode() {
        assertTrue(rules.contains("-dontoptimize"))
        assertTrue(rules.contains("-dontobfuscate"))
        assertTrue(gradleProperties.contains("android.enableR8.fullMode=false"))
    }

    @Test
    fun nameBasedEntryPointsAreKept() {
        // JNI RegisterNatives literal class name (adb_pairing.cpp).
        assertTrue(rules.contains("-keep class com.androidharness.app.data.env.adb.PairingContext"))
        // Other native-method holders.
        assertTrue(rules.contains("-keep class com.androidharness.app.local.LocalNative"))
        assertTrue(rules.contains("-keep class com.androidharness.app.local.DeviceTelemetry"))
        assertTrue(rules.contains("-keep class com.androidharness.app.terminal.Pty"))
        // Instantiated by class name in another process.
        assertTrue(rules.contains("-keep class com.androidharness.app.data.env.HarnessUserService"))
        assertTrue(rules.contains("-keep class com.androidharness.app.data.env.RootHarnessService"))
        assertTrue(rules.contains("-keep class com.androidharness.app.data.env.ShizukuCompatMain"))
        assertTrue(rules.contains("-keep class com.androidharness.app.IHarnessService"))
        // JS bridge methods are called by name from WebView pages.
        assertTrue(rules.contains("@android.webkit.JavascriptInterface <methods>;"))
        // WorkManager persists worker class names across upgrades.
        assertTrue(rules.contains("-keepnames class * extends androidx.work.ListenableWorker"))
        // Persisted enum names.
        assertTrue(rules.contains("-keepclassmembers enum *"))
        // Reflection-instantiated SSH/security providers and protobuf.
        assertTrue(rules.contains("-keep class com.jcraft.jsch.**"))
        assertTrue(rules.contains("-keep class org.bouncycastle.**"))
        assertTrue(rules.contains("com.google.protobuf.GeneratedMessage"))
    }

    @Test
    fun reflectiveLibraryEntryPointsAreKept() {
        // Nested JNI callbacks are resolved by native code by name.
        assertTrue(rules.contains("-keep class com.androidharness.app.local.LocalNative\$*"))
        assertTrue(rules.contains("-keep class com.androidharness.app.local.DeviceTelemetry\$*"))
        assertTrue(rules.contains("-keep class com.androidharness.app.terminal.Pty\$*"))
        // Room loads generated _Impl classes by name suffix.
        assertTrue(rules.contains("-keep class * extends androidx.room.RoomDatabase"))
        assertTrue(rules.contains("-keep class com.androidharness.**_Impl"))
        // kotlinx-serialization generated serializers.
        assertTrue(rules.contains("@kotlinx.serialization.Serializable"))
        assertTrue(rules.contains("-keep class **\$\$serializer"))
        // JCA provider + reflectively loaded libraries.
        assertTrue(rules.contains("-keep class org.conscrypt.**"))
        assertTrue(rules.contains("-keep class com.google.mlkit.**"))
        assertTrue(rules.contains("-keep class dev.cel.**"))
        assertTrue(rules.contains("-keep class com.topjohnwu.superuser.**"))
        assertTrue(rules.contains("-keep class moe.shizuku.**"))
        assertTrue(rules.contains("-keep class com.rosan.dhizuku.**"))
        assertTrue(rules.contains("-keep class io.github.rosemoe.sora.**"))
        assertTrue(rules.contains("-keep class com.google.android.play.core.**"))
        assertTrue(rules.contains("-keep class androidx.javascriptengine.**"))
        assertTrue(rules.contains("-adaptresourcefilecontents META-INF/services/*"))
    }

    @Test
    fun round9ReflectionJniSerializationKeeps() {
        // WorkManager: keepnames alone does not keep the class or its
        // reflectively invoked (Context, WorkerParameters) constructor.
        assertTrue(rules.contains("-keep class * extends androidx.work.ListenableWorker"))
        assertTrue(
            rules.contains(
                "<init>(android.content.Context, androidx.work.WorkerParameters);"
            )
        )
        // JNI callbacks resolved by name on the implementation class.
        assertTrue(
            rules.contains(
                "-keep class * implements " +
                    "com.androidharness.app.local.LocalNative\$Callback"
            )
        )
        assertTrue(
            rules.contains(
                "-keep class * implements " +
                    "com.androidharness.app.local.LocalNative\$ChatCallback"
            )
        )
        assertTrue(
            rules.contains(
                "-keep class * implements " +
                    "com.androidharness.app.local.LocalNative\$BenchmarkCallback"
            )
        )
        assertTrue(
            rules.contains(
                "-keep class com.androidharness.app.data.env.adb.PairingContext\$*"
            )
        )
        // Factory/ServiceLoader-loaded archive codecs.
        assertTrue(rules.contains("-keep class org.apache.commons.compress.**"))
        assertTrue(rules.contains("-keep class org.tukaani.xz.**"))
        // Legacy EncryptedSharedPreferences migration (Tink-backed).
        assertTrue(rules.contains("-keep class androidx.security.crypto.**"))
        assertTrue(rules.contains("-keep class com.google.crypto.tink.**"))
        // Guava loads Finalizer by literal class name.
        assertTrue(
            rules.contains("-keep class com.google.common.base.internal.Finalizer")
        )
        // Reflective generic resolution + serializer constructors.
        assertTrue(rules.contains("-keepattributes Signature,Exceptions"))
        assertTrue(
            rules.contains(
                "-keepclassmembers @kotlinx.serialization.Serializable class **"
            )
        )
    }

    @Test
    fun loopBreakerAndCardClassesAreKept() {
        // Loop-breaker card state, its action enum, the loop guard,
        // and the deterministic-failure policy: enum names and
        // error-class strings surface in diagnostics/steering text,
        // so shrinking must not drop them.
        for (cls in listOf(
            "com.androidharness.app.agent.LoopBreakerInfo",
            "com.androidharness.app.agent.LoopBreakerAction",
            "com.androidharness.app.agent.LoopGuard",
            "com.androidharness.app.agent.LoopGuardStage",
            "com.androidharness.app.agent.LoopGuardReason",
            "com.androidharness.app.agent.LoopGuardVerdict",
            "com.androidharness.app.agent.DeterministicToolFailureLoop",
        )) {
            assertTrue(cls, rules.contains("-keep class $cls { *; }"))
        }
    }

    @Test
    fun releaseWorkflowVerifiesR8MappingSanity() {
        val workflow = File("../.github/workflows/androidharness2-build.yml").readText()
        // Sanity step runs before the mapping upload and fails the
        // build if a loop-breaker class vanished or any app class
        // was renamed (shrink-only violation).
        val sanity = workflow.indexOf("Verify R8 mapping sanity")
        val upload = workflow.indexOf("Upload R8 mapping file")
        assertTrue(sanity in 0 until upload)
        assertTrue(workflow.contains("test -s \"\$MAPPING\""))
        assertTrue(workflow.contains("missing or renamed in R8 mapping"))
        assertTrue(workflow.contains("shrink-only violated"))
        for (cls in listOf(
            "com.androidharness.app.agent.LoopBreakerInfo",
            "com.androidharness.app.agent.LoopBreakerAction",
            "com.androidharness.app.agent.LoopGuard",
            "com.androidharness.app.agent.DeterministicToolFailureLoop",
        )) {
            assertTrue(cls, workflow.contains(cls))
        }
    }

    @Test
    fun releaseWorkflowUploadsR8MappingArtifact() {
        val workflow = File("../.github/workflows/androidharness2-build.yml").readText()
        assertTrue(workflow.contains("name: androidharness2-r8-mapping"))
        assertTrue(workflow.contains("path: app/build/outputs/mapping/release/mapping.txt"))
        // Mapping is an internal run artifact, not a release asset:
        // the publish job must not reference it.
        val publish = workflow.substringAfter("\n  publish:")
        assertFalse(publish.contains("r8-mapping"))
        assertFalse(publish.contains("mapping.txt"))
    }

    @Test
    fun releaseWorkflowEveryStepHasTimeout() {
        val workflow = File("../.github/workflows/androidharness2-build.yml").readText()
        // A hanging step must name itself via its own timeout instead
        // of silently eating the whole job cap (first R8 release).
        val steps = Regex("(?m)^ {6}- name: ").findAll(workflow).count()
        val stepTimeouts = Regex("(?m)^ {8}timeout-minutes: ").findAll(workflow).count()
        assertTrue("steps=$steps timeouts=$stepTimeouts", steps > 0 && steps == stepTimeouts)
    }

    @Test
    fun releaseWorkflowAssembleSummaryAndCacheKey() {
        val workflow = File("../.github/workflows/androidharness2-build.yml").readText()
        // Summary makes a slow run diagnosable from the run page:
        // elapsed, cache exact-vs-restored, APK/mapping sizes, ccache.
        assertTrue(workflow.contains("Assemble step summary"))
        assertTrue(workflow.contains("GITHUB_STEP_SUMMARY"))
        assertTrue(workflow.contains("steps.cxx-cache.outputs.cache-matched-key"))
        assertTrue(workflow.contains("ccache --show-stats"))
        // Native cache key must not hash build.gradle.kts: the version
        // bump changes it every release, guaranteeing an exact miss.
        assertTrue(
            workflow.contains(
                "hashFiles('app/src/main/cpp/**', 'gradle.properties')"
            )
        )
        assertFalse(workflow.contains("'app/build.gradle.kts', 'gradle.properties'"))
        // Mapping uploads even when sanity fails (debugging evidence).
        val upload = workflow.substringAfter("Upload R8 mapping file")
            .substringBefore("- name:")
        assertTrue(upload.contains("if: always()"))
    }

    @Test
    fun round13DeviceHardwareAndNativeSafetyNet() {
        // DeviceHardware (not DeviceTelemetry, the plain class in the
        // same file) holds the external fun exported as
        // Java_..._local_DeviceHardware_neuralDevices.
        assertTrue(
            rules.contains(
                "-keep class com.androidharness.app.local.DeviceHardware { *; }"
            )
        )
        // Generic floor: no class with native methods, and none of
        // those methods, may shrink away.
        assertTrue(rules.contains("-keepclasseswithmembers class * {"))
        assertTrue(rules.contains("native <methods>;"))
    }
}
