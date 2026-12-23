package com.androidharness.app.data.env

import android.system.Os
import com.androidharness.app.tools.Tool
import com.androidharness.app.tools.ToolContext
import com.androidharness.app.tools.ToolFailure
import com.androidharness.app.tools.ToolResult
import com.androidharness.app.tools.mcp.McpConnection
import com.androidharness.app.tools.mcp.McpServerConfig
import com.androidharness.app.tools.mcp.normalizeMcpSchema
import com.androidharness.app.workspace.WorkspaceFs
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

internal object JadxProvision {
    /** Known-good floor shipped with the app. Auto update moves past it. */
    const val VERSION = "0.9.0"
    const val LATEST_API =
        "https://api.github.com/repos/1013503897/jadx-headless-mcp/releases/latest"

    fun assetFor(version: String): String = "jadx-headless-mcp-$version-all.jar"
    fun urlFor(version: String): String =
        "https://github.com/1013503897/jadx-headless-mcp/releases/download/v$version/${assetFor(version)}"

    data class LatestRelease(val version: String, val assetUrl: String, val sha256: String?)

    /**
     * Parse the GitHub latest-release JSON. The asset must be the
     * versioned all-jar; GitHub's per-asset digest, when present, is the
     * checksum to verify. Null for anything unrecognized, which keeps
     * the installed version instead of guessing.
     */
    fun parseLatest(json: String): LatestRelease? = runCatching {
        val root = kotlinx.serialization.json.Json.parseToJsonElement(json)
            as? JsonObject ?: return null
        val tag = (root["tag_name"] as? JsonPrimitive)?.contentOrNull ?: return null
        val version = tag.removePrefix("v").trim()
        if (!version.matches(Regex("[0-9]+(\\.[0-9]+)+([.-][A-Za-z0-9.]+)?"))) return null
        val assets = root["assets"] as? kotlinx.serialization.json.JsonArray ?: return null
        val asset = assets.mapNotNull { it as? JsonObject }.firstOrNull {
            (it["name"] as? JsonPrimitive)?.contentOrNull == assetFor(version)
        } ?: return null
        val url = (asset["browser_download_url"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.startsWith("https://github.com/1013503897/jadx-headless-mcp/") }
            ?: return null
        val digest = (asset["digest"] as? JsonPrimitive)?.contentOrNull
            ?.removePrefix("sha256:")?.takeIf { it.matches(Regex("[0-9a-fA-F]{64}")) }
        LatestRelease(version, url, digest)
    }.getOrNull()

    fun isNewer(candidate: String, installed: String): Boolean {
        fun parts(v: String) = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val a = parts(candidate); val b = parts(installed)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
    const val ASSET = "jadx-headless-mcp-0.9.0-all.jar"
    const val SHA256 = "690e9e822dc28f004b12d15cc621a2876b81afc60f16c7a3d27350aeea6d6f00"
    const val URL = "https://github.com/1013503897/jadx-headless-mcp/releases/download/v0.9.0/$ASSET"
    const val MAX_BYTES = 90L * 1024 * 1024
    const val MARKER = ".harness-jadx-version"
    const val MAX_OUTPUT_CHARS = 120_000

    fun launcher(asset: String = ASSET): String = """
        |#!/system/bin/sh
        |case "${'$'}0" in
        |  */*) DIR="${'$'}{0%/*}" ;;
        |  *) DIR="." ;;
        |esac
        |PREFIX="${'$'}(cd "${'$'}DIR/.." && pwd)"
        |JAR="${'$'}PREFIX/jadx/$asset"
        |JAVA_HOME=
        |for d in "${'$'}PREFIX"/lib/jvm/java-*-openjdk; do
        |  if [ -x "${'$'}d/bin/java" ]; then JAVA_HOME="${'$'}d"; fi
        |done
        |if [ ! -f "${'$'}JAR" ] || [ -z "${'$'}JAVA_HOME" ]; then
        |  echo "jadx-mcp: runtime incomplete. Reinstall APK Analysis from Settings, Code intelligence." >&2
        |  exit 127
        |fi
        |export JAVA_HOME
        |LD_LIBRARY_PATH="${'$'}JAVA_HOME/lib/server:${'$'}JAVA_HOME/lib:${'$'}JAVA_HOME/lib/jli:${'$'}PREFIX/lib"
        |export LD_LIBRARY_PATH
        |mkdir -p "${'$'}PREFIX/jadx/tmp"
        |LINKER=
        |for c in /system/bin/linker64 /apex/com.android.runtime/bin/linker64 /system/bin/linker; do
        |  if [ -x "${'$'}c" ]; then LINKER="${'$'}c"; break; fi
        |done
        |set -- -Xms128M -Xmx1536M -XX:MaxRAMPercentage=35.0 -Djava.io.tmpdir="${'$'}PREFIX/jadx/tmp" -Dorg.slf4j.simpleLogger.logFile=System.err -Dorg.slf4j.simpleLogger.defaultLogLevel=warn -Dorg.slf4j.simpleLogger.showDateTime=false -Dorg.slf4j.simpleLogger.showThreadName=false -Dorg.slf4j.simpleLogger.levelInBrackets=true -jar "${'$'}JAR" --transport stdio --threads 4 --max-source-bytes 60000 --code-cache-size 64 --resources lite --decompile-timeout-ms 90000
        |if [ -n "${'$'}LINKER" ]; then
        |  exec "${'$'}LINKER" "${'$'}JAVA_HOME/bin/java" "${'$'}@"
        |fi
        |exec "${'$'}JAVA_HOME/bin/java" "${'$'}@"
        |""".trimMargin()

    /**
     * The status line under the toggle, derived from the live state every
     * render. The old install-result message said "Enable it" forever, even
     * with the toggle on, because it was stored text, not state.
     */
    fun statusText(version: String?, enabled: Boolean, running: Boolean): String = when {
        version == null -> "Not installed. Install it, then enable to expose JADX tools in Code chats."
        enabled && running -> "Enabled. The JADX server is running; its tools are available in Code chats."
        enabled -> "Enabled. JADX tools are available for the next Code run; the server starts on demand."
        else -> "APK Analysis $version installed. Enable it to expose JADX tools in Code chats."
    }

    fun capOutput(text: String): String =
        if (text.length <= MAX_OUTPUT_CHARS) text
        else text.take(MAX_OUTPUT_CHARS) + "\n[output truncated at $MAX_OUTPUT_CHARS chars]"

    fun allowedLoadPath(path: String, workspaceRoot: File, prefix: File): Boolean {
        val file = runCatching { File(path).canonicalFile }.getOrNull() ?: return false
        if (!file.isFile) return false
        val roots = listOf(
            workspaceRoot,
            File("/storage/emulated/0/Download"),
            File("/storage/emulated/0/Downloads"),
            if (prefix.name == "linux") prefix.parentFile ?: prefix else prefix,
        ).mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
        return roots.any { file.path == it.path || file.path.startsWith(it.path + File.separator) }
    }
}

data class JadxState(
    val version: String? = null,
    val latest: String? = null,
    val running: Boolean = false,
    val busy: Boolean = false,
    val action: String? = null,
    val message: String? = null,
    val failed: Boolean = false,
)

/** Optional app-owned JADX MCP. Off by default, absent from user MCP config. */
class JadxManager(private val linuxEnv: LinuxEnvironmentManager) {
    private val mcp = JadxMcp(linuxEnv)
    private val marker get() = File(linuxEnv.prefix, JadxProvision.MARKER)
    private val root get() = File(linuxEnv.prefix, "jadx")
    private val jar get() = File(root, JadxProvision.ASSET)
    private val launcher get() = File(linuxEnv.prefix, "bin/jadx-mcp")
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.MINUTES)
        .callTimeout(20, TimeUnit.MINUTES)
        .build()
    private val _state = MutableStateFlow(JadxState(version = installedVersion()))
    val state: StateFlow<JadxState> = _state

    private fun installedVersion(): String? {
        if (!launcher.isFile) return null
        val version = runCatching { marker.readText().trim() }.getOrNull()
            ?.ifBlank { null } ?: return null
        return version.takeIf { File(root, JadxProvision.assetFor(it)).isFile }
    }

    fun isInstalled(): Boolean = installedVersion() != null
    fun isAvailable(workspace: WorkspaceFs): Boolean =
        linuxEnv.isReady && workspace.shellRoot != null && isInstalled() &&
            AndroidBuildToolchain.javaHome(linuxEnv.prefix) != null

    suspend fun agentTools(workspace: WorkspaceFs, enabled: () -> Boolean): List<Tool> =
        if (!enabled() || !isAvailable(workspace)) emptyList()
        else mcp.tools(workspace) { enabled() && isAvailable(workspace) }

    suspend fun refresh(): JadxState {
        val next = _state.value.copy(version = installedVersion(), running = mcp.isRunning())
        _state.value = next
        return next
    }

    suspend fun shutdown() = mcp.shutdown()

    suspend fun installOrUpdate(): JadxState =
        installVersion(JadxProvision.VERSION, JadxProvision.URL, JadxProvision.SHA256)

    /**
     * Auto update to the latest upstream release, called only when idle
     * and already installed. Staged download, checksum verify when
     * GitHub publishes a digest (the pinned floor always verifies),
     * jar sanity, swap with the old jar kept, MCP start probe, and
     * rollback to the old jar and marker on any failure. Enabled state
     * and config are untouched.
     */
    suspend fun autoUpdate(): JadxState {
        val installed = installedVersion() ?: return refresh()
        val latest = withContext(Dispatchers.IO) {
            runCatching {
                client.newCall(Request.Builder().url(JadxProvision.LATEST_API)
                    .header("Accept", "application/vnd.github+json").build())
                    .execute().use { response ->
                        if (!response.isSuccessful) null
                        else response.body?.string()?.let { JadxProvision.parseLatest(it) }
                    }
            }.getOrNull()
        }
        if (latest == null) {
            return refresh().copy(message =
                "JADX auto update check failed; $installed kept.").also { _state.value = it }
        }
        _state.value = _state.value.copy(latest = latest.version)
        if (!JadxProvision.isNewer(latest.version, installed)) return refresh()
        return installVersion(latest.version, latest.assetUrl, latest.sha256)
    }

    private suspend fun installVersion(
        version: String, url: String, expectedSha256: String?,
    ): JadxState = busy("Installing APK Analysis $version") {
        val prep = linuxEnv.install(listOf("bash", "openjdk-21"), requester = "APK Analysis settings")
        if (prep.isFailure) throw IllegalStateException("Linux environment could not be prepared: ${prep.exceptionOrNull()?.message}")
        if (AndroidBuildToolchain.javaHome(linuxEnv.prefix) == null) {
            throw IllegalStateException("OpenJDK 21 is missing after install.")
        }
        val previousVersion = installedVersion()
        val asset = JadxProvision.assetFor(version)
        val target = File(root, asset)
        val backup = File(root, asset + ".old")
        try {
            withContext(Dispatchers.IO) {
                val work = File(linuxEnv.appPrivateScratch, "jadx").apply { mkdirs() }
                val part = File(work, asset + ".part")
                try {
                    downloadVerified(part, url, expectedSha256, version)
                    checkJar(part)
                    root.mkdirs()
                    val staged = File(root, asset + ".new")
                    part.copyTo(staged, overwrite = true)
                    if (target.isFile) target.copyTo(backup, overwrite = true)
                    if (!staged.renameTo(target)) {
                        target.delete()
                        check(staged.renameTo(target)) { "Could not activate the JADX jar." }
                    }
                    launcher.parentFile?.mkdirs()
                    launcher.writeText(JadxProvision.launcher(asset))
                    Os.chmod(launcher.absolutePath, 0x1ED)
                    marker.writeText(version)
                } finally {
                    part.delete()
                }
            }
            // Compatibility gate: the new server must answer MCP
            // initialize before this counts as updated.
            mcp.probeLocked(root.apply { mkdirs() })
            backup.delete()
            if (previousVersion != null && previousVersion != version) {
                File(root, JadxProvision.assetFor(previousVersion)).delete()
            }
        } catch (e: Exception) {
            // Rollback: old jar, launcher, and marker back in place.
            withContext(Dispatchers.IO) {
                runCatching {
                    if (backup.isFile) {
                        target.delete()
                        backup.renameTo(target)
                    }
                    if (previousVersion != null) {
                        launcher.writeText(
                            JadxProvision.launcher(JadxProvision.assetFor(previousVersion)))
                        Os.chmod(launcher.absolutePath, 0x1ED)
                        marker.writeText(previousVersion)
                    }
                }
            }
            throw IllegalStateException(
                "JADX $version failed (${e.message}); " +
                    (previousVersion?.let { "$it kept." } ?: "nothing installed."))
        }
        linuxEnv.ensureShims(force = true)
        linuxEnv.invalidateExternalToolDeploy()
        "APK Analysis $version installed automatically."
    }

    /** Staged jar must be a readable zip with a manifest main class. */
    private fun checkJar(file: File) {
        java.util.zip.ZipFile(file).use { zip ->
            val manifest = zip.getEntry("META-INF/MANIFEST.MF")
                ?: throw IllegalStateException("JADX jar has no manifest.")
            val text = zip.getInputStream(manifest).readBytes().decodeToString()
            if ("Main-Class" !in text) throw IllegalStateException("JADX jar has no main class.")
        }
    }

    suspend fun uninstall(): JadxState = busy("Removing APK Analysis") {
        withContext(Dispatchers.IO) {
            root.deleteRecursively()
            launcher.delete()
            marker.delete()
        }
        linuxEnv.ensureShims(force = true)
        linuxEnv.invalidateExternalToolDeploy()
        "APK Analysis removed. Shared OpenJDK was kept."
    }

    private suspend fun busy(action: String, block: suspend () -> String): JadxState {
        _state.value = _state.value.copy(busy = true, action = action, message = null, failed = false)
        return try {
            val message = mcp.paused { block() }
            JadxState(version = installedVersion(), running = mcp.isRunning(), message = message).also { _state.value = it }
        } catch (e: kotlinx.coroutines.CancellationException) {
            _state.value = _state.value.copy(busy = false, action = null)
            throw e
        } catch (e: Exception) {
            JadxState(version = installedVersion(), running = mcp.isRunning(), message = e.message ?: "APK Analysis failed.", failed = true)
                .also { _state.value = it }
        }
    }

    private fun downloadVerified(dest: File, url: String, expectedSha256: String?, version: String) {
        dest.parentFile?.mkdirs()
        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code} downloading JADX MCP")
            val body = response.body ?: throw IllegalStateException("Empty JADX MCP download")
            if (body.contentLength() > JadxProvision.MAX_BYTES) throw IllegalStateException("JADX MCP download is too large.")
            val digest = MessageDigest.getInstance("SHA-256")
            var read = 0L
            dest.outputStream().use { out ->
                body.byteStream().use { input ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        read += n
                        if (read > JadxProvision.MAX_BYTES) throw IllegalStateException("JADX MCP download is too large.")
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        _state.value = _state.value.copy(action = "Downloading JADX MCP (${read / (1024 * 1024)} MB)")
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (expectedSha256 != null &&
                !actual.equals(expectedSha256, ignoreCase = true)) {
                dest.delete()
                throw IllegalStateException("JADX MCP $version checksum mismatch. Download refused.")
            }
        }
    }
}

internal class JadxMcp(private val linuxEnv: LinuxEnvironmentManager) {
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var connection: McpConnection? = null
    private var root: File? = null
    private var idleJob: Job? = null

    private fun close() {
        connection?.close()
        connection = null
        root = null
    }

    fun isRunning(): Boolean = connection?.isAlive == true

    suspend fun shutdown() = mutex.withLock {
        idleJob?.cancel()
        close()
    }

    suspend fun <T> paused(block: suspend () -> T): T = mutex.withLock {
        idleJob?.cancel()
        close()
        block()
    }

    private fun retireWhenIdle() {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(5 * 60_000L)
            mutex.withLock { close() }
        }
    }

    private suspend fun connect(cwd: File): McpConnection {
        connection?.let { if (root == cwd && it.isAlive) return it }
        close()
        val log = File(linuxEnv.prefix, "jadx/server.log").apply { parentFile?.mkdirs() }
        if (log.length() > 512 * 1024) log.writeText("")
        val conn = McpConnection(
            serverName = "JADX",
            config = McpServerConfig(name = "JADX", command = "jadx-mcp"),
            processFactory = {
                linuxEnv.shellProcessBuilder(
                    "exec /system/bin/sh '" + File(linuxEnv.prefix, "bin/jadx-mcp").absolutePath.replace("'", "'\\''") + "'",
                ).apply {
                    directory(cwd)
                    redirectError(ProcessBuilder.Redirect.appendTo(log))
                }.start()
            },
            handshakeTimeoutMs = 60_000,
        )
        try {
            conn.connect(cwd)
            connection = conn
            root = cwd
            return conn
        } catch (e: Exception) {
            conn.close()
            throw e
        }
    }

    /**
     * Start, initialize, and stop. Caller must hold the pause lock
     * (install runs inside [paused]); throws when the server cannot start.
     */
    suspend fun probeLocked(cwd: File) {
        idleJob?.cancel()
        try {
            connect(cwd)
        } finally {
            close()
        }
    }

    suspend fun tools(workspace: WorkspaceFs, available: () -> Boolean): List<Tool> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val cwd = workspace.shellRoot ?: return@withLock emptyList()
                if (!available()) return@withLock emptyList()
                try {
                    connect(cwd).tools.map { info ->
                        val upstream = info.name
                        object : Tool {
                            override val name = "jadx_" + upstream.replace(Regex("[^A-Za-z0-9_]"), "_")
                            override val description = "APK analysis JADX: " + info.description
                            override val parametersSchema = normalizeMcpSchema(info.inputSchema)
                            override val isReadOnly = false
                            override fun isAvailable(ctx: ToolContext) =
                                ctx.workspace.shellRoot == cwd && available()

                            override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
                                withContext(Dispatchers.IO) {
                                    mutex.withLock {
                                        if (!isAvailable(ctx)) throw ToolFailure("APK Analysis is not enabled for this workspace.")
                                        if (upstream == "load_apk") {
                                            val path = (args["path"] as? JsonPrimitive)?.contentOrNull
                                                ?: (args["apk_path"] as? JsonPrimitive)?.contentOrNull
                                                ?: (args["file"] as? JsonPrimitive)?.contentOrNull
                                            if (path == null || !JadxProvision.allowedLoadPath(path, cwd, linuxEnv.prefix)) {
                                                throw ToolFailure("load_apk path must be an existing file in this workspace, Download, or app storage.")
                                            }
                                        }
                                        idleJob?.cancel()
                                        try {
                                            val (text, error) = connect(cwd).callTool(upstream, args, 300_000)
                                            ToolResult(!error, JadxProvision.capOutput(text))
                                        } catch (e: Exception) {
                                            close()
                                            throw e
                                        } finally {
                                            retireWhenIdle()
                                        }
                                    }
                                }
                        }
                    }
                } finally {
                    retireWhenIdle()
                }
            }
        }
}
