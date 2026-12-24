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
}
