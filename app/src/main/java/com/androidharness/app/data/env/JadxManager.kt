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
import java.util.zip.ZipFile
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** One upstream jadx-headless-mcp release Harness may install. */
internal data class JadxRelease(
    val version: String,
    val asset: String,
    val url: String,
    /** Expected SHA-256, when GitHub publishes an asset digest (or the pin). */
    val sha256: String? = null,
)

internal object JadxProvision {
    /** Pinned fallback: used when the latest-release lookup fails. */
    const val VERSION = "0.9.0"
    const val ASSET = "jadx-headless-mcp-0.9.0-all.jar"
    const val SHA256 = "690e9e822dc28f004b12d15cc621a2876b81afc60f16c7a3d27350aeea6d6f00"
    const val URL = "https://github.com/1013503897/jadx-headless-mcp/releases/download/v0.9.0/$ASSET"
    const val REPO = "1013503897/jadx-headless-mcp"
    const val LATEST_API_URL = "https://api.github.com/repos/$REPO/releases/latest"
    const val MAX_BYTES = 90L * 1024 * 1024
    const val MARKER = ".harness-jadx-version"
    const val MAX_OUTPUT_CHARS = 120_000

    private val VERSION_PATTERN = Regex("""\d+\.\d+\.\d+(?:[-+][A-Za-z0-9._-]+)?""")
    private val SHA256_PATTERN = Regex("""[0-9a-fA-F]{64}""")

    fun assetFor(version: String): String = "jadx-headless-mcp-$version-all.jar"

    fun urlFor(version: String): String =
        "https://github.com/$REPO/releases/download/v$version/${assetFor(version)}"

    /** The pinned release, with its in-code checksum. */
    fun pinnedRelease(): JadxRelease = JadxRelease(VERSION, ASSET, URL, SHA256)

    /** True when [candidate] is a later release than [installed]. */
    fun isNewer(candidate: String, installed: String): Boolean {
        fun parts(v: String) = v.substringBefore('-').substringBefore('+')
            .split('.').map { it.trim().toIntOrNull() ?: 0 }
        val a = parts(candidate)
        val b = parts(installed)
        for (i in 0 until maxOf(a.size, b.size)) {
            val diff = (a.getOrNull(i) ?: 0) - (b.getOrNull(i) ?: 0)
            if (diff != 0) return diff > 0
        }
        return false
    }

    /**
     * Parse GitHub's `releases/latest` payload into the one release Harness
     * may auto-install, or null when anything is off. The tag must be a bare
     * version, the asset must be exactly the versioned `-all.jar` for that
     * tag, and its download URL must be the canonical URL for this repo —
     * a renamed repo, a lookalike asset, or a redirected URL never installs.
     * The asset `digest` (`sha256:<hex>`), when GitHub publishes one, is
     * carried through so the download is verified against it.
     */
    fun parseLatestRelease(json: String): JadxRelease? {
        val root = runCatching { Json.parseToJsonElement(json).jsonObject }.getOrNull() ?: return null
        val tag = (root["tag_name"] as? JsonPrimitive)?.contentOrNull?.trim() ?: return null
        val version = tag.removePrefix("v")
        if (!VERSION_PATTERN.matches(version)) return null
        val assetName = assetFor(version)
        val assets = runCatching { root["assets"]?.jsonArray }.getOrNull() ?: return null
        val asset = assets.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
            .firstOrNull { (it["name"] as? JsonPrimitive)?.contentOrNull == assetName }
            ?: return null
        val url = (asset["browser_download_url"] as? JsonPrimitive)?.contentOrNull ?: return null
        if (url != urlFor(version)) return null
        val size = (asset["size"] as? JsonPrimitive)?.longOrNull
        if (size != null && (size <= 0 || size > MAX_BYTES)) return null
        val digest = (asset["digest"] as? JsonPrimitive)?.contentOrNull?.trim()
        val sha256 = when {
            digest.isNullOrEmpty() -> null
            digest.startsWith("sha256:") ->
                digest.removePrefix("sha256:").takeIf { SHA256_PATTERN.matches(it) }?.lowercase()
                    ?: return null
            else -> return null
        }
        // The pinned release keeps its in-code checksum even if the API
        // payload omits the digest.
        return JadxRelease(version, assetName, url, sha256 ?: SHA256.takeIf { version == VERSION })
    }

    /** Marker file body: version on line one, recorded checksum after it. */
    fun markerText(version: String, sha256: String?): String =
        if (sha256.isNullOrBlank()) version else "$version\nsha256=$sha256"

    fun versionFromMarker(text: String?): String? =
        text?.lineSequence()?.firstOrNull()?.trim()
            ?.takeIf { VERSION_PATTERN.matches(it) }

    fun sha256FromMarker(text: String?): String? =
        text?.lineSequence()?.map { it.trim() }
            ?.firstOrNull { it.startsWith("sha256=") }
            ?.removePrefix("sha256=")?.takeIf { SHA256_PATTERN.matches(it) }?.lowercase()

    fun launcher(jarFileName: String = ASSET): String {
        require(jarFileName.matches(Regex("""jadx-headless-mcp-[A-Za-z0-9._+-]+-all\.jar"""))) {
            "Unexpected JADX jar name: $jarFileName"
        }
        return """
        |#!/system/bin/sh
        |case "${'$'}0" in
        |  */*) DIR="${'$'}{0%/*}" ;;
        |  *) DIR="." ;;
        |esac
        |PREFIX="${'$'}(cd "${'$'}DIR/.." && pwd)"
        |JAR="${'$'}PREFIX/jadx/$jarFileName"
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
    }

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
    /** Newest upstream release, once a check has run. */
    val latest: String? = null,
    /** SHA-256 recorded for the installed jar, when known. */
    val sha256: String? = null,
    val running: Boolean = false,
    val busy: Boolean = false,
    val action: String? = null,
    val message: String? = null,
    val failed: Boolean = false,
) {
    val updateAvailable: Boolean
        get() = version != null && latest != null && JadxProvision.isNewer(latest, version)
}

/** Optional app-owned JADX MCP. Off by default, absent from user MCP config. */
class JadxManager(private val linuxEnv: LinuxEnvironmentManager) {
    private val mcp = JadxMcp(linuxEnv)
    private val marker get() = File(linuxEnv.prefix, JadxProvision.MARKER)
    private val root get() = File(linuxEnv.prefix, "jadx")
    private val launcher get() = File(linuxEnv.prefix, "bin/jadx-mcp")
    /** Release named by the most recent successful latest-check, if any. */
    @Volatile private var latestRelease: JadxRelease? = null
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.MINUTES)
        .callTimeout(20, TimeUnit.MINUTES)
        .build()
    private val _state = MutableStateFlow(
        JadxState(version = installedVersion(), sha256 = installedSha256()))
    val state: StateFlow<JadxState> = _state

    private fun markerText(): String? =
        runCatching { marker.readText() }.getOrNull()

    /**
     * Installed version from the marker, provided the jar it names and the
     * launcher are actually on disk. Any version at or past the pin counts;
     * auto-update may legitimately have moved past it.
     */
    private fun installedVersion(): String? {
        val version = JadxProvision.versionFromMarker(markerText()) ?: return null
        return version.takeIf {
            File(root, JadxProvision.assetFor(it)).isFile && launcher.isFile
        }
    }

    private fun installedSha256(): String? =
        JadxProvision.sha256FromMarker(markerText())
            ?: JadxProvision.SHA256.takeIf { installedVersion() == JadxProvision.VERSION }

    fun isInstalled(): Boolean =
        installedVersion()?.let { !JadxProvision.isNewer(JadxProvision.VERSION, it) } == true
    fun isAvailable(workspace: WorkspaceFs): Boolean =
        linuxEnv.isReady && workspace.shellRoot != null && isInstalled() &&
            AndroidBuildToolchain.javaHome(linuxEnv.prefix) != null

    suspend fun agentTools(workspace: WorkspaceFs, enabled: () -> Boolean): List<Tool> =
        if (!enabled() || !isAvailable(workspace)) emptyList()
        else mcp.tools(workspace) { enabled() && isAvailable(workspace) }

    suspend fun refresh(): JadxState {
        val next = _state.value.copy(
            version = installedVersion(), sha256 = installedSha256(),
            running = mcp.isRunning())
        _state.value = next
        return next
    }

    /** Newest upstream release, or null when the lookup fails or is rejected. */
    private fun fetchLatestRelease(): JadxRelease? = runCatching {
        client.newCall(
            Request.Builder().url(JadxProvision.LATEST_API_URL)
                .header("Accept", "application/vnd.github+json")
                .build()
        ).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val body = response.body?.string() ?: return@use null
            JadxProvision.parseLatestRelease(body)
        }
    }.getOrNull()

    /**
     * Ask upstream what the newest release is, without installing it.
     * Keeps the settings badge honest and primes [latestRelease] so a
     * following install does not look it up twice.
     */
    suspend fun checkForUpdates(): JadxState {
        if (_state.value.busy) return _state.value
        val installed = installedVersion() ?: return refresh()
        _state.value = _state.value.copy(
            busy = true, action = "Checking for updates", message = null, failed = false)
        val release = withContext(Dispatchers.IO) { fetchLatestRelease() }
        if (release != null) latestRelease = release
        val next = _state.value.copy(
            version = installed, sha256 = installedSha256(),
            latest = release?.version ?: _state.value.latest,
            busy = false, action = null, running = mcp.isRunning(),
            message = when {
                release == null -> "Could not check for JADX updates."
                JadxProvision.isNewer(release.version, installed) ->
                    "JADX MCP ${release.version} is available."
                else -> "JADX MCP $installed is the latest version."
            },
            failed = release == null,
        )
        _state.value = next
        return next
    }

    suspend fun shutdown() = mcp.shutdown()

    /**
     * Install or update to the newest upstream release. When the
     * latest-release lookup fails (offline, rate-limited, unexpected
     * payload) this falls back to the pinned release with its in-code
     * checksum, so a manual install never depends on the API being up.
     * With [useLatestRelease] off it installs exactly the pin; that is the
     * converge path for users who turned auto-update off. Either way the
     * new server must answer an MCP initialize probe before the install
     * counts; on failure the previous jar, launcher, and marker are
     * restored, so a broken upstream release never replaces a working one.
     */
    suspend fun installOrUpdate(useLatestRelease: Boolean = true): JadxState =
        busy("Installing APK Analysis") {
            val release = if (!useLatestRelease) JadxProvision.pinnedRelease()
                else withContext(Dispatchers.IO) {
                    // Reuse a just-completed check; otherwise look it up now.
                    latestRelease?.takeIf { !JadxProvision.isNewer(JadxProvision.VERSION, it.version) }
                        ?: fetchLatestRelease()?.also { latestRelease = it }
                }?.takeIf { !JadxProvision.isNewer(JadxProvision.VERSION, it.version) }
                    ?: JadxProvision.pinnedRelease()
            installRelease(release)
        }

    /**
     * Auto-update entry point: only ever moves an existing install to a
     * newer upstream release. Returns false when there is nothing to do
     * (not installed, already latest, or the lookup failed) so the caller
     * can tell a quiet no-op from an attempted update.
     */
    suspend fun autoUpdateIfAvailable(): Boolean {
        val installed = installedVersion() ?: return false
        if (_state.value.busy) return false
        val checked = checkForUpdates()
        val release = latestRelease ?: return false
        if (!checked.updateAvailable || !JadxProvision.isNewer(release.version, installed)) return false
        installOrUpdate()
        return true
    }

    private suspend fun installRelease(release: JadxRelease): String {
        val prep = linuxEnv.install(listOf("bash", "openjdk-21"), requester = "APK Analysis settings")
        if (prep.isFailure) throw IllegalStateException("Linux environment could not be prepared: ${prep.exceptionOrNull()?.message}")
        if (AndroidBuildToolchain.javaHome(linuxEnv.prefix) == null) {
            throw IllegalStateException("OpenJDK 21 is missing after install.")
        }
        val previousVersion = installedVersion()
        val previousMarker = markerText()
        withContext(Dispatchers.IO) {
            val work = File(linuxEnv.appPrivateScratch, "jadx").apply { mkdirs() }
            val part = File(work, release.asset + ".part")
            try {
                val actualSha256 = downloadVerified(release, part)
                root.mkdirs()
                val target = File(root, release.asset)
                val staged = File(root, release.asset + ".new")
                val backup = File(root, release.asset + ".bak")
                part.copyTo(staged, overwrite = true)
                // Swap atomically-ish: keep the previous jar until the new
                // one, its launcher, and the marker are all in place, so a
                // failure mid-activation restores the working install.
                backup.delete()
                val hadTarget = target.isFile
                if (hadTarget) check(target.renameTo(backup)) { "Could not stage the JADX update." }
                try {
                    check(staged.renameTo(target)) { "Could not activate the JADX jar." }
                    launcher.parentFile?.mkdirs()
                    launcher.writeText(JadxProvision.launcher(release.asset))
                    Os.chmod(launcher.absolutePath, 0x1ED)
                    marker.writeText(JadxProvision.markerText(release.version, actualSha256))
                } catch (e: Exception) {
                    target.delete()
                    if (hadTarget) backup.renameTo(target)
                    throw e
                }
                // The backup and any previous version's jar stay until the
                // start probe below passes; they are the rollback.
            } finally {
                part.delete()
            }
        }
        // Compatibility gate: the new server must answer MCP initialize
        // before this counts as installed. The caller (busy) holds the
        // pause lock, so no live server is disturbed.
        try {
            mcp.probeLocked(root.apply { mkdirs() })
        } catch (e: Exception) {
            withContext(Dispatchers.IO) {
                runCatching {
                    val target = File(root, release.asset)
                    val backup = File(root, release.asset + ".bak")
                    target.delete()
                    if (backup.isFile) backup.renameTo(target)
                    if (previousVersion != null) {
                        launcher.writeText(
                            JadxProvision.launcher(JadxProvision.assetFor(previousVersion)))
                        Os.chmod(launcher.absolutePath, 0x1ED)
                        marker.writeText(previousMarker ?: previousVersion)
                    } else {
                        launcher.delete()
                        marker.delete()
                    }
                }
            }
            if (e is kotlinx.coroutines.CancellationException) throw e
            throw IllegalStateException(
                "JADX ${release.version} failed to start (${e.message}); " +
                    (previousVersion?.let { "$it kept." } ?: "nothing installed."))
        }
        withContext(Dispatchers.IO) {
            File(root, release.asset + ".bak").delete()
            // Drop jars from other versions; the launcher names exactly
            // one, and stale copies only invite confusion about what runs.
            root.listFiles()?.forEach { file ->
                if (file.isFile && file.name.startsWith("jadx-headless-mcp-") &&
                    file.name.endsWith("-all.jar") && file.name != release.asset) file.delete()
            }
        }
        linuxEnv.ensureShims(force = true)
        linuxEnv.invalidateExternalToolDeploy()
        return "APK Analysis ${release.version} installed."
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
            JadxState(
                version = installedVersion(),
                latest = latestRelease?.version ?: _state.value.latest,
                sha256 = installedSha256(),
                running = mcp.isRunning(), message = message,
            ).also { _state.value = it }
        } catch (e: kotlinx.coroutines.CancellationException) {
            _state.value = _state.value.copy(busy = false, action = null)
            throw e
        } catch (e: Exception) {
            JadxState(
                version = installedVersion(), latest = _state.value.latest,
                sha256 = installedSha256(), running = mcp.isRunning(),
                message = e.message ?: "APK Analysis failed.", failed = true,
            )
                .also { _state.value = it }
        }
    }

    /**
     * Download [release] to [dest], returning its SHA-256. When an expected
     * checksum is known (GitHub asset digest or the pin) a mismatch refuses
     * the download. Without one, the jar must at least be a readable zip
     * whose manifest declares a Main-Class, and the computed checksum is
     * recorded in the marker so what runs is always identifiable.
     */
    private fun downloadVerified(release: JadxRelease, dest: File): String {
        dest.parentFile?.mkdirs()
        client.newCall(Request.Builder().url(release.url).build()).execute().use { response ->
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
            val expected = release.sha256
            if (expected != null && !actual.equals(expected, ignoreCase = true)) {
                dest.delete()
                throw IllegalStateException("JADX MCP checksum mismatch. Download refused.")
            }
            if (!isRunnableJar(dest)) {
                dest.delete()
                throw IllegalStateException("JADX MCP download is not a runnable jar. Download refused.")
            }
            return actual
        }
    }

    /** A zip with a manifest Main-Class; anything else never activates. */
    private fun isRunnableJar(file: File): Boolean = runCatching {
        ZipFile(file).use { zip ->
            val manifest = zip.getEntry("META-INF/MANIFEST.MF") ?: return@use false
            val text = zip.getInputStream(manifest).bufferedReader().use { it.readText() }
            // Unfold continuation lines before looking for the attribute.
            text.replace(Regex("\r?\n "), "")
                .lineSequence()
                .any { it.startsWith("Main-Class:") && it.removePrefix("Main-Class:").isNotBlank() }
        }
    }.getOrDefault(false)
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
