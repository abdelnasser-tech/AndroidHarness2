package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the environment-managers god-object slice: the
 * Linux/wireless-ADB/Shizuku/Dhizuku/device-access/shell-router/
 * CodeGraph/JADX construction expressions live in
 * EnvironmentManagers.kt as AppContainer extensions, the container
 * keeps every declaration at its exact former position and only
 * delegates, and the construction arguments moved verbatim — no
 * construction-order, prompt, tool, schema, settings, or
 * cache-prefix change may ride along with the extraction.
 */
class EnvironmentManagersExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesAtSameDeclarationPositions() {
        val app = source("HarnessApp.kt")
        val delegates = listOf(
            "val linuxEnv = buildLinuxEnv()",
            "val wirelessAdb = buildWirelessAdb()",
            "val shizuku = buildShizuku()",
            "val dhizuku = buildDhizuku()",
            "val deviceAccess = buildDeviceAccess()",
            "val shellRouter = buildShellRouter()",
            "val codeGraph = buildCodeGraph()",
            "val jadx = buildJadx()",
            "val jadxMcpEnabled = buildJadxMcpEnabled()",
        )
        delegates.forEach { assertTrue(it, app.contains(it)) }
        // Declaration order inside the chain is unchanged.
        val positions = delegates.map { app.indexOf(it) }
        assertEquals(positions.sorted(), positions)
        // The chain still sits after fetchClient and before deployScope.
        assertTrue(positions.first() > app.indexOf("val fetchClient"))
        assertTrue(positions.last() < app.indexOf("val deployScope"))
        // The construction expressions themselves left the container.
        assertFalse(app.contains("LinuxEnvironmentManager(appContext)"))
        assertFalse(app.contains("WirelessAdbManager(appContext)"))
        assertFalse(app.contains("ShizukuManager(appContext"))
        assertFalse(app.contains("DhizukuManager(appContext)"))
        assertFalse(app.contains("DeviceAccessManager(appContext"))
        assertFalse(app.contains("ShellTierRouter(appContext"))
        assertFalse(app.contains("CodeGraphManager(linuxEnv"))
        assertFalse(app.contains("JadxManager(linuxEnv)"))
    }

    @Test
    fun constructionArgumentsAreVerbatim() {
        val moved = source("EnvironmentManagers.kt")
        val expected = listOf(
            "internal fun AppContainer.buildLinuxEnv()",
            "com.androidharness.app.data.env.LinuxEnvironmentManager(appContext) { keys.githubToken() }",
            "internal fun AppContainer.buildWirelessAdb()",
            "com.androidharness.app.data.env.adb.WirelessAdbManager(appContext)",
            "internal fun AppContainer.buildShizuku()",
            "com.androidharness.app.data.env.ShizukuManager(appContext, wireless = wirelessAdb)",
            "internal fun AppContainer.buildDhizuku()",
            "com.androidharness.app.data.env.DhizukuManager(appContext)",
            "internal fun AppContainer.buildDeviceAccess()",
            "com.androidharness.app.data.env.DeviceAccessManager(appContext, shizuku, linuxEnv,",
            "projectForSession = { sessions.session(it)?.projectId }, dhizuku = dhizuku)",
            "internal fun AppContainer.buildShellRouter()",
            "com.androidharness.app.data.env.ShellTierRouter(appContext, shizuku, linuxEnv, deviceAccess)",
            "internal fun AppContainer.buildCodeGraph()",
            "com.androidharness.app.data.env.CodeGraphManager(linuxEnv, shellRouter)",
            "internal fun AppContainer.buildJadx()",
            "com.androidharness.app.data.env.JadxManager(linuxEnv)",
            "internal fun AppContainer.buildJadxMcpEnabled() = AtomicBoolean(false)",
        )
        expected.forEach { assertTrue(it, moved.contains(it)) }
        val positions = expected.map { moved.indexOf(it) }
        assertEquals(positions.sorted(), positions)
    }
}
