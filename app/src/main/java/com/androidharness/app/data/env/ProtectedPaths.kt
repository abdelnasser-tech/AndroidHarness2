package com.androidharness.app.data.env

/**
 * Paths the app UID cannot read: other apps' private data and root-owned
 * system state. A shell command naming one of these used to run as the app
 * user in an app workspace and die with permission denied even when root
 * was connected and allowed, because routing only looked at the workspace,
 * never at the command. Detection is deliberately conservative: it only
 * upgrades routing when root is already ready and allowed (see
 * DeviceAccessPolicy preferRoot), so a false positive costs a root claim,
 * never a silent privilege grant, and an explicit access choice or a
 * Normal/Shizuku access mode is never overridden.
 */
object ProtectedPaths {
    const val OWN_PACKAGE = "com.androidharness.app2"

    // /data/data/<pkg>, /data/user/<id>/<pkg>, /data/user_de/<id>/<pkg>,
    // /data/misc/profiles/cur/<id>/<pkg> style per-app dirs.
    private val appData = Regex(
        """/data/(?:data|user/\d+|user_de/\d+|misc/profiles/(?:cur|ref)/\d+)/([A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+)+)"""
    )
    private val systemDirs = listOf(
        "/data/system", "/data/misc", "/data/property", "/data/vendor",
        "/data/ss", "/data/ota", "/metadata", "/persist", "/mnt/vendor/persist",
    )

    /** True when [path] itself is inside a protected location. */
    fun isProtected(path: String, ownPackage: String = OWN_PACKAGE): Boolean {
        // Root shells often reach the real root through init's mount
        // namespace: /proc/1/root/data/user/0/<pkg>/...
        val clean = path.trim().trim('"', '\'').removePrefix("/proc/1/root")
        if (!clean.startsWith("/")) return false
        appData.find(clean)?.let { return it.groupValues[1] != ownPackage }
        // /data/data and /data/user/<id> themselves are root-only listings.
        if (clean == "/data/data" || clean == "/data/user" || clean == "/data/user_de") return true
        if (Regex("""/data/(?:user|user_de)/\d+/?$""").matches(clean)) return true
        return systemDirs.any { clean == it || clean.startsWith("$it/") }
    }

    /** True when a shell [command] references any protected path. */
    fun references(command: String?, ownPackage: String = OWN_PACKAGE): Boolean {
        if (command.isNullOrBlank()) return false
        val command = command.replace("/proc/1/root/data/", "/data/")
        if (appData.findAll(command).any { it.groupValues[1] != ownPackage }) return true
        // Own private data is app-readable; do not let a system-dir prefix
        // (for example /data/misc/profiles) re-flag it.
        val command = appData.replace(command) { if (it.groupValues[1] == ownPackage) "/own" else it.value }
        // Bare per-app roots: ls /data/data, cd /data/user/0 && ...
        if (Regex("""/data/(?:data|user(?:_de)?(?:/\d+)?)(?=[\s"';&|)]|$)""").containsMatchIn(command)) return true
        return systemDirs.any { dir ->
            Regex(Regex.escape(dir) + """(?=[/\s"';&|)]|$)""").containsMatchIn(command)
        }
    }
}
