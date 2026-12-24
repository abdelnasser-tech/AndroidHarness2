package com.androidharness.app

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Environment-manager construction extracted from [AppContainer]
 * (god-object slice): the Linux environment, wireless ADB, Shizuku,
 * Dhizuku, device-access, shell-tier router, CodeGraph, and JADX
 * managers, plus the JADX MCP enable flag. The container keeps each
 * declaration at its exact former position and only delegates here,
 * so construction order is identical by construction: every builder
 * reads only members declared earlier in the container (keys,
 * sessions, and the managers above it in this chain), exactly as the
 * inline initializers did. No prompt, tool, schema, settings, or
 * cache-prefix change.
 */

/** Delegates from [AppContainer.linuxEnv]; see there for position. */
internal fun AppContainer.buildLinuxEnv() =
    com.androidharness.app.data.env.LinuxEnvironmentManager(appContext) { keys.githubToken() }

/** Delegates from [AppContainer.wirelessAdb]; see there for position. */
internal fun AppContainer.buildWirelessAdb() =
    com.androidharness.app.data.env.adb.WirelessAdbManager(appContext)

/** Delegates from [AppContainer.shizuku]; see there for position. */
internal fun AppContainer.buildShizuku() =
    com.androidharness.app.data.env.ShizukuManager(appContext, wireless = wirelessAdb)

/** Delegates from [AppContainer.dhizuku]; see there for position. */
internal fun AppContainer.buildDhizuku() =
    com.androidharness.app.data.env.DhizukuManager(appContext)

/** Delegates from [AppContainer.deviceAccess]; see there for position. */
internal fun AppContainer.buildDeviceAccess() =
    com.androidharness.app.data.env.DeviceAccessManager(appContext, shizuku, linuxEnv,
        projectForSession = { sessions.session(it)?.projectId }, dhizuku = dhizuku)

/** Delegates from [AppContainer.shellRouter]; see there for position. */
internal fun AppContainer.buildShellRouter() =
    com.androidharness.app.data.env.ShellTierRouter(appContext, shizuku, linuxEnv, deviceAccess)

/** Delegates from [AppContainer.codeGraph]; see there for position. */
internal fun AppContainer.buildCodeGraph() =
    com.androidharness.app.data.env.CodeGraphManager(linuxEnv, shellRouter)

/** Delegates from [AppContainer.jadx]; see there for position. */
internal fun AppContainer.buildJadx() =
    com.androidharness.app.data.env.JadxManager(linuxEnv)

/** Delegates from [AppContainer.jadxMcpEnabled]; see there for position. */
internal fun AppContainer.buildJadxMcpEnabled() = AtomicBoolean(false)
