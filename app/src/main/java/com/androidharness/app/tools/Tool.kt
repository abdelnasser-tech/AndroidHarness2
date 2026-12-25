package com.androidharness.app.tools

import com.androidharness.app.workspace.WorkspaceFs
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

data class ToolContext(
    val workspace: WorkspaceFs,
    /**
     * Full access mode: tool-internal sandbox layers (shell denylist re-check,
     * cwd containment) are off. The engine has already gated this; tools only
     * honor it, they never enable it themselves.
     */
    val sandboxOff: Boolean = false,
    val sessionId: String? = null,
    /** Scoped to this call by the engine; never shared across chats or concurrent installs. */
    val onPackageProgress: suspend (com.androidharness.app.data.env.PackageInstallStatus) -> Unit = {},
    /** Diagnostics only progress; label must not contain tool output contents. */
    val onToolProgress: (com.androidharness.app.agent.ToolProgressInfo) -> Unit = {},
    val imageInputAllowed: Boolean = true,
    val configuration: com.androidharness.app.config.HarnessConfig? = null,
    val skills: com.androidharness.app.skills.SkillStore? = null,
)

enum class ToolRetryability { NEVER, AFTER_CHANGE, TRANSIENT, UNKNOWN }

/** Canonical structured-error codes. Producers may still pass a custom
 * snake_case code; these are the shared ones classification keys off, so
 * spelling drift between producers cannot split one failure class. */
object ToolErrorCodes {
    const val TOOL_ERROR = "tool_error"
    const val LOOP_BREAKER = "loop_breaker"
    const val NOT_FOUND = "not_found"
    const val NOT_A_FILE = "not_a_file"
    const val NOT_A_DIRECTORY = "not_a_directory"
    const val MISSING_ARGUMENT = "missing_argument"
    const val INVALID_ARGUMENTS = "invalid_arguments"
    const val UNKNOWN_TOOL = "unknown_tool"
    const val PERMISSION_DENIED = "permission_denied"
    const val PROTECTED_PATH = "protected_path"
    const val USER_DENIED = "user_denied"
    const val TIMEOUT = "timeout"
    const val DNS = "dns"
    const val CONNECT = "connect"
    const val SSL = "ssl"
    const val IO = "io"
    const val SHELL_EXIT = "shell_exit"
}

/** One failure class, however the producer spelled it: case, spaces and
 * punctuation fold to snake_case, and a blank code is the generic class
 * rather than an unclassifiable failure that escapes anti-thrash. */
internal fun normalizedToolErrorCode(code: String?): String =
    code?.trim()?.lowercase()
        ?.replace(Regex("[^a-z0-9]+"), "_")
        ?.trim('_')
        ?.takeIf { it.isNotEmpty() }
        ?: ToolErrorCodes.TOOL_ERROR

/** Internal structured error. Never serialized to the wire or history:
 * classification and anti-thrash read this instead of matching English
 * prefixes that other layers may prepend text in front of. [code] is
 * read through [normalizedToolErrorCode]; [retryable] NEVER blocks an
 * identical repeat after one execution, every other value after two,
 * and a failure class allows at most two retries across varied calls
 * before the class breaker stops it (see DeterministicToolFailureLoop).
 * [nextAction] is the concrete recovery step, [targetPath] the path the
 * failure named when it named one. */
data class ToolError(
    val code: String,
    val retryable: ToolRetryability = ToolRetryability.UNKNOWN,
    val nextAction: String? = null,
    val targetPath: String? = null,
) {
    /** This error with code/nextAction/targetPath in canonical form. */
    fun normalized(): ToolError = copy(
        code = normalizedToolErrorCode(code),
        nextAction = nextAction?.trim()?.takeIf { it.isNotEmpty() },
        targetPath = targetPath?.trim()?.takeIf { it.isNotEmpty() },
    )
}

data class ToolResult(
    val ok: Boolean,
    val output: String,
    /**
     * Optional image rendered inline in the chat transcript and resolved into
     * [ChatMessage.imageData] for vision-capable models.
     */
    val image: com.androidharness.app.core.ImageRef? = null,
    val artifact: com.androidharness.app.artifacts.ChatArtifact? = null,
    val execution: List<com.androidharness.app.data.env.ExecutionReceipt> = emptyList(),
    val research: com.androidharness.app.core.ResearchReceipt? = null,
    val settings: com.androidharness.app.core.SettingsReceipt? = null,
    val chatHistory: com.androidharness.app.core.ChatHistoryReceipt? = null,
    val storageAccess: com.androidharness.app.core.StorageAccessReceipt? = null,
    val error: ToolError? = null,
)

class ToolFailure(
    message: String,
    val code: String? = null,
    val retryable: ToolRetryability = ToolRetryability.UNKNOWN,
    val nextAction: String? = null,
    val targetPath: String? = null,
) : Exception(message)

interface Tool {
    val name: String
    val description: String
    val parametersSchema: JsonObject
    val isReadOnly: Boolean

    /**
     * Whether this specific call is read-only. Tools whose effect depends on
     * their arguments (http_request above all: a GET and an authenticated
     * DELETE are not the same risk) override this; approval and Plan mode
     * consult it instead of the tool-level flag.
     */
    fun isReadOnlyCall(args: JsonObject): Boolean = isReadOnly

    /**
     * Approval-grant key for this specific call, or null for the default
     * (tool name for read-only tools; backend+cwd+command for shell;
     * exact-arguments hash for mutating file/browser/MCP tools — see
     * ExactArgumentGrants). Network tools return an exact-call `once:` key
     * so remembering one request never pre-approves another.
     */
    fun grantKeyFor(args: JsonObject): String? = null

    fun isAvailable(ctx: ToolContext): Boolean = true

    suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult
}

class ToolRegistry(private val tools: List<Tool>) {
    private val byName = tools.associateBy { it.name }

    fun get(name: String): Tool? = byName[name]

    /** Exact names this registry can run; alias resolution is bounded by it. */
    fun names(): Set<String> = byName.keys
    fun filter(predicate: (Tool) -> Boolean): ToolRegistry = ToolRegistry(byName.values.filter(predicate))

    fun restrictedTo(names: Set<String>?): ToolRegistry =
        if (names == null) this else ToolRegistry(tools.filter { it.name in names })

    /** Run-scoped extras (MCP tools) merge on top of the static set. */
    fun withExtra(extra: List<Tool>): ToolRegistry =
        if (extra.isEmpty()) this else ToolRegistry(tools + extra)

    fun without(names: Set<String>): ToolRegistry =
        if (names.isEmpty()) this else ToolRegistry(tools.filterNot { it.name in names })

    fun schemas(readOnlyOnly: Boolean = false, context: ToolContext? = null) = byName.values
        .filter { (!readOnlyOnly || it.isReadOnly) && (context == null || WorkspaceToolRouting.available(it, context)) }
        .sortedBy { it.name }
        .map {
            com.androidharness.app.llm.ToolSchema(it.name, it.description, WorkspaceToolRouting.schema(it, context?.workspace))
        }

    companion object {
        fun default(
            httpClient: okhttp3.OkHttpClient,
            todoStore: com.androidharness.app.agent.TodoStore,
            bgStore: com.androidharness.app.data.BgProcessStore,
            linuxEnv: com.androidharness.app.data.env.LinuxEnvironmentManager,
            shizuku: com.androidharness.app.data.env.ShizukuManager,
            shellRouter: com.androidharness.app.data.env.ShellTierRouter,
            skills: com.androidharness.app.skills.SkillStore,
            codeGraph: com.androidharness.app.data.env.CodeGraphManager,
            imageStore: com.androidharness.app.data.ImageStore? = null,
            browserController: com.androidharness.app.browser.BrowserController? = null,
            searchApi: () -> com.androidharness.app.tools.SearchApiConfig? = { null },
            artifactLoader: ArtifactLoader? = null,
            toolOutputLoader: ToolOutputLoader? = null,
            fileHistory: com.androidharness.app.data.WorkspaceFileHistory? = null,
            memory: com.androidharness.app.data.MemoryRepository? = null,
            searchApiRefresh: suspend () -> SearchApiConfig? = { searchApi() },
            searchSetup: () -> SearchSetup = { SearchSetup.single(searchApi()) },
            searchSetupRefresh: suspend () -> SearchSetup = { SearchSetup.single(searchApiRefresh()) },
            dhizuku: com.androidharness.app.data.env.DhizukuManager? = null,
            deviceAccess: com.androidharness.app.data.env.DeviceAccessManager? = null,
            pullRequests: (() -> com.androidharness.app.github.PullRequestPublisher?)? = null,
            sessionMessages: suspend (String) -> List<com.androidharness.app.core.ChatMessage> = { emptyList() },
            appSettings: com.androidharness.app.data.SettingsRepository? = null,
            automations: AutomationToolHost? = null,
            plugins: com.androidharness.app.plugins.PluginManager? = null,
            capabilityReport: suspend (String?, com.androidharness.app.workspace.WorkspaceFs?) -> String = { _, _ -> "" },
            appContext: android.content.Context? = null,
        ): ToolRegistry {
            val baseTools = mutableListOf<Tool>(
                ListDirTool(),
                ReadFileTool(),
                FileInfoTool(),
                WriteFileTool(),
                EditFileTool(),
                MultiEditTool(),
                ApplyPatchTool(),
                SearchFilesTool(),
                GrepTool(),
                ShellTool(linuxEnv, shellRouter),
                ShellBackgroundTool(bgStore, linuxEnv, shellRouter),
                EnvStatusTool(shizuku, linuxEnv, shellRouter, capabilityReport),
                DoctorTool(linuxEnv, shizuku, shellRouter, httpClient),
                ReadLogcatTool(shizuku, router = shellRouter),
                // PackageManager intent/MIME handler query; replaces dumpsys scraping.
                *(if (appContext != null) arrayOf(IntentHandlersTool(appContext)) else emptyArray()),
                PkgInstallTool(linuxEnv),
                AndroidSdkInstallTool(linuxEnv),
                PkgSearchTool(linuxEnv),
                PkgListTool(linuxEnv),
                BgListTool(bgStore),
                BgKillTool(bgStore),
                GitStatusTool(shellRouter, linuxEnv),
                GitDiffTool(shellRouter, linuxEnv),
                GitLogTool(shellRouter, linuxEnv),
                GitShowTool(shellRouter, linuxEnv),
                GitCommitTool(shellRouter, linuxEnv),
                GitBranchTool(shellRouter, linuxEnv),
                GitBranchManageTool(shellRouter, linuxEnv),
                GitCheckoutTool(shellRouter, linuxEnv),
                GitPushTool(shellRouter, linuxEnv),
                GitPullTool(shellRouter, linuxEnv),
                CreateDirTool(),
                DeleteFileTool(),
                MoveFileTool(),
                WebFetchTool(httpClient, searchApi = searchApi, refreshApi = searchApiRefresh,
                    renderedReader = browserController?.let { browser -> { budget -> BrowserReadTool(browser, budget) } },
                    // Non-rotating setup snapshot: keyless extract follows the keyless toggle.
                    keylessExtractEnabled = { searchSetup().keyless }),
                WebFetchTool(httpClient, searchApi = searchApi, refreshApi = searchApiRefresh).let { pages ->
                    WebSearchTool(httpClient, searchApi, refreshApi = searchApiRefresh,
                        pageReader = SearchPageReader(pages::readText), setup = searchSetup, refreshSetup = searchSetupRefresh)
                },
                HttpRequestTool(httpClient, githubToken = { linuxEnv.githubToken() }),
                AskUserTool(),
                StorageAccessTool { shellRouter.isAllFilesAccess() },
                VisualGuideTool(),
                TaskTool(),
                MemoryWriteTool(),
                MemoryReadTool(),
                MemorySearchTool(),
                TodoWriteTool(todoStore),
                SkillViewTool(skills),
                SkillsListTool(skills),
                SkillManageTool(skills),
                CodeGraphExploreTool(codeGraph),
                CodeGraphNodeTool(codeGraph),
                CodeGraphImpactTool(codeGraph),
                CodeGraphAffectedTool(codeGraph),
                CodeGraphSyncTool(codeGraph),
            )
            if (appSettings != null) {
                val read: suspend () -> com.androidharness.app.data.AppSettings = { appSettings.settings.first() }
                val skillNames: suspend () -> List<String> = { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { skills.list().map { it.name } } }
                baseTools += AppSettingsFindTool(skillNames, read)
                baseTools += AppSettingsChangeTool(appSettings, skillNames, read)
                if (plugins != null) baseTools += AppPluginsTool(plugins, read)
            }
            if (automations != null) {
                baseTools += AutomationCreateTool(automations)
                baseTools += AutomationListTool(automations)
                baseTools += AutomationManageTool(automations)
            }
            if (dhizuku != null && deviceAccess != null) baseTools += DeviceOwnerShellTool(dhizuku, deviceAccess)
            if (deviceAccess != null) baseTools += CopyProtectedFileTool(shellRouter)
            if (pullRequests != null) baseTools += GitHubCreatePullRequestTool(pullRequests, sessionMessages)
            if (artifactLoader != null) {
                baseTools.add(CreateArtifactTool(artifactLoader))
                baseTools.add(ReadArtifactTool(artifactLoader))
            }
            if (toolOutputLoader != null) baseTools.add(ReadToolOutputTool(toolOutputLoader))
            if (fileHistory != null) {
                baseTools.add(FileHistoryTool(fileHistory))
                baseTools.add(FileRestoreTool(fileHistory))
            }
            if (memory != null) {
                baseTools.add(RememberTool(memory))
                baseTools.add(RecallTool(memory))
            }
            if (imageStore != null) {
                baseTools.add(ReadImageTool(imageStore))
            }
            if (browserController != null) {
                baseTools.addAll(
                    listOf(
                        BrowserNavigateTool(browserController),
                        BrowserClickTool(browserController),
                        BrowserTypeTool(browserController),
                        BrowserScrollTool(browserController),
                        BrowserEvalTool(browserController),
                        BrowserGetDomTool(browserController),
                        BrowserGetLogsTool(browserController),
                        BrowserScreenshotTool(browserController),
                        BrowserWaitForTool(browserController),
                        BrowserBackTool(browserController),
                        BrowserForwardTool(browserController),
                        BrowserRefreshTool(browserController),
                        BrowserGetUrlTool(browserController),
                        BrowserOpenExternalTool(browserController),
                    )
                )
            }
            return ToolRegistry(baseTools)
        }
    }
}

object Schema {
    fun string(description: String): JsonObject = buildJsonObject {
        put("type", "string")
        put("description", description)
    }

    fun integer(description: String): JsonObject = buildJsonObject {
        put("type", "integer")
        put("description", description)
    }

    fun boolean(description: String): JsonObject = buildJsonObject {
        put("type", "boolean")
        put("description", description)
    }

    fun array(items: JsonObject, description: String): JsonObject = buildJsonObject {
        put("type", "array")
        put("description", description)
        put("items", items)
    }

    fun obj(
        properties: Map<String, JsonObject>,
        required: List<String> = emptyList(),
    ): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            properties.forEach { (k, v) -> put(k, v) }
        }
        if (required.isNotEmpty()) {
            putJsonArray("required") { required.forEach { add(it) } }
        }
    }
}
