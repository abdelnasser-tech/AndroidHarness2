package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.Role
import com.androidharness.app.core.ToolCallData
import com.androidharness.app.llm.CacheDiagnostics
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderType
import com.androidharness.app.llm.RequestOptions
import com.androidharness.app.llm.StreamEvent
import com.androidharness.app.workspace.FileFs
import com.androidharness.app.workspace.UnboundedFileFs
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test

/**
 * Pins the run() sub-clusters extracted verbatim into RunLoopHelpers:
 * steering intake, round-preparation decisions, stream-handler
 * sub-clusters (thinking intake, batch dispatch, progress tail, stall
 * diagnostic detail, usage branch, code/answer intake), image-relief count,
 * execution workspace, round blocked tools, stall windows, image-count
 * hard cap, and the pending cache-prefix call shape. The loop's
 * streaming/guard/fold order stays in AgentEngine; these helpers must
 * not drift, because steering appends to the cached history tail,
 * blocked-tool wording rides the ephemeral tail, and the
 * pending-prefix identity is the cache diagnostic record.
 */
class RunLoopHelpersTest {

    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/agent/$name").readText()

    @Test
    fun relieveImagesMathAndLaziness() {
        // Summaries on: estimate/ceiling never evaluated.
        assertEquals(0, RunLoopHelpers.relieveImages(true,
            estimate = { error("must not evaluate") },
            ceiling = { error("must not evaluate") }))
        // At or under the ceiling: nothing relieved.
        assertEquals(0, RunLoopHelpers.relieveImages(false, { 900 }, { 900 }))
        assertEquals(0, RunLoopHelpers.relieveImages(false, { 800 }, { 900 }))
        // Ceiling division by the per-image allowance (1,024).
        assertEquals(1, RunLoopHelpers.relieveImages(false, { 901 }, { 900 }))
        assertEquals(1, RunLoopHelpers.relieveImages(false, { 900 + 1_024 }, { 900 }))
        assertEquals(2, RunLoopHelpers.relieveImages(false, { 900 + 1_025 }, { 900 }))
        // Estimate evaluates before ceiling, as inline.
        val order = mutableListOf<String>()
        RunLoopHelpers.relieveImages(false,
            estimate = { order += "estimate"; 2_000 },
            ceiling = { order += "ceiling"; 900 })
        assertEquals(listOf("estimate", "ceiling"), order)
    }

    @Test
    fun execWorkspaceSelection() {
        val dir = File(System.getProperty("java.io.tmpdir"), "ah2-runloop-test")
        val workspace = FileFs(dir)
        // Sandbox on: identical instance.
        assertSame(workspace, RunLoopHelpers.execWorkspace(false, workspace))
        // Full access on a real-filesystem workspace: unbounded wrapper.
        val unbounded = RunLoopHelpers.execWorkspace(true, workspace)
        assertTrue(unbounded is UnboundedFileFs)
        assertEquals(dir, unbounded.shellRoot)
        assertFalse(unbounded.isSaf)
    }

    @Test
    fun roundBlockedToolsAdditions() {
        val base = mapOf("shell" to "blocked by settings")
        // No additions: base entries only.
        assertEquals(base, RunLoopHelpers.roundBlockedTools(base, false, true))
        // Loop guard blocks todo_write with the exact tail wording.
        val loop = RunLoopHelpers.roundBlockedTools(base, true, true)
        assertEquals(
            "Loop guard: todo_write is blocked this round. Do substantive work or answer instead of updating the task list.",
            loop["todo_write"])
        assertEquals("blocked by settings", loop["shell"])
        // Vision loss gates both image tools, schemas stay attached.
        val blind = RunLoopHelpers.roundBlockedTools(base, false, false)
        assertEquals("Image input is unavailable this turn; you cannot inspect images.",
            blind["view_chat_image"])
        assertEquals("Image input is unavailable this turn; you cannot zoom images.",
            blind["zoom_chat_image"])
        // Additions overwrite a same-name base entry (map-plus order).
        val overwritten = RunLoopHelpers.roundBlockedTools(
            mapOf("todo_write" to "old"), true, true)
        assertTrue(overwritten.getValue("todo_write").startsWith("Loop guard:"))
    }

    @Test
    fun stallWindowsSelection() {
        val config = ProviderConfig("test", "Fixture", ProviderType.OPENAI_COMPAT,
            "https://example.invalid/v1", "model")
        val options = RequestOptions()
        // Plain route: user window as-is.
        val plain = RunLoopHelpers.stallWindows(90, false, false, options, config)
        assertEquals(90_000L, plain.userStall)
        assertEquals(90_000L, plain.stallWindow)
        assertEquals(
            StreamRetrier.firstOutputWindow(90_000L, options, config),
            plain.firstOutputWindow)
        // Local chat: at least the 10-minute local window.
        val local = RunLoopHelpers.stallWindows(90, false, true, options, config)
        assertEquals(600_000L, local.stallWindow)
        // Managed fallback: local floor plus the outer-guard margin.
        val managed = RunLoopHelpers.stallWindows(90, true, false, options, config)
        assertEquals(610_000L, managed.stallWindow)
        // A user window above the floor wins on every route.
        val long = RunLoopHelpers.stallWindows(900, true, true, options, config)
        assertEquals(910_000L, long.stallWindow)
    }

    @Test
    fun imageCountHardMaxFormula() {
        assertEquals(49, RunLoopHelpers.imageCountHardMax(50, null))
        assertEquals(50, RunLoopHelpers.imageCountHardMax(80, 50))
        assertEquals(79, RunLoopHelpers.imageCountHardMax(80, 200))
        assertEquals(1, RunLoopHelpers.imageCountHardMax(1, null))
        assertEquals(1, RunLoopHelpers.imageCountHardMax(2, 0))
    }

    @Test
    fun engineCallSitesAndPendingPrefixShape() {
        val engine = source("AgentEngine.kt")
        val helpers = source("RunLoopHelpers.kt")
        // Every extracted cluster is called from run(), nowhere else.
        for (call in listOf(
            "RunLoopHelpers.relieveImages(",
            "RunLoopHelpers.execWorkspace(sandboxOff, workspace)",
            "RunLoopHelpers.roundBlockedTools(",
            "RunLoopHelpers.stallWindows(",
            "RunLoopHelpers.imageCountHardMax(present, statedCap)",
        )) {
            assertEquals(call, 1, engine.split(call).size - 1)
        }
        // Five pending-prefix records per round path: initial, post-fold,
        // image-count retry, vision fallback, cold-head schema adoption.
        assertEquals(5, engine.split("RunLoopHelpers.pendingPrefix(").size - 1)
        assertFalse(engine.contains("CachePrefixLogger.prepare("))
        // Identity formula and evaluation order moved verbatim.
        assertTrue(helpers.contains(
            "identity = config.type.name + \"|\" + config.baseUrl + \"|\" + config.model"))
        val hashesAt = helpers.indexOf("PromptCachePolicy.diagnosticHashes(")
        val identityAt = helpers.indexOf("identityInputs = identityInputs()")
        assertTrue(hashesAt in 0 until identityAt)
        // Blocked-tool wording lives only in the helper now.
        assertFalse(engine.contains("Loop guard: todo_write is blocked"))
        assertTrue(helpers.contains("Loop guard: todo_write is blocked"))
    }

    @Test
    fun takeSteeringEmptyInboxTouchesNothing() = runBlocking {
        val working = mutableListOf<ChatMessage>()
        val events = mutableListOf<AgentEvent>()
        var touched = 0
        val host = RunLoopHelpers.SteeringHost(
            steering = null,
            working = working,
            turnId = "turn-1",
            emit = { events += it },
            clearPriorSubstantiveReport = { touched++ },
            appendPendingTailNotes = { touched++ },
            invalidateDeterministicFailures = { touched++ },
            invalidateToolCallCache = { touched++ },
        )
        assertFalse(RunLoopHelpers.takeSteering(host))
        assertTrue(working.isEmpty())
        assertTrue(events.isEmpty())
        assertEquals(0, touched)
        // An inbox that returns nothing behaves identically.
        val empty = host.copy(steering = SteeringInbox { emptyList() })
        assertFalse(RunLoopHelpers.takeSteering(empty))
        assertEquals(0, touched)
    }

    @Test
    fun takeSteeringAppendsEmitsAndInvalidatesInOrder() = runBlocking {
        val first = ChatMessage(Role.USER, "first fix", id = "steer-1")
        val second = ChatMessage(Role.USER, "second fix", id = "steer-2")
        val working = mutableListOf(ChatMessage(Role.USER, "original"))
        val order = mutableListOf<String>()
        var tailNotes = "seed"
        val host = RunLoopHelpers.SteeringHost(
            steering = SteeringInbox { listOf(first, second) },
            working = working,
            turnId = "turn-9",
            emit = { event ->
                order += "emit:" + (event as AgentEvent.UserMessageInjected).message.text
            },
            clearPriorSubstantiveReport = { order += "clearPrior" },
            appendPendingTailNotes = { tailNotes += it; order += "tail" },
            invalidateDeterministicFailures = { order += "invalidateFailures" },
            invalidateToolCallCache = { order += "invalidateCache" },
        )
        assertTrue(RunLoopHelpers.takeSteering(host))
        // Prior-report clear first, one emit per message in order, then
        // the tail envelope and both invalidations.
        assertEquals(
            listOf("clearPrior", "emit:first fix", "emit:second fix",
                "tail", "invalidateFailures", "invalidateCache"),
            order)
        // History appends the model-facing wrapped form, append-only.
        assertEquals(3, working.size)
        assertEquals("original", working[0].text)
        assertTrue(working[1].text.startsWith("<steering_message>"))
        assertTrue(working[1].text.contains("first fix"))
        assertTrue(working[2].text.contains("second fix"))
        // Tail envelope is for the newest message only, appended.
        assertTrue(tailNotes.startsWith("seed"))
        assertTrue(tailNotes.contains("second fix"))
        assertFalse(tailNotes.contains("first fix"))
        assertTrue(tailNotes.contains("turn=turn-9"))
    }

    @Test
    fun roundPreparationDecisions() {
        // Hygiene: past round one always deferred, likely-check skipped.
        assertTrue(RunLoopHelpers.deferHygiene(2) { error("must not evaluate") })
        assertTrue(RunLoopHelpers.deferHygiene(1) { true })
        assertFalse(RunLoopHelpers.deferHygiene(1) { false })
        // Sandbox off: Code + Full access only.
        assertTrue(RunLoopHelpers.sandboxOff(false, PermissionMode.FULL_ACCESS))
        assertFalse(RunLoopHelpers.sandboxOff(true, PermissionMode.FULL_ACCESS))
        assertFalse(RunLoopHelpers.sandboxOff(false, PermissionMode.CONFIRM_RISKY))
        // Fold merge: surviving additions win, others are dropped.
        val merged = RunLoopHelpers.foldBlockedTools(
            mapOf("todo_write" to "adopted", "shell" to "adopted shell"),
            mapOf(
                "todo_write" to "loop guard",
                "view_chat_image" to "no vision",
                "zoom_chat_image" to "no zoom",
                "edit_file" to "dropped",
            ))
        assertEquals(
            mapOf(
                "todo_write" to "loop guard",
                "shell" to "adopted shell",
                "view_chat_image" to "no vision",
                "zoom_chat_image" to "no zoom",
            ),
            merged)
        // Compaction change label.
        assertEquals("compaction", RunLoopHelpers.compactionChangeLabel(null))
        assertEquals("compaction+images-3",
            RunLoopHelpers.compactionChangeLabel("images-3"))
    }

    @Test
    fun steeringAndRoundPrepCallSites() {
        val engine = source("AgentEngine.kt")
        val helpers = source("RunLoopHelpers.kt")
        // Steering intake delegates once; delegate + both loop call sites.
        assertEquals(1, engine.split("RunLoopHelpers.takeSteering(").size - 1)
        assertEquals(3, engine.split("takeSteering()").size - 1)
        assertFalse(engine.contains("Steering.forModel("))
        assertTrue(helpers.contains("host.working += Steering.forModel(message)"))
        assertTrue(helpers.contains("LatestInputGuard.envelope(messages.last().text, host.turnId)"))
        // Host callbacks are the loop's own vars/caches.
        assertTrue(engine.contains("clearPriorSubstantiveReport = { priorSubstantiveReport = false }"))
        assertTrue(engine.contains("appendPendingTailNotes = { pendingTailNotes += it }"))
        assertTrue(engine.contains("invalidateDeterministicFailures = { deterministicFailures.invalidate() }"))
        assertTrue(engine.contains("invalidateToolCallCache = { toolCallCache.invalidate() }"))
        // Round-preparation pieces delegate once each.
        // Fold blocked-tools merge runs only on the compaction fold.
        assertEquals(1, engine.split(
            "RunLoopHelpers.foldBlockedTools(adopted.blockedTools, blockedTools)").size - 1)
        for (call in listOf(
            "RunLoopHelpers.deferHygiene(iterations)",
            "RunLoopHelpers.sandboxOff(conversation.isChat, effectiveMode)",
            "RunLoopHelpers.compactionChangeLabel(compactionStep.imageEvictionLabel)",
        )) {
            assertEquals(call, 1, engine.split(call).size - 1)
        }
    }

    @Test
    fun foldAdoptsFrozenSystemSameRoundBeforePostFoldRequest() {
        val engine = source("AgentEngine.kt")
        // The round system prompt is reassignable so fold adoption can
        // replace it before the first post-fold request is sent.
        assertEquals(1, engine.split("var requestSystemPrompt = round.systemPrompt").size - 1)
        // prepareRun builds once; fold rebuild second. No cold
        // adoption rebuild on restart/idle/routing return.
        assertEquals(2, engine.split("systemPrompt = runSystemPrompt(").size - 1)
        assertEquals(1, engine.split("requestSystemPrompt = systemPrompt").size - 1)
        assertFalse(engine.contains("coldAdoptionPoint"))
        assertEquals(1, engine.split("toolSchemaSnapshots.adoptAtFold(").size - 1)
        // The fold mark is set before the breakRun exit, so a fold
        // that fails its post-fold size check still adopts next run.
        val mark = engine.indexOf("if (agentContextEnabled) frozenSystemCache.markFoldAdoption(sessionId)")
        val breakRun = engine.indexOf("if (compactionStep.breakRun) break")
        val adopt = engine.lastIndexOf("requestSystemPrompt = systemPrompt")
        assertTrue(mark in 0 until breakRun)
        // Adoption lands after the break check and before the pending
        // prefix for the post-fold request is recorded.
        assertTrue(breakRun < adopt)
        assertTrue(adopt < engine.indexOf(
            "RunLoopHelpers.compactionChangeLabel(compactionStep.imageEvictionLabel)"))
    }

    @Test
    fun thinkingDeltaMarksAppendsAndEmitsInOrder() = runBlocking {
        val order = mutableListOf<String>()
        val thinking = StringBuilder()
        val host = RunLoopHelpers.ThinkingDeltaHost(
            markToken = { order += "mark" },
            appendThinking = { thinking.append(it); order += "append:$it" },
            emit = { order += "emit:" + (it as AgentEvent.Thinking).delta },
        )
        RunLoopHelpers.thinkingDelta(host, "plan")
        // Empty delta: no token stamp, still appends and emits.
        RunLoopHelpers.thinkingDelta(host, "")
        assertEquals(
            listOf("mark", "append:plan", "emit:plan", "append:", "emit:"),
            order)
        assertEquals("plan", thinking.toString())
    }

    @Test
    fun streamBatchDispatchesInOrderAndIgnoresTopLevelOnlyEvents() = runBlocking {
        val order = mutableListOf<String>()
        val host = RunLoopHelpers.StreamBatchHost(
            answerText = { order += "text:$it" },
            thinkingDelta = { order += "thinking:$it" },
            codeDelta = { order += "delta:${it.id}" },
            codeReady = { order += "ready:${it.id}" },
            keySelected = { keyId, keySlot -> order += "key:$keyId/$keySlot" },
            emit = { order += "emit:" + (it as AgentEvent.NetworkPhase).phase },
        )
        val call = ToolCallData("c1", "shell", "{}")
        val call2 = ToolCallData("c2", "shell", "{}")
        RunLoopHelpers.streamBatch(host, listOf(
            StreamEvent.KeySelected("k1", 2),
            StreamEvent.TextDelta("hi"),
            // Top-level-only events nested in a batch are ignored, as
            // the inline dispatch ignored them.
            StreamEvent.Done("stop"),
            StreamEvent.Usage(10, 5),
            StreamEvent.Retrying(1, 100, "again"),
            StreamEvent.ThinkingConfigured("high"),
            StreamEvent.Batch(listOf(StreamEvent.TextDelta("nested"))),
            StreamEvent.ThinkingDelta("plan"),
            StreamEvent.ToolCallDelta("c1", "shell", "{"),
            StreamEvent.ToolCallBatch(listOf(call, call2)),
            StreamEvent.ToolCallReady(call),
            StreamEvent.NetworkPhase("tls", "example.invalid"),
            StreamEvent.Failure("boom"),
        ))
        assertEquals(
            listOf(
                "key:k1/2", "text:hi", "thinking:plan", "delta:c1",
                "ready:c1", "ready:c2", "ready:c1", "emit:tls",
            ),
            order)
    }

    @Test
    fun streamProgressTailThrottlesAndOrdersProgressEvents() = runBlocking {
        val events = mutableListOf<AgentEvent>()
        var lastEmit = 0L
        var countsRead = 0
        suspend fun tail(event: StreamEvent, now: Long,
                         previous: ThinkingTiming, timing: ThinkingTiming) =
            RunLoopHelpers.streamProgressTail(
                event = event,
                previousTiming = previous,
                timing = timing,
                lastEmitNs = lastEmit,
                nowNs = { now },
                outputChars = { countsRead++; 12 },
                thinkingChars = { countsRead++; 4 },
                outputTokens = { countsRead++; 0 },
                markEmitted = { lastEmit = it },
                emit = { events += it },
            )
        val idle = ThinkingTiming()
        val running = ThinkingTiming(startedAt = 100)
        // First response-output event emits progress (throttle starts
        // at zero), then thinking progress for the timing change.
        tail(StreamEvent.TextDelta("hi"), 300_000_000L, idle, running)
        assertEquals(2, events.size)
        val progress = events[0] as AgentEvent.StreamProgress
        assertEquals("TextDelta", progress.eventType)
        assertEquals(12, progress.outputChars)
        assertEquals(4, progress.thinkingChars)
        assertNull(progress.outputTokens)
        assertEquals(AgentEvent.ThinkingProgress(running), events[1])
        assertEquals(300_000_000L, lastEmit)
        assertEquals(3, countsRead)
        // Inside the 250ms window: no progress, counts never read,
        // unchanged timing emits nothing.
        tail(StreamEvent.TextDelta("more"), 400_000_000L, running, running)
        assertEquals(2, events.size)
        assertEquals(3, countsRead)
        assertEquals(300_000_000L, lastEmit)
        // Non-output event past the window: still no stream progress;
        // a timing change alone emits thinking progress.
        tail(StreamEvent.NetworkPhase("dns", null), 900_000_000L, running, idle)
        assertEquals(3, events.size)
        assertEquals(AgentEvent.ThinkingProgress(idle), events[2])
        assertEquals(300_000_000L, lastEmit)
        // Exactly at the window boundary emits again.
        tail(StreamEvent.ThinkingDelta("plan"), 550_000_000L, idle, idle)
        assertEquals(4, events.size)
        assertEquals("ThinkingDelta",
            (events[3] as AgentEvent.StreamProgress).eventType)
        assertEquals(550_000_000L, lastEmit)
    }

    @Test
    fun stallDiagnosticDetailExactStrings() {
        assertNull(RunLoopHelpers.stallDiagnosticDetail(
            null, NetworkFailureKind.NONE))
        assertEquals(
            "stallKind=firstToken;stallMs=45000;stallRetry=2;" +
                "stallIdentity=same;networkKind=none",
            RunLoopHelpers.stallDiagnosticDetail(
                StallRetryInfo("first-token", 45_000, 2, "identity same"),
                NetworkFailureKind.NONE))
        assertEquals(
            "stallKind=midstream;stallMs=9000;stallRetry=1;" +
                "stallIdentity=changed;networkKind=tcp_connect",
            RunLoopHelpers.stallDiagnosticDetail(
                StallRetryInfo("midstream", 9_000, 1, "prefix changed"),
                NetworkFailureKind.TCP_CONNECT))
        assertEquals(
            "stallKind=midstream;stallMs=1000;stallRetry=3;" +
                "stallIdentity=unknown;networkKind=dns",
            RunLoopHelpers.stallDiagnosticDetail(
                StallRetryInfo("other", 1_000, 3, "identity unknown"),
                NetworkFailureKind.DNS))
    }

    @Test
    fun streamHandlerCallSites() {
        val engine = source("AgentEngine.kt")
        val helpers = source("RunLoopHelpers.kt")
        // Each extracted sub-cluster delegates once from the handler;
        // thinking intake also has its local delegate definition.
        assertEquals(1, engine.split("RunLoopHelpers.thinkingDelta(").size - 1)
        assertEquals(1, engine.split("RunLoopHelpers.streamBatch(").size - 1)
        assertEquals(1, engine.split("RunLoopHelpers.streamProgressTail(").size - 1)
        assertEquals(1, engine.split("RunLoopHelpers.usage(usageHost, event)").size - 1)
        // The stall detail is built inside the extracted usage branch now.
        assertEquals(0, engine.split("stallDiagnosticDetail(").size - 1)
        assertTrue(helpers.contains("stallDiagnosticDetail(\n                            host.stallInfo(), host.networkKind())"))
        assertEquals(2, engine.split("thinkingDelta(event.text)").size - 1 +
            engine.split("thinkingDelta = { thinkingDelta(it) }").size - 1)
        // Token stamping is one local function, handed to the thinking
        // and code-intake hosts; the inline copies are gone.
        assertEquals(3, engine.split("markToken()").size - 1)
        assertEquals(1, engine.split("if (firstTokenNs == 0L) firstTokenNs = now").size - 1)
        // Host callbacks read/write the round's own vars at call time.
        assertTrue(engine.contains("appendThinking = { thinking.append(it) }"))
        assertTrue(engine.contains("markEmitted = { lastStreamProgressEmitNs = it }"))
        assertTrue(engine.contains("outputChars = { text.length }"))
        assertTrue(engine.contains("thinkingChars = { thinking.length }"))
        // The handler itself and the top-level dispatch stay in the
        // engine; the usage host wiring hands it the real diagnostic
        // recorders, exactly once each.
        assertTrue(engine.contains("val streamEventHandler"))
        assertEquals(1, engine.split("CachePrefixLogger.recordUsage(").size - 1)
        assertEquals(1, engine.split("CachePrefixLogger.recordSuccessfulKey(").size - 1)
        assertEquals(1, engine.split("CachePrefixLogger.recordAnchor(").size - 1)
        assertTrue(engine.contains("config = { config }"))
        assertTrue(engine.contains("pendingLabel = { pendingPrefix.label }"))
        assertTrue(engine.contains("stallInfo = { stallInfoForUsage }"))
        assertTrue(engine.contains("learnCharsPerToken = learnCharsPerToken"))
        assertTrue(engine.contains("is StreamEvent.ProviderChanged"))
        // Stall wording lives only in the helper now.
        assertFalse(engine.contains("stallKind="))
        assertTrue(helpers.contains("stallKind="))
        assertTrue(helpers.contains("250_000_000L"))
        assertFalse(engine.contains("250_000_000L"))
    }

    /** Records every host interaction in order for the usage tests. */
    private class UsageFixture(
        var pendingChars: Long = 400_000,
        var pendingImages: Int = 0,
        var ratios: Map<String, Double> = emptyMap(),
        var identityDetail: String? = "identityDetail",
        var stall: StallRetryInfo? = null,
        var network: NetworkFailureKind = NetworkFailureKind.NONE,
    ) {
        val order = mutableListOf<String>()
        var successfulKey: Pair<String?, Int?>? = null
        var anchor: ContextEstimator.Anchor? = null
        var reasoning: Int? = null
        var output: Int? = null
        var emitted: AgentEvent.Usage? = null
        val config = ProviderConfig("test", "Fixture", ProviderType.OPENAI_COMPAT,
            "https://example.invalid/v1", "model")
        val host = RunLoopHelpers.UsageHost(
            sessionId = "session-1",
            config = { config },
            requestOptions = RequestOptions(),
            setSuccessfulKey = { id, slot ->
                order += "setSuccessfulKey:$id:$slot"; successfulKey = id to slot
            },
            recordUsage = { sid, cached, input ->
                order += "recordUsage:$sid:$cached:$input"
            },
            recordSuccessfulKey = { sid, id, slot ->
                order += "recordSuccessfulKey:$sid:$id:$slot"
            },
            pendingRequestChars = { pendingChars },
            pendingImageTokens = { pendingImages },
            learnedRatios = { ratios },
            setLearnedRatios = { order += "setLearnedRatios"; ratios = it },
            setEstimateAnchor = {
                order += "setEstimateAnchor:${it.key}:${it.inputTokens}:${it.chars}:${it.imageTokens}"
                anchor = it
            },
            recordAnchor = { sid, key, input, chars, images ->
                order += "recordAnchor:$sid:$key:$input:$chars:$images"
            },
            learnCharsPerToken = { key, _ -> order += "learnCharsPerToken:$key" },
            setReasoningTokens = { order += "setReasoningTokens:$it"; reasoning = it },
            setOutputTokens = { order += "setOutputTokens:$it"; output = it },
            pendingLabel = { order += "pendingLabel"; "appendOnly" },
            pendingIdentityDetail = { id, slot ->
                order += "pendingIdentityDetail:$id:$slot"; identityDetail
            },
            stallInfo = { stall },
            networkKind = { network },
            diagnostics = { cfg, _, input, label, detail ->
                order += "diagnostics:${cfg.model}:$input:$label:$detail"
                CacheDiagnostics(firstDiff = label)
            },
            emit = { order += "emit:" + it.javaClass.simpleName; emitted = it as AgentEvent.Usage },
        )
    }

    @Test
    fun usageRecordsDiagnosticsBeforeEmitInOrder() = runBlocking {
        val f = UsageFixture()
        RunLoopHelpers.usage(f.host, StreamEvent.Usage(
            inputTokens = 100_000, outputTokens = 500,
            cachedInputTokens = 90_000, cacheWriteTokens = 10,
            cacheReported = true, reasoningTokens = 42,
            keyId = "key-1", keySlot = 2))
        // Successful-key capture, usage/key records, ratio learning,
        // anchor set + record, persisted ratio (first observation),
        // token capture, then diagnostics built inside the emit
        // argument (label before identity detail), emit last.
        assertEquals(
            listOf(
                "setSuccessfulKey:key-1:2",
                "recordUsage:session-1:90000:100000",
                "recordSuccessfulKey:session-1:key-1:2",
                "setLearnedRatios",
                "setEstimateAnchor:test|model:100000:400000:0",
                "recordAnchor:session-1:test|model:100000:400000:0",
                "learnCharsPerToken:test|model",
                "setReasoningTokens:42",
                "setOutputTokens:500",
                "pendingLabel",
                "pendingIdentityDetail:key-1:2",
                "diagnostics:model:100000:appendOnly:identityDetail",
                "emit:Usage",
            ), f.order)
        assertEquals("key-1" to 2, f.successfulKey)
        assertEquals(42, f.reasoning)
        assertEquals(500, f.output)
        assertTrue(f.ratios.containsKey("test|model"))
        val usage = f.emitted!!
        assertEquals(100_000, usage.inputTokens)
        assertEquals(90_000, usage.cachedInputTokens)
        assertEquals("model", usage.model)
        assertEquals("Fixture", usage.providerName)
        assertTrue(usage.cacheReported)
        assertEquals("appendOnly", usage.diagnostics?.firstDiff)
    }

    @Test
    fun usageWithoutKeyOrCountedRequestSkipsAnchorAndLearning() = runBlocking {
        // No key and no input tokens: key capture and the anchor block
        // are skipped, but both records still run (the logger no-ops
        // internally) and the emit still carries diagnostics, with a
        // null detail when identity and stall are both absent.
        val f = UsageFixture(identityDetail = null)
        RunLoopHelpers.usage(f.host, StreamEvent.Usage(
            inputTokens = 0, outputTokens = 7))
        assertEquals(
            listOf(
                "recordUsage:session-1:0:0",
                "recordSuccessfulKey:session-1:null:null",
                "setReasoningTokens:null",
                "setOutputTokens:7",
                "pendingLabel",
                "pendingIdentityDetail:null:null",
                "diagnostics:model:0:appendOnly:null",
                "emit:Usage",
            ), f.order)
        assertNull(f.successfulKey)
        assertNull(f.anchor)
        assertTrue(f.ratios.isEmpty())
        // Counted input but no pending chars: still no anchor block.
        val g = UsageFixture(pendingChars = 0)
        RunLoopHelpers.usage(g.host, StreamEvent.Usage(
            inputTokens = 100_000, outputTokens = 7, keyId = "key-1", keySlot = 0))
        assertFalse(g.order.any { it.contains("Anchor") || it.contains("learnChars") })
        assertEquals("key-1" to 0, g.successfulKey)
    }

    @Test
    fun usageKnownRatioWithinToleranceSkipsPersistAndStallDetailJoins() = runBlocking {
        // Prior ratio already matches the observed 4.0 chars/token:
        // anchor still set and recorded, persisted update skipped.
        // The stall detail joins the identity detail with ';'.
        val f = UsageFixture(
            ratios = mapOf("test|model" to 4.0),
            stall = StallRetryInfo("first-token", 45_000, 2, "identity same"))
        RunLoopHelpers.usage(f.host, StreamEvent.Usage(
            inputTokens = 100_000, outputTokens = 500,
            cachedInputTokens = 90_000, keyId = "key-1", keySlot = 2))
        assertFalse(f.order.any { it.startsWith("learnCharsPerToken") })
        assertTrue(f.order.contains("setEstimateAnchor:test|model:100000:400000:0"))
        assertTrue(f.order.contains(
            "diagnostics:model:100000:appendOnly:identityDetail;" +
                "stallKind=firstToken;stallMs=45000;stallRetry=2;" +
                "stallIdentity=same;networkKind=none"))
        // Records still precede the emit.
        assertTrue(f.order.indexOf("recordUsage:session-1:90000:100000") <
            f.order.indexOf("emit:Usage"))
        assertTrue(f.order.indexOf("recordAnchor:session-1:test|model:100000:400000:0") <
            f.order.indexOf("emit:Usage"))
    }

    /** Records every host interaction in order for the intake tests. */
    private class IntakeFixture(
        val isChat: Boolean = false,
        val fileBlocks: FileBlockStream? = null,
        var bufferedModels: Set<String> = emptySet(),
    ) {
        val order = mutableListOf<String>()
        val calls = mutableListOf<ToolCallData>()
        val text = StringBuilder()
        val fragments = HashMap<String, Int>()
        var declined = false
        var nowNs = 1_000_000_000L
        val host = RunLoopHelpers.CodeIntakeHost(
            isChat = isChat,
            bufferKey = "provider|model",
            bufferedToolCallModels = { order += "models"; bufferedModels },
            markBufferedToolCalls = { order += "markBuffered:$it" },
            markFileBlocksDeclined = { order += "markDeclined:$it" },
            fileBlocks = fileBlocks,
            fileBlocksDeclined = { declined },
            setFileBlocksDeclined = { order += "setDeclined"; declined = true },
            // Production workspaceCall only stamps workspaceId/Name; it
            // never renames the tool. Renaming here made LiveCodeTracker
            // reject the call (write_file@ws is not a preview tool), so
            // codeReady emitted no CodeDraft.
            workspaceCall = { order += "label:${it.id}"; it.copy(workspaceName = "ws") },
            appendCall = {
                order += "appendCall:${it.id}:${it.name}" +
                    (it.workspaceName?.let { name -> "@$name" } ?: "")
                calls += it
            },
            codeTracker = LiveCodeTracker { nowNs },
            execWorkspace = FileFs(File(System.getProperty("java.io.tmpdir"), "ah2-runloop-test")),
            argumentFragments = fragments,
            markToken = { order += "mark" },
            appendText = { order += "appendText:$it"; text.append(it) },
            nowNs = { nowNs },
            emit = { order += "emit:" + it.javaClass.simpleName },
        )
    }

    @Test
    fun answerTextAndCodeDeltaMarkAppendEmitInOrder() = runBlocking {
        val f = IntakeFixture()
        // Empty answer delta: no token stamp, still appends and emits
        // (no file-block stream is active).
        RunLoopHelpers.answerText(f.host, "")
        RunLoopHelpers.answerText(f.host, "hi")
        assertEquals(
            listOf("appendText:", "emit:Text", "mark", "appendText:hi", "emit:Text"),
            f.order)
        assertEquals("hi", f.text.toString())
        // Non-empty fragment: stamp, count, then the live draft.
        f.order.clear()
        RunLoopHelpers.codeDelta(f.host,
            StreamEvent.ToolCallDelta("c1", "write_file", "{\"path\":\"a.kt\",\"content\":\"x"))
        assertEquals(listOf("mark", "emit:CodeDraft"), f.order)
        assertEquals(1, f.fragments["c1"])
        // Empty fragment: no stamp, no count; the tracker still sees it
        // (throttled to no draft here).
        f.order.clear()
        RunLoopHelpers.codeDelta(f.host, StreamEvent.ToolCallDelta("c1", "write_file", ""))
        assertEquals(emptyList<String>(), f.order)
        assertEquals(1, f.fragments["c1"])
    }

    @Test
    fun codeReadyLearnsBufferedLabelsAppendsThenDrafts() = runBlocking {
        val big = "{\"path\":\"a.kt\",\"content\":\"" + "x".repeat(500) + "\"}"
        val f = IntakeFixture()
        RunLoopHelpers.codeReady(f.host, ToolCallData("c1", "write_file", big))
        // Buffered-model learning first, then label, append, draft.
        assertEquals(
            listOf("models", "markBuffered:provider|model", "label:c1",
                "appendCall:c1:write_file@ws", "emit:CodeDraft"),
            f.order)
        // Fragmented delivery (2+ fragments) is not buffered: no learning.
        val g = IntakeFixture()
        g.fragments["c1"] = 2
        RunLoopHelpers.codeReady(g.host, ToolCallData("c1", "write_file", big))
        assertEquals(
            listOf("label:c1", "appendCall:c1:write_file@ws", "emit:CodeDraft"),
            g.order)
        // Already-known buffered model: no re-mark.
        val h = IntakeFixture(bufferedModels = setOf("provider|model"))
        RunLoopHelpers.codeReady(h.host, ToolCallData("c1", "write_file", big))
        assertFalse(h.order.any { it.startsWith("markBuffered") })
        // Chat: no learning, no labeling, no draft; the call appends as-is.
        val chat = IntakeFixture(isChat = true)
        RunLoopHelpers.codeReady(chat.host, ToolCallData("c1", "write_file", big))
        assertEquals(listOf("appendCall:c1:write_file"), chat.order)
    }

    @Test
    fun answerTextHidesFileBlockAndCodeReadyFillsMarker() = runBlocking {
        val stream = FileBlockStream("d")
        val f = IntakeFixture(fileBlocks = stream)
        RunLoopHelpers.answerText(f.host,
            "Writing.\n`````file src/Main.kt\nline one\n`````\nDone.\n")
        // Visible text only, emitted before the block preview draft.
        assertEquals(
            listOf("mark", "appendText:Writing.\nDone.\n", "emit:Text", "emit:CodeDraft"),
            f.order)
        assertEquals("Writing.\nDone.\n", f.text.toString())
        f.order.clear()
        RunLoopHelpers.codeReady(f.host, ToolCallData("c1", "write_file",
            "{\"path\":\"src/Main.kt\",\"content\":\"@file-block\"}"))
        // Draft-removed fires before label/append/draft; the appended
        // call carries the block contents, not the marker.
        assertEquals(
            listOf("emit:CodeDraftRemoved", "label:c1",
                "appendCall:c1:write_file@ws", "emit:CodeDraft"),
            f.order)
        assertTrue(f.calls.single().argumentsJson.contains("line one"))
        assertFalse(f.calls.single().argumentsJson.contains("@file-block"))
    }

    @Test
    fun markerWithoutBlockLearnsDeclinedOnce() = runBlocking {
        val f = IntakeFixture(fileBlocks = FileBlockStream("d"))
        val marker = ToolCallData("c1", "write_file",
            "{\"path\":\"src/Main.kt\",\"content\":\"@file-block\"}")
        RunLoopHelpers.codeReady(f.host, marker)
        // Flag set before the persisted mark, both before append.
        assertEquals(
            listOf("setDeclined", "markDeclined:provider|model", "label:c1",
                "appendCall:c1:write_file@ws", "emit:CodeDraft"),
            f.order)
        assertTrue(f.declined)
        // Second marker call: already declined, no re-mark.
        f.order.clear()
        RunLoopHelpers.codeReady(f.host, marker.copy(id = "c2"))
        assertFalse(f.order.any { it.contains("Declined") })
    }

    @Test
    fun blockPreviewsThrottleOpenBlocksAndSkipConsumed() = runBlocking {
        val stream = FileBlockStream("d")
        val f = IntakeFixture(fileBlocks = stream)
        RunLoopHelpers.answerText(f.host, "`````file a.txt\nhello\n")
        val block = stream.blocks.single()
        assertEquals(f.nowNs, block.previewAt)
        // Inside the 80ms window an open block does not re-preview.
        f.order.clear()
        RunLoopHelpers.blockPreviews(f.host, stream)
        assertEquals(emptyList<String>(), f.order)
        // Exactly at the window boundary it previews again.
        f.nowNs += 80_000_000L
        RunLoopHelpers.blockPreviews(f.host, stream)
        assertEquals(listOf("emit:CodeDraft"), f.order)
        assertEquals(f.nowNs, block.previewAt)
        // Consumed blocks never preview, however stale.
        block.consumed = true
        f.order.clear()
        f.nowNs += 80_000_000L
        RunLoopHelpers.blockPreviews(f.host, stream)
        assertEquals(emptyList<String>(), f.order)
    }

    @Test
    fun codeIntakeCallSites() {
        val engine = source("AgentEngine.kt")
        val helpers = source("RunLoopHelpers.kt")
        // Each intake local delegates once to the helper host seam.
        assertEquals(1, engine.split("RunLoopHelpers.codeReady(codeIntakeHost, original)").size - 1)
        assertEquals(1, engine.split("RunLoopHelpers.codeDelta(codeIntakeHost, event)").size - 1)
        assertEquals(1, engine.split("RunLoopHelpers.answerText(codeIntakeHost, delta)").size - 1)
        assertEquals(1, engine.split("RunLoopHelpers.CodeIntakeHost(").size - 1)
        // Host callbacks read/write the round's own vars at call time
        // (attempt reset swaps text/calls; settings and the declined
        // flag are read live).
        assertTrue(engine.contains("appendText = { text.append(it) }"))
        assertTrue(engine.contains("appendCall = { calls += it }"))
        assertTrue(engine.contains("bufferedToolCallModels = { replySettings.bufferedToolCallModels }"))
        assertTrue(engine.contains("fileBlocksDeclined = { fileBlocksDeclined }"))
        assertTrue(engine.contains("setFileBlocksDeclined = { fileBlocksDeclined = true }"))
        assertTrue(engine.contains("workspaceCall = { workspaceCall(it, execWorkspace) }"))
        assertTrue(engine.contains("argumentFragments = argumentFragments"))
        assertTrue(engine.contains("codeTracker = codeTracker"))
        // Intake bodies live only in the helper now.
        for (literal in listOf("TextFileWrites.fill(", "TextFileWrites.isMarkerCall(",
            "TextFileWrites.previewArguments(", "TextFileWrites.BUFFERED_MIN_CHARS",
            "80_000_000L")) {
            assertFalse(literal, engine.contains(literal))
            assertTrue(literal, helpers.contains(literal))
        }
        // The handler dispatch and tracker reset stay in the engine.
        assertTrue(engine.contains("is StreamEvent.ToolCallReady -> codeReady(event.call)"))
        assertTrue(engine.contains("codeTracker.clear()"))
    }
}
