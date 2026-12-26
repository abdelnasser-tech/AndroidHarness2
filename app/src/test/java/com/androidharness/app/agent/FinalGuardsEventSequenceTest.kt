package com.androidharness.app.agent

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import com.androidharness.app.config.ConfigCommandHook
import com.androidharness.app.config.ConfigPlugin
import com.androidharness.app.config.HarnessConfig
import com.androidharness.app.config.PluginHooks
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import com.androidharness.app.data.AppSettings
import com.androidharness.app.data.CheckpointStore
import com.androidharness.app.data.ImageStore
import com.androidharness.app.data.db.HarnessDao
import com.androidharness.app.data.env.LinuxEnvironmentManager
import com.androidharness.app.data.env.ShizukuManager
import com.androidharness.app.llm.LlmProvider
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderType
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.llm.StreamEvent
import com.androidharness.app.llm.ToolSchema
import com.androidharness.app.skills.SkillStore
import com.androidharness.app.tools.AskUserTool
import com.androidharness.app.tools.TodoWriteTool
import com.androidharness.app.tools.ToolRegistry
import com.androidharness.app.workspace.FileFs
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end event-sequence pins for the two run() clusters that stay
 * in AgentEngine by design: `finalGuardsAndCommit` (bounded-choice
 * carding, latest-input and self-awareness reprompts, nudge dispatch,
 * commit) and the terminal decision after it (failure, steering,
 * Stop hook, todo closure, Finished). FinalGuardsOrderTest locks the
 * source order; these tests drive the real engine over a scripted
 * fake provider and lock the observable event sequence, the committed
 * bytes, and what the next request carries, so a future extraction
 * behind a round-state holder/result type must reproduce behavior,
 * not just marker order. Guard semantics are pinned, not changed.
 */
class FinalGuardsEventSequenceTest {

    /** Scripted provider: one event list per request, requests recorded. */
    private class ScriptedProvider(rounds: List<List<StreamEvent>>) : LlmProvider {
        private val queue = ArrayDeque(rounds)
        val requests = mutableListOf<List<ChatMessage>>()

        override fun streamChat(
            config: ProviderConfig,
            apiKey: String,
            systemPrompt: String,
            messages: List<ChatMessage>,
            tools: List<ToolSchema>,
            options: RequestOptions,
        ): Flow<StreamEvent> {
            requests += messages.toList()
            val events = if (queue.isEmpty()) {
                listOf(StreamEvent.TextDelta("Done."), StreamEvent.Done("stop"))
            } else {
                queue.removeFirst()
            }
            return flow { events.forEach { emit(it) } }
        }
    }

    private class FakePreferences : SharedPreferences {
        private val values = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = values.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? =
            values[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            @Suppress("UNCHECKED_CAST") (values[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            override fun putString(key: String, value: String?) = apply { values[key] = value }
            override fun putStringSet(key: String, valuesSet: MutableSet<String>?) =
                apply { values[key] = valuesSet }
            override fun putInt(key: String, value: Int) = apply { values[key] = value }
            override fun putLong(key: String, value: Long) = apply { values[key] = value }
            override fun putFloat(key: String, value: Float) = apply { values[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { values[key] = value }
            override fun remove(key: String) = apply { values.remove(key) }
            override fun clear() = apply { values.clear() }
            override fun commit(): Boolean = true
            override fun apply() = Unit
        }
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }

    /** Only the surface the managers touch at construction/run time. */
    private class FakeContext(private val root: File) : ContextWrapper(null) {
        private val prefs = FakePreferences()

        // The mockable android.jar returns null here, and ShizukuManager
        // dereferences applicationInfo.flags at construction (CI run
        // 51487680287: all 9 tests NPE'd there). flags = 0: not
        // debuggable, like a release build; dataDir/sourceDir point at
        // the temp root for the managers that read them off the info.
        private val appInfo = ApplicationInfo().apply {
            packageName = "com.androidharness.app2"
            dataDir = root.absolutePath
            sourceDir = File(root, "base.apk").absolutePath
            nativeLibraryDir = File(root, "lib").absolutePath
            flags = 0
            enabled = true
        }

        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getDataDir(): File = root
        override fun getExternalFilesDir(type: String?): File = File(root, "external").apply { mkdirs() }
        override fun getPackageName(): String = "com.androidharness.app2"
        override fun getApplicationInfo(): ApplicationInfo = appInfo
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
        override fun checkPermission(permission: String, pid: Int, uid: Int): Int =
            PackageManager.PERMISSION_DENIED

        // The stub jar's default int return is 0 == PERMISSION_GRANTED;
        // keep direct checks consistent with checkPermission above.
        override fun checkSelfPermission(permission: String): Int =
            PackageManager.PERMISSION_DENIED
    }

    private class Harness(
        val provider: ScriptedProvider,
        val engine: AgentEngine,
        val workspace: FileFs,
        val todoStore: TodoStore,
        val root: File,
    )

    private fun harness(
        rounds: List<List<StreamEvent>>,
        pluginHooks: PluginHooks? = null,
        context: FakeContext? = null,
        root: File = Files.createTempDirectory("event-seq").toFile(),
    ): Harness {
        val ctx = context ?: FakeContext(root)
        val provider = ScriptedProvider(rounds)
        val todoStore = TodoStore()
        val dao = Proxy.newProxyInstance(
            HarnessDao::class.java.classLoader, arrayOf(HarnessDao::class.java),
        ) { _, method, _ -> error("Unexpected DAO call: ${method.name}") } as HarnessDao
        val engine = AgentEngine(
            providerFactory = { provider },
            registry = ToolRegistry(listOf(AskUserTool(), TodoWriteTool(todoStore))),
            checkpointer = CheckpointStore(dao),
            imageStore = ImageStore(ctx),
            linuxEnv = LinuxEnvironmentManager(ctx),
            shizuku = ShizukuManager(ctx),
            skills = SkillStore(emptyMap(), File(root, "skills"), { null }, { emptySet() }),
            todoStore = todoStore,
            cavemanSettings = {
                AppSettings().copy(deferTools = false, worldBookEnabled = false)
            },
            pluginHooks = pluginHooks,
        )
        return Harness(provider, engine, FileFs(File(root, "workspace")), todoStore, root)
    }

    private fun textRound(text: String): List<StreamEvent> = listOf(
        StreamEvent.TextDelta(text),
        StreamEvent.Usage(inputTokens = 100, outputTokens = 10),
        StreamEvent.Done("stop"),
    )

    /** Runs one turn, answering any question card with [answer]. */
    private fun runTurn(
        harness: Harness,
        userText: String,
        answer: String = "Backup only",
        steering: SteeringInbox? = null,
        projectConfiguration: HarnessConfig? = null,
        pluginsApproved: Boolean = false,
    ): List<AgentEvent> = runBlocking {
        harness.todoStore.beginRun(SESSION)
        val events = mutableListOf<AgentEvent>()
        val job = async {
            harness.engine.run(
                sessionId = SESSION,
                turnId = TURN,
                config = ProviderConfig(
                    id = "fake", name = "Fake", type = ProviderType.OPENAI_COMPAT,
                    baseUrl = "https://example.invalid/v1", model = "fake-model",
                ),
                apiKey = "test-key",
                history = listOf(ChatMessage(role = Role.USER, text = userText, id = "u1")),
                permissionMode = { PermissionMode.FULL_AUTO },
                sessionAllowedTools = mutableSetOf(),
                workspace = harness.workspace,
                options = RequestOptions(),
                maxContextTokens = 200_000,
                mode = AgentMode.ACT,
                steering = steering,
                projectConfiguration = projectConfiguration,
                pluginsApproved = pluginsApproved,
            ).collect { event ->
                events += event
                if (event is AgentEvent.QuestionNeeded) {
                    event.request.response.complete(answer)
                }
            }
        }
        withTimeout(60_000) { job.await() }
        events
    }

    /** The sequence an extraction must reproduce; progress/usage noise excluded. */
    private fun significant(events: List<AgentEvent>): List<String> {
        val keep = setOf(
            "RequestStarted", "Text", "Thinking", "DraftDiscarded", "AssistantCommitted",
            "ToolStarted", "QuestionNeeded", "ToolMessageCommitted", "ToolFinished",
            "UserMessageInjected", "Notice", "Error", "Finished",
        )
        return events.filter { event ->
            // Stable harness-context sections also commit as
            // ToolMessageCommitted (role SYSTEM) before round one;
            // only real tool results (role TOOL) are sequence here.
            event !is AgentEvent.ToolMessageCommitted ||
                event.message.role == Role.TOOL
        }.map { it::class.simpleName.orEmpty() }.filter { it in keep }
    }

    private fun committed(events: List<AgentEvent>): List<ChatMessage> =
        events.filterIsInstance<AgentEvent.AssistantCommitted>().map { it.message }

    @Test
    fun plainFinalCommitsOnceAndFinishes() {
        val h = harness(listOf(textRound("The parser is fixed and verified.")))
        val events = runTurn(h, "Fix the parser")
        assertEquals(
            listOf("RequestStarted", "Text", "AssistantCommitted", "Finished"),
            significant(events),
        )
        assertEquals("The parser is fixed and verified.", committed(events).single().text)
        assertEquals(1, h.provider.requests.size)
    }

    @Test
    fun boundedChoiceCardsSyntheticAskUserAndContinues() {
        val choice = "Which scope should I build?\n" +
            "1. **Full fix (Recommended)** - Backup, questions, and cache, all verified.\n" +
            "2. **Backup only** - Just the daily backup repair.\n" +
            "3. **Questions only** - Rich ask_user cards.\n" +
            "4. **Cache only** - Restart mutation and keepalive.\n" +
            "Reply with a number, the option text, or your own answer."
        val h = harness(listOf(
            textRound(choice),
            textRound("Building the backup-only scope now."),
        ))
        val events = runTurn(h, "Pick a scope for the build")
        assertEquals(
            listOf(
                "RequestStarted", "Text", "DraftDiscarded", "AssistantCommitted",
                "ToolStarted", "QuestionNeeded", "ToolMessageCommitted", "ToolFinished",
                "RequestStarted", "Text", "AssistantCommitted", "Finished",
            ),
            significant(events),
        )
        val question = events.filterIsInstance<AgentEvent.QuestionNeeded>().single().request
        assertEquals(
            listOf(
                "Full fix — Backup, questions, and cache, all verified.",
                "Backup only — Just the daily backup repair.",
                "Questions only — Rich ask_user cards.",
                "Cache only — Restart mutation and keepalive.",
            ),
            question.options,
        )
        // The numbered draft is never committed; only the preamble rides
        // beside the synthetic call.
        val first = committed(events).first()
        assertTrue(first.toolCalls.single().name == "ask_user")
        assertTrue(first.toolCalls.single().id.startsWith("ask-user-"))
        assertTrue(!first.text.contains("Reply with a number"))
        // The answer returns as a continuation, not a fresh user event.
        val toolResult = events.filterIsInstance<AgentEvent.ToolMessageCommitted>()
            .single { it.message.role == Role.TOOL }.message
        assertTrue(toolResult.text.contains("The user answered: Backup only"))
        assertTrue(toolResult.text.contains("continuation of the current turn"))
        assertEquals(2, h.provider.requests.size)
    }

    @Test
    fun staleRecapIsSentBackByLatestInputGuard() {
        val h = harness(listOf(
            textRound("All set. Completed items were saved and already verified in this thread."),
            textRound("The login crash is in the token refresh path; fixing it now."),
        ))
        val events = runTurn(h, "Fix the login crash")
        assertEquals(
            listOf(
                "RequestStarted", "Text", "DraftDiscarded",
                "RequestStarted", "Text", "AssistantCommitted", "Finished",
            ),
            significant(events),
        )
        // The recap draft is discarded, never committed.
        assertEquals(1, committed(events).size)
        assertTrue(committed(events).single().text.contains("token refresh"))
        // The reprompt rides the next request's tail, naming the input.
        assertTrue(h.provider.requests[1].any {
            it.text.contains("only recapped completed work") &&
                it.text.contains("Fix the login crash")
        })
    }

    @Test
    fun unsupportedLimitIsSentBackBySelfAwarenessGuard() {
        val h = harness(listOf(
            textRound("Python is not installed on this device."),
            textRound("Checked the environment; Python runs from the Linux userspace."),
        ))
        val events = runTurn(h, "Check the environment")
        assertEquals(
            listOf(
                "RequestStarted", "Text", "DraftDiscarded",
                "RequestStarted", "Text", "AssistantCommitted", "Finished",
            ),
            significant(events),
        )
        assertEquals(1, committed(events).size)
        assertTrue(committed(events).single().text.contains("Linux userspace"))
    }

    @Test
    fun thinkingOnlyRoundGetsAnswerNudgeNotCommit() {
        val h = harness(listOf(
            listOf(
                StreamEvent.ThinkingDelta("Working through the options."),
                StreamEvent.Done("stop"),
            ),
            textRound("Here is the answer."),
        ))
        val events = runTurn(h, "Answer the question")
        assertEquals(
            listOf(
                "RequestStarted", "Thinking",
                "RequestStarted", "Text", "AssistantCommitted", "Finished",
            ),
            significant(events),
        )
        assertEquals("Here is the answer.", committed(events).single().text)
    }

    @Test
    fun hiddenReasoningOnlyGetsAnswerNudge() {
        val h = harness(listOf(
            listOf(StreamEvent.Usage(100, 10, reasoningTokens = 5), StreamEvent.Done("stop")),
            textRound("Here is the answer."),
        ))
        val events = runTurn(h, "Answer the question")
        assertEquals("Here is the answer.", committed(events).single().text)
        assertEquals(2, significant(events).count { it == "RequestStarted" })
    }

    @Test
    fun steeringAtTerminalKeepsTurnGoing() {
        val h = harness(listOf(
            textRound("First answer."),
            textRound("Second answer, using Room."),
        ))
        var taken = false
        val inbox = SteeringInbox {
            if (taken) emptyList() else {
                taken = true
                listOf(ChatMessage(
                    role = Role.USER, text = "Use Room instead",
                    id = Steering.messageId("p1"),
                ))
            }
        }
        val events = runTurn(h, "Pick a database", steering = inbox)
        assertEquals(
            listOf(
                "RequestStarted", "Text", "AssistantCommitted", "UserMessageInjected",
                "RequestStarted", "Text", "AssistantCommitted", "Finished",
            ),
            significant(events),
        )
        assertEquals(
            listOf("First answer.", "Second answer, using Room."),
            committed(events).map { it.text },
        )
        // The steering message reaches the second request marked mid-task.
        assertTrue(h.provider.requests[1].any { it.text.contains("Use Room instead") })
    }

    @Test
    fun stopHookBlockKeepsAgentWorkingOnce() {
        val root = Files.createTempDirectory("event-seq-hook").toFile()
        val context = FakeContext(root)
        val hooks = PluginHooks(context) { command -> ProcessBuilder("sh", "-c", command) }
        val plugin = ConfigPlugin(
            name = "stopper",
            script = "",
            hooks = setOf("stop"),
            commands = listOf(ConfigCommandHook(
                event = "stop",
                command = "cat >/dev/null; if [ -f stop-marker ]; then exit 0; fi; " +
                    "touch stop-marker; echo 'run the verification first' >&2; exit 2",
            )),
            root = File(root, "workspace").absolutePath,
        )
        val h = harness(
            listOf(
                textRound("All done."),
                textRound("Verified; now actually done."),
            ),
            pluginHooks = hooks,
            context = context,
            root = root,
        )
        val events = runTurn(
            h, "Do the work",
            projectConfiguration = HarnessConfig(plugins = listOf(plugin)),
            pluginsApproved = true,
        )
        assertEquals(
            listOf(
                "RequestStarted", "Text", "AssistantCommitted", "Notice",
                "RequestStarted", "Text", "AssistantCommitted", "Finished",
            ),
            significant(events),
        )
        val notice = events.filterIsInstance<AgentEvent.Notice>().single().text
        assertTrue(notice.contains("Continuing because of a plugin hook"))
        assertTrue(notice.contains("run the verification first"))
        // Stop-hook feedback rides the next request's tail.
        assertTrue(h.provider.requests[1].any {
            it.text.contains("Stop hook feedback") &&
                it.text.contains("run the verification first")
        })
    }

    @Test
    fun openTodosSendEmptyFinalBackForClosure() {
        val todoCall = ToolCallData(
            id = "call-todo",
            name = "todo_write",
            argumentsJson = """{"todos":"[{\"content\":\"Verify the fix\",\"status\":\"pending\"}]"}""",
        )
        val h = harness(listOf(
            listOf(
                StreamEvent.ToolCallReady(todoCall),
                StreamEvent.Done("tool_calls"),
            ),
            // Empty final with an open item: closure send-back, no commit.
            listOf(StreamEvent.Done("stop")),
            textRound("Verified the fix; the list can close."),
        ))
        val events = runTurn(h, "Fix and verify")
        assertEquals(
            listOf(
                "RequestStarted", "AssistantCommitted", "ToolStarted",
                "ToolMessageCommitted", "ToolFinished",
                "RequestStarted",
                "RequestStarted", "Text", "AssistantCommitted", "Finished",
            ),
            significant(events),
        )
        assertEquals(2, committed(events).size)
        assertEquals(3, h.provider.requests.size)
    }

    @Test
    fun terminalFailureErrorsWithoutCommitOrFinished() {
        val h = harness(listOf(listOf(
            StreamEvent.Failure("provider exploded", code = 400, retryable = false),
        )))
        val events = runTurn(h, "Do the work")
        assertEquals(
            listOf("RequestStarted", "Error"),
            significant(events),
        )
        assertTrue(committed(events).isEmpty())
        assertEquals(1, h.provider.requests.size)
    }

    private companion object {
        const val SESSION = "event-seq-session"
        const val TURN = "event-seq-turn"
    }
}
