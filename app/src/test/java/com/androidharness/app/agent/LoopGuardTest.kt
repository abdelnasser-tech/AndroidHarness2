package com.androidharness.app.agent

import com.androidharness.app.core.ToolCallData
import com.androidharness.app.tools.ToolResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopGuardTest {
    private var nextId = 0

    private fun call(name: String, argsJson: String) =
        ToolCallData(id = "call-${nextId++}", name = name, argumentsJson = argsJson)

    private fun jsonString(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun shell(command: String) = call("shell", "{\"command\":${jsonString(command)}}")

    private fun read(path: String, extra: String = "") =
        call("read_file", "{\"path\":${jsonString(path)}$extra}")

    private fun todo(status: String, content: String = "Fix the bug") = call(
        "todo_write",
        "{\"todos\":${jsonString("[{\"content\":\"$content\",\"status\":\"$status\"}]")}}",
    )

    private fun round(
        guard: LoopGuard,
        call: ToolCallData,
        result: ToolResult,
        text: String = "",
        thinking: String = "",
        readOnlyNames: Set<String>? = null,
    ): LoopGuardVerdict = guard.observeRound(
        text = text,
        thinking = thinking,
        calls = listOf(call),
        results = mapOf(call.id to result),
        readOnlyNames = readOnlyNames,
    )

    private fun ok(output: String) = ToolResult(true, output)
    private fun err(output: String) = ToolResult(false, output)

    private fun assertStage(stage: LoopGuardStage, verdict: LoopGuardVerdict) {
        assertEquals("verdict=$verdict", stage, verdict.stage)
    }

    private val fileBody = "The quick brown fox jumps over the lazy dog near the river bank today."

    @Test fun exactShellRepeatEscalatesSteerAnswerOnlyStopBounded() {
        val guard = LoopGuard()
        assertStage(LoopGuardStage.NONE, round(guard, shell("cat notes.md"), ok(fileBody)))
        assertStage(LoopGuardStage.NONE, round(guard, shell("cat notes.md"), ok(fileBody)))
        val steer = round(guard, shell("cat notes.md"), ok(fileBody))
        assertStage(LoopGuardStage.STEER, steer)
        assertEquals(LoopGuardReason.EXACT_REPEAT, steer.reason)
        assertTrue(steer.note.contains("[Loop guard]"))
        assertFalse(steer.note.contains("\u2014"))
        assertEquals(1, steer.strikes)
        val answerOnly = round(guard, shell("cat notes.md"), ok(fileBody))
        assertStage(LoopGuardStage.ANSWER_ONLY, answerOnly)
        assertTrue(answerOnly.note.contains("No more tool calls"))
        assertStage(LoopGuardStage.STOP, round(guard, shell("cat notes.md"), ok(fileBody)))
        // Bounded: further repeats stay at STOP, never wrap back to STEER.
        val again = round(guard, shell("cat notes.md"), ok(fileBody))
        assertStage(LoopGuardStage.STOP, again)
        assertTrue(again.strikes >= 4)
    }

    @Test fun fuzzyShellReadVariantsCountAsRepeats() {
        val guard = LoopGuard()
        assertStage(LoopGuardStage.NONE, round(guard, shell("cat notes.md"), ok(fileBody)))
        assertStage(LoopGuardStage.NONE, round(guard, shell("cat ./notes.md"), ok(fileBody)))
        val verdict = round(guard, shell("head -20 notes.md"), ok(fileBody))
        assertStage(LoopGuardStage.STEER, verdict)
        assertEquals(LoopGuardReason.FUZZY_REPEAT, verdict.reason)
    }

    @Test fun fuzzyReadFileIgnoresOffsetAndDotSlash() {
        val guard = LoopGuard()
        assertStage(LoopGuardStage.NONE, round(guard, read("notes.md", ",\"offset\":0"), ok(fileBody)))
        assertStage(LoopGuardStage.NONE, round(guard, read("./notes.md", ",\"offset\":50"), ok(fileBody)))
        val verdict = round(guard, read("notes.md", ",\"limit\":10"), ok(fileBody))
        assertStage(LoopGuardStage.STEER, verdict)
        assertEquals(LoopGuardReason.FUZZY_REPEAT, verdict.reason)
    }

    @Test fun fuzzyCrossToolReadAndCatSameFile() {
        val guard = LoopGuard()
        assertStage(LoopGuardStage.NONE, round(guard, read("notes.md"), ok(fileBody)))
        assertStage(LoopGuardStage.NONE, round(guard, shell("cat notes.md"), ok(fileBody)))
        val verdict = round(guard, shell("tail -5 ./notes.md"), ok(fileBody))
        assertStage(LoopGuardStage.STEER, verdict)
        assertEquals(LoopGuardReason.FUZZY_REPEAT, verdict.reason)
    }

    @Test fun fuzzyPythonInlineCodeSpacingQuotesAndComments() {
        val guard = LoopGuard()
        val output = "The computed answer printed by the script was three units total."
        assertStage(LoopGuardStage.NONE, round(guard, shell("python3 -c \"print( 1 + 2 )\""), ok(output)))
        assertStage(LoopGuardStage.NONE, round(guard, shell("python -c 'print(1+2)'"), ok(output)))
        val verdict = round(guard, shell("python3 -c \"print(1+2)  # sum\""), ok(output))
        assertStage(LoopGuardStage.STEER, verdict)
        assertEquals(LoopGuardReason.FUZZY_REPEAT, verdict.reason)
    }

    @Test fun fuzzyPythonScriptFlagVariants() {
        val guard = LoopGuard()
        val output = "The checker script reported every module passed its validation step."
        assertStage(LoopGuardStage.NONE, round(guard, shell("python3 scripts/check.py --verbose"), ok(output)))
        assertStage(LoopGuardStage.NONE, round(guard, shell("python scripts/check.py"), ok(output)))
        val verdict = round(guard, shell("python3 ./scripts/check.py --quiet"), ok(output))
        assertStage(LoopGuardStage.STEER, verdict)
        assertEquals(LoopGuardReason.FUZZY_REPEAT, verdict.reason)
    }

    @Test fun fuzzyGrepToolAndShellGrep() {
        val guard = LoopGuard()
        val output = "src/Main.kt contains a TODO marker beside the unfinished parser branch."
        assertStage(
            LoopGuardStage.NONE,
            round(guard, call("grep", "{\"pattern\":\"TODO\",\"path\":\"src\"}"), ok(output)),
        )
        assertStage(LoopGuardStage.NONE, round(guard, shell("grep -rn TODO src"), ok(output)))
        val verdict = round(
            guard,
            call("grep", "{\"pattern\":\"todo\",\"path\":\"./src\"}"),
            ok(output),
        )
        assertStage(LoopGuardStage.STEER, verdict)
        assertEquals(LoopGuardReason.FUZZY_REPEAT, verdict.reason)
    }

    @Test fun ababCycleDetectedAtSecondFullCycle() {
        val guard = LoopGuard()
        val a = "Alpha file describes the first module and its public entry points."
        val b = "Beta file describes the second module and its internal helpers."
        assertStage(LoopGuardStage.NONE, round(guard, read("a.md"), ok(a)))
        assertStage(LoopGuardStage.NONE, round(guard, read("b.md"), ok(b)))
        assertStage(LoopGuardStage.NONE, round(guard, read("a.md"), ok(a)))
        val verdict = round(guard, read("b.md"), ok(b))
        assertStage(LoopGuardStage.STEER, verdict)
        assertEquals(LoopGuardReason.CYCLE, verdict.reason)
    }

    @Test fun abcCycleDetected() {
        val guard = LoopGuard()
        val a = "Alpha file describes the first module and its public entry points."
        val b = "Beta file describes the second module and its internal helpers."
        val c = "Gamma file describes the third module and its storage layout."
        assertStage(LoopGuardStage.NONE, round(guard, read("a.md"), ok(a)))
        assertStage(LoopGuardStage.NONE, round(guard, read("b.md"), ok(b)))
        assertStage(LoopGuardStage.NONE, round(guard, read("c.md"), ok(c)))
        assertStage(LoopGuardStage.NONE, round(guard, read("a.md"), ok(a)))
        assertStage(LoopGuardStage.NONE, round(guard, read("b.md"), ok(b)))
        val verdict = round(guard, read("c.md"), ok(c))
        assertStage(LoopGuardStage.STEER, verdict)
        assertEquals(LoopGuardReason.CYCLE, verdict.reason)
    }

    @Test fun alternatingReadsWithChangingResultsAreExempt() {
        val guard = LoopGuard()
        val rounds = listOf(
            "a.md" to "Alpha status shows the parser finished compiling cleanly now.",
            "b.md" to "Beta status shows the renderer started drawing the first frame.",
            "a.md" to "Alpha status shows the parser moved on to type checking phase.",
            "b.md" to "Beta status shows the renderer finished drawing every frame.",
            "a.md" to "Alpha status shows the parser emitted the final symbol table.",
            "b.md" to "Beta status shows the renderer released its drawing surface.",
        )
        for ((path, output) in rounds) {
            assertStage(LoopGuardStage.NONE, round(guard, read(path), ok(output)))
        }
    }

    @Test fun resultStagnationNormalizesNumbersTimeAndIds() {
        val guard = LoopGuard()
        val outputs = listOf(
            "Found 12 matches in 340ms at 2026-12-21T03:00:00Z id abcdef0123456789 run 991",
            "Found 13 matches in 512ms at 2026-12-21T03:04:31Z id 0011223344556677 run 992",
            "Found 9 matches in 98ms at 2026-12-21T03:09:02Z id ffeeddccbbaa9988 run 993",
        )
        val queries = listOf("alpha", "beta", "gamma")
        var verdict: LoopGuardVerdict? = null
        for (i in queries.indices) {
            verdict = round(
                guard,
                call("search_files", "{\"query\":\"${queries[i]}\"}"),
                ok(outputs[i]),
            )
            if (i < 2) assertStage(LoopGuardStage.NONE, verdict)
        }
        assertStage(LoopGuardStage.STEER, verdict!!)
        assertEquals(LoopGuardReason.RESULT_STAGNATION, verdict.reason)
    }

    @Test fun sameErrorThrashingNormalizesNumbersAndIds() {
        val guard = LoopGuard()
        val errors = listOf(
            "BUILD FAILED exit 1 at 03:00:01 compilation error in Main.kt line 42 id abcdef0123456789",
            "BUILD FAILED exit 1 at 03:02:44 compilation error in Main.kt line 42 id 0011223344556677",
            "BUILD FAILED exit 1 at 03:05:19 compilation error in Main.kt line 87 id ffeeddccbbaa9988",
        )
        var verdict: LoopGuardVerdict? = null
        for (error in errors) verdict = round(guard, shell("./gradlew test"), err(error))
        assertStage(LoopGuardStage.STEER, verdict!!)
        assertEquals(LoopGuardReason.ERROR_THRASHING, verdict.reason)
    }

    @Test fun varyingErrorsThrashAfterFourErrorRounds() {
        val guard = LoopGuard()
        val failures = listOf(
            "alpha.md" to "Permission denied opening the alpha configuration file here.",
            "beta.md" to "Network timeout reaching the beta host endpoint over wifi.",
            "gamma.md" to "Invalid argument gamma option was not recognized at all.",
            "delta.md" to "Missing dependency delta library is not installed locally.",
        )
        var verdict: LoopGuardVerdict? = null
        for ((path, error) in failures) verdict = round(guard, read(path), err(error))
        assertStage(LoopGuardStage.STEER, verdict!!)
        assertEquals(LoopGuardReason.ERROR_THRASHING, verdict.reason)
    }

    @Test fun discoveryErrorsSteerOnceWithExactNameAndNeverBlockCorrection() {
        val guard = LoopGuard()
        // Wrong-tool guesses: discovery errors, not error thrashing.
        // Four error rounds would previously escalate toward
        // answer-only and block the corrected call.
        val guesses = listOf("chat_search", "history_search", "search_history", "find_chat")
        val verdicts = guesses.map { guess ->
            round(
                guard,
                call(guess, "{\"query\":\"obtainium reboot\"}"),
                err("Unknown tool: $guess. Did you mean search_chats? " +
                    "Call search_chats by that exact name."),
            )
        }
        verdicts.forEach { verdict ->
            assertTrue(verdict.stage != LoopGuardStage.ANSWER_ONLY)
            assertTrue(verdict.stage != LoopGuardStage.STOP)
            assertEquals(0, verdict.strikes)
        }
        val steer = verdicts[2]
        assertStage(LoopGuardStage.STEER, steer)
        assertEquals(LoopGuardReason.TOOL_DISCOVERY, steer.reason)
        assertTrue(steer.note.contains("search_chats"))
        // The corrected different call runs and makes progress.
        val corrected = round(
            guard,
            call("search_chats", "{\"query\":\"obtainium reboot\"}"),
            ok("[search_chats results] 1. \"My phone first\" excerpt about the reboot."),
        )
        assertStage(LoopGuardStage.NONE, corrected)
    }

    @Test fun assistantTextRepetition() {
        val guard = LoopGuard()
        val text = "I will inspect the configuration file and then check the parser output carefully."
        assertStage(LoopGuardStage.NONE, guard.observeRound(text = text))
        assertStage(LoopGuardStage.NONE, guard.observeRound(text = text))
        val verdict = guard.observeRound(text = text)
        assertStage(LoopGuardStage.STEER, verdict)
        assertEquals(LoopGuardReason.TEXT_REPETITION, verdict.reason)
    }

    @Test fun thinkingRepetitionAndWithinRoundSentenceLoop() {
        val guard = LoopGuard()
        val thinking = "Maybe the cache key is wrong so I should look at the cache key again first."
        assertStage(LoopGuardStage.NONE, guard.observeRound(thinking = thinking))
        assertStage(LoopGuardStage.NONE, guard.observeRound(thinking = thinking))
        val verdict = guard.observeRound(thinking = thinking)
        assertStage(LoopGuardStage.STEER, verdict)
        assertEquals(LoopGuardReason.THINKING_REPETITION, verdict.reason)

        val sentence = "I need to check the same file again before deciding anything else. "
        val looped = LoopGuard().observeRound(thinking = sentence.repeat(4))
        assertStage(LoopGuardStage.STEER, looped)
        assertEquals(LoopGuardReason.THINKING_REPETITION, looped.reason)
    }

    @Test fun shortTextAndGenericResultsDoNotTrigger() {
        val guard = LoopGuard()
        repeat(5) {
            assertStage(LoopGuardStage.NONE, guard.observeRound(text = "Checking now."))
        }
        val reads = LoopGuard()
        for (path in listOf("a.md", "b.md", "c.md", "d.md")) {
            assertStage(LoopGuardStage.NONE, round(reads, read(path), ok("ok")))
        }
    }

    @Test fun todoSameNoProgressAndTodoChangeResetsEpoch() {
        val guard = LoopGuard()
        val updated = ok("Task list updated (0/1 completed).")
        assertStage(LoopGuardStage.NONE, round(guard, todo("pending"), updated))
        val steer = round(guard, todo("pending"), updated)
        assertStage(LoopGuardStage.STEER, steer)
        assertEquals(LoopGuardReason.TODO_NO_PROGRESS, steer.reason)

        // A real status change is progress and clears the strikes.
        val changed = round(guard, todo("in_progress"), updated)
        assertStage(LoopGuardStage.NONE, changed)
        assertEquals(0, changed.strikes)
        assertTrue(changed.epoch > steer.epoch)
        assertStage(LoopGuardStage.STEER, round(guard, todo("in_progress"), updated))
    }

    @Test fun distinctEditIsProgressEpochAndResetsStrikes() {
        val guard = LoopGuard()
        repeat(2) { round(guard, read("notes.md"), ok(fileBody)) }
        assertStage(LoopGuardStage.STEER, round(guard, read("notes.md"), ok(fileBody)))

        val edit = call(
            "edit_file",
            "{\"path\":\"Main.kt\",\"old\":\"val x = 1\",\"new\":\"val x = 2\"}",
        )
        val progressed = round(guard, edit, ok("Edited Main.kt"))
        assertStage(LoopGuardStage.NONE, progressed)
        assertEquals(0, progressed.strikes)

        // The same read needs a full new epoch of repeats to steer again.
        assertStage(LoopGuardStage.NONE, round(guard, read("notes.md"), ok(fileBody)))
        assertStage(LoopGuardStage.NONE, round(guard, read("notes.md"), ok(fileBody)))
        assertStage(LoopGuardStage.STEER, round(guard, read("notes.md"), ok(fileBody)))
    }

    @Test fun sameMutationRepeatedIsNotProgressButDistinctMutationIs() {
        val guard = LoopGuard()
        fun write(content: String) = call(
            "write_file",
            "{\"path\":\"out.txt\",\"content\":${jsonString(content)}}",
        )
        assertStage(LoopGuardStage.NONE, round(guard, write("hello world"), ok("Wrote out.txt")))
        assertStage(LoopGuardStage.NONE, round(guard, write("hello world"), ok("Wrote out.txt")))
        val steer = round(guard, write("hello world"), ok("Wrote out.txt"))
        assertStage(LoopGuardStage.STEER, steer)
        assertEquals(LoopGuardReason.EXACT_REPEAT, steer.reason)
        assertStage(LoopGuardStage.NONE, round(guard, write("hello brave world"), ok("Wrote out.txt")))
    }

    @Test fun newResultEachRoundIsProgress() {
        val guard = LoopGuard()
        val outputs = listOf(
            "Status file says the indexer is scanning the first source directory.",
            "Status file says the indexer is scanning the second source directory.",
            "Status file says the indexer is building the inverted token index.",
            "Status file says the indexer is writing the finished index to disk.",
            "Status file says the indexer completed and verified every entry.",
            "Status file says the indexer is idle and waiting for file changes.",
        )
        for (output in outputs) {
            assertStage(LoopGuardStage.NONE, round(guard, shell("cat status.txt"), ok(output)))
        }
    }

    @Test fun identicalUselessSuccessSteersAtSecondRepeat() {
        val guard = LoopGuard()
        val search = { call("search_files", "{\"query\":\"nonexistent_symbol_xyz\"}") }
        assertStage(LoopGuardStage.NONE, round(guard, search(), ok("No results found.")))
        val steer = round(guard, search(), ok("No results found."))
        assertStage(LoopGuardStage.STEER, steer)
        assertEquals(LoopGuardReason.USELESS_REPEAT, steer.reason)
        assertTrue(steer.note.contains("returned nothing usable"))
        // Ignoring the steer escalates like every other signal.
        assertStage(LoopGuardStage.ANSWER_ONLY, round(guard, search(), ok("No results found.")))
    }

    @Test fun uselessRepeatSurvivesSoftProgressBetweenRepeats() {
        val guard = LoopGuard()
        assertStage(LoopGuardStage.NONE, round(guard, read("missing.md"), ok("ok")))
        // A varied read with a new substantive result is soft progress and
        // clears the epoch, but must not launder the useless repeat.
        assertStage(LoopGuardStage.NONE, round(guard, read("other.md"), ok(fileBody)))
        val steer = round(guard, read("missing.md"), ok("ok"))
        assertStage(LoopGuardStage.STEER, steer)
        assertEquals(LoopGuardReason.USELESS_REPEAT, steer.reason)
    }

    @Test fun hardProgressClearsUselessRepeatCount() {
        val guard = LoopGuard()
        assertStage(LoopGuardStage.NONE, round(guard, read("generated.md"), ok("")))
        assertStage(LoopGuardStage.NONE, round(guard, call(
            "write_file", "{\"path\":\"generated.md\",\"content\":\"hello\"}",
        ), ok("Wrote generated.md")))
        // State changed, so re-checking is legitimate and starts fresh.
        assertStage(LoopGuardStage.NONE, round(guard, read("generated.md"), ok("")))
        assertStage(LoopGuardStage.STEER, round(guard, read("generated.md"), ok("")))
    }

    @Test fun dedupePointerSuccessCountsAsUseless() {
        val guard = LoopGuard()
        val note = "Deduped: this exact read_file call already ran in this turn " +
            "and no mutating call ran in between, so it was not re-run."
        assertStage(LoopGuardStage.NONE, round(guard, read("notes.md"), ok(fileBody)))
        assertStage(LoopGuardStage.NONE, round(guard, read("notes.md"), ok(note)))
        val steer = round(guard, read("notes.md"), ok(note))
        assertStage(LoopGuardStage.STEER, steer)
        assertEquals(LoopGuardReason.USELESS_REPEAT, steer.reason)
    }

    @Test fun refusalAndAlreadyLoadedNotesAreUselessNotProgress() {
        // Device turn: tool_search select:file_history repeated, each
        // success only saying the tool was already loaded, then the
        // dedupe loop-guard refusal. Both notes are long and new, so
        // they used to count as soft progress and reset strikes.
        val guard = LoopGuard()
        val loaded = "Loaded tools: file_history\nCall each loaded tool by its exact name. " +
            "- file_history: already loaded earlier in this conversation; use the schema from that result."
        val search = { call("tool_search", "{\"query\":\"select:file_history\"}") }
        val first = round(guard, search(), ok(loaded))
        assertStage(LoopGuardStage.NONE, first)
        assertEquals(0, first.epoch)
        val steer = round(guard, search(), ok(loaded))
        assertStage(LoopGuardStage.STEER, steer)
        assertEquals(LoopGuardReason.USELESS_REPEAT, steer.reason)

        val guard2 = LoopGuard()
        val refusal = "Loop guard: this exact tool_search call has now been requested " +
            "repeatedly in this turn. It was not re-run. The first result above is " +
            "unchanged because no mutating call ran in between. Stop repeating it."
        assertStage(LoopGuardStage.NONE, round(guard2, search(), ok(refusal)))
        val steer2 = round(guard2, search(), ok(refusal))
        assertStage(LoopGuardStage.STEER, steer2)
        assertEquals(LoopGuardReason.USELESS_REPEAT, steer2.reason)
    }

    @Test fun ignoredBreakerEscalatesAcrossSoftProgressAndTodoFlip() {
        // Device turn: file_info(pass-diag/counts.py) blocked three
        // times, interleaved with tool_search successes and todo
        // updates, escalation wording changing each attempt. Neither
        // soft progress nor a todo flip may launder the refusals.
        val guard = LoopGuard()
        val info = { call("file_info", "{\"path\":\"pass-diag/counts.py\"}") }
        val blocked = "Loop breaker: this exact file_info call already failed 2 times " +
            "(the target does not exist), so it was not run again."
        assertStage(LoopGuardStage.NONE, round(guard, info(), err(blocked)))
        assertStage(LoopGuardStage.NONE, round(guard, read("other.md"), ok(fileBody)))
        assertStage(LoopGuardStage.NONE, round(guard, todo("in_progress"),
            ok("Task list updated (0/1 completed, 1 open).")))
        val steer = round(guard, info(), err(blocked + " STOP: this is blocked attempt 2."))
        assertStage(LoopGuardStage.STEER, steer)
        assertEquals(LoopGuardReason.ERROR_THRASHING, steer.reason)
        assertStage(LoopGuardStage.ANSWER_ONLY,
            round(guard, info(), err(blocked + " HARD STOP: ignored 3 times.")))
        assertStage(LoopGuardStage.STOP,
            round(guard, info(), err(blocked + " HARD STOP: ignored 4 times.")))
    }

    @Test fun todoFlipDoesNotClearUselessRepeatCount() {
        val guard = LoopGuard()
        assertStage(LoopGuardStage.NONE, round(guard, read("missing.md"), ok("ok")))
        assertStage(LoopGuardStage.NONE, round(guard, todo("in_progress"),
            ok("Task list updated (0/1 completed, 1 open).")))
        val steer = round(guard, read("missing.md"), ok("ok"))
        assertStage(LoopGuardStage.STEER, steer)
        assertEquals(LoopGuardReason.USELESS_REPEAT, steer.reason)
    }

    @Test fun pollingWithChangingResultsIsExempt() {
        val guard = LoopGuard()
        val outputs = listOf(
            "[7] running (12s) gradle build compiling the alpha module sources",
            "[7] running (44s) gradle build compiling the beta module sources",
            "[7] running (81s) gradle build linking the gamma module outputs",
            "[7] running (130s) gradle build running the delta module tests",
            "[7] running (190s) gradle build packaging the epsilon release bundle",
            "[7] exited (240s) gradle build finished with every task successful",
        )
        for (output in outputs) {
            assertStage(LoopGuardStage.NONE, round(guard, call("bg_list", "{}"), ok(output)))
        }
    }

    @Test fun buildWaitPercentageMovementIsProgress() {
        val guard = LoopGuard()
        val outputs = listOf(
            "Workflow build in progress 10% elapsed 30s on the hosted runner",
            "Workflow build in progress 40% elapsed 90s on the hosted runner",
            "Workflow build in progress 80% elapsed 170s on the hosted runner",
            "Workflow build in progress 95% elapsed 230s on the hosted runner",
        )
        for (output in outputs) {
            assertStage(LoopGuardStage.NONE, round(guard, shell("gh run view 123"), ok(output)))
        }
    }

    @Test fun pollingUnchangedEventuallySteersThenStops() {
        val guard = LoopGuard()
        for (roundNumber in 1..7) {
            assertStage(
                LoopGuardStage.NONE,
                round(
                    guard,
                    call("bg_list", "{}"),
                    ok("[7] running (${roundNumber * 31}s) gradle build compiling module sources"),
                ),
            )
        }
        val verdict = round(
            guard,
            call("bg_list", "{}"),
            ok("[7] running (248s) gradle build compiling module sources"),
        )
        assertStage(LoopGuardStage.STEER, verdict)
        assertEquals(LoopGuardReason.POLLING_STAGNATION, verdict.reason)
        assertStage(
            LoopGuardStage.ANSWER_ONLY,
            round(guard, call("bg_list", "{}"), ok("[7] running (279s) gradle build compiling module sources")),
        )
        assertStage(
            LoopGuardStage.STOP,
            round(guard, call("bg_list", "{}"), ok("[7] running (310s) gradle build compiling module sources")),
        )
    }

    @Test fun bgListLongWaitIsNotPollingStagnation() {
        val guard = LoopGuard()
        for (roundNumber in 1..12) {
            assertStage(
                LoopGuardStage.NONE,
                round(
                    guard,
                    call("bg_list", "{\"id\":7,\"wait_seconds\":120}"),
                    ok("[waited 120s; still running] [7] running gradle build compiling module sources"),
                ),
            )
        }
    }

    @Test fun toolCallsAfterAnswerOnlyGoStraightToStop() {
        val guard = LoopGuard()
        repeat(3) { round(guard, read("notes.md"), ok(fileBody)) }
        assertStage(LoopGuardStage.ANSWER_ONLY, round(guard, read("notes.md"), ok(fileBody)))
        // Even a distinct edit is defiance once answer-only was issued.
        val edit = call("edit_file", "{\"path\":\"Main.kt\",\"old\":\"a\",\"new\":\"b\"}")
        val verdict = round(guard, edit, ok("Edited Main.kt"))
        assertStage(LoopGuardStage.STOP, verdict)
        assertEquals(LoopGuardReason.ANSWER_ONLY_IGNORED, verdict.reason)
    }

    @Test fun finalTodoWriteAfterAnswerOnlyIsAllowed() {
        val guard = LoopGuard()
        repeat(3) { round(guard, read("notes.md"), ok(fileBody)) }
        assertStage(LoopGuardStage.ANSWER_ONLY, round(guard, read("notes.md"), ok(fileBody)))
        val verdict = round(guard, todo("completed"), ok("Task list updated (1/1 completed)."))
        assertStage(LoopGuardStage.NONE, verdict)
    }

    @Test fun readOnlyNamesKeepUnknownReadsFromCountingAsMutations() {
        val output = "The lookup service returned the same cached record for every query."
        val declared = LoopGuard()
        var verdict: LoopGuardVerdict? = null
        for (query in listOf("alpha", "beta", "gamma")) {
            verdict = round(
                declared,
                call("custom_lookup", "{\"query\":\"$query\"}"),
                ok(output),
                readOnlyNames = setOf("custom_lookup"),
            )
        }
        assertStage(LoopGuardStage.STEER, verdict!!)
        assertEquals(LoopGuardReason.RESULT_STAGNATION, verdict.reason)

        // Undeclared, the same distinct calls look like distinct mutations.
        val undeclared = LoopGuard()
        for (query in listOf("alpha", "beta", "gamma")) {
            assertStage(
                LoopGuardStage.NONE,
                round(undeclared, call("custom_lookup", "{\"query\":\"$query\"}"), ok(output)),
            )
        }
    }

    @Test fun legitExplorationEditAndBuildNeverSteers() {
        val guard = LoopGuard()
        assertStage(LoopGuardStage.NONE, round(guard, read("Main.kt"), ok(
            "Main file declares the entry point and wires the parser into the engine.",
        )))
        assertStage(LoopGuardStage.NONE, round(guard, call(
            "grep", "{\"pattern\":\"parse\",\"path\":\"src\"}",
        ), ok("Parser matches appear in three files under the source directory tree.")))
        assertStage(LoopGuardStage.NONE, round(guard, call(
            "edit_file", "{\"path\":\"Main.kt\",\"old\":\"parse()\",\"new\":\"parseStrict()\"}",
        ), ok("Edited Main.kt")))
        assertStage(LoopGuardStage.NONE, round(guard, shell("./gradlew test"), ok(
            "BUILD SUCCESSFUL in 42s with every unit test passing cleanly today.",
        )))
        assertStage(LoopGuardStage.NONE, round(guard, todo("completed"), ok(
            "Task list updated (1/1 completed).",
        )))
    }

    @Test fun customThresholdsAndReset() {
        val guard = LoopGuard(LoopGuardConfig(exactRepeatThreshold = 2))
        assertStage(LoopGuardStage.NONE, round(guard, read("notes.md"), ok(fileBody)))
        assertStage(LoopGuardStage.STEER, round(guard, read("notes.md"), ok(fileBody)))
        guard.reset()
        val verdict = round(guard, read("notes.md"), ok(fileBody))
        assertStage(LoopGuardStage.NONE, verdict)
        assertEquals(0, verdict.strikes)
    }

    @Test fun parallelDuplicateCallsInOneRoundCount() {
        val guard = LoopGuard()
        val calls = listOf(shell("cat notes.md"), shell("cat notes.md"), shell("cat notes.md"))
        val verdict = guard.observeRound(
            calls = calls,
            results = calls.associate { it.id to ok(fileBody) },
        )
        // First result is new progress for the round, so the batch seeds the
        // epoch; one more identical round crosses the exact threshold.
        assertStage(LoopGuardStage.NONE, verdict)
        val next = round(guard, shell("cat notes.md"), ok(fileBody))
        assertStage(LoopGuardStage.STEER, next)
        assertEquals(LoopGuardReason.EXACT_REPEAT, next.reason)
    }

    @Test fun screenshotTodoShellTextCompositeBlocksAfterTwoCycles() {
        val guard = LoopGuard()
        fun cycle(): LoopGuardVerdict {
            val todoCall = todo("in_progress", "Fix Live Preview")
            val shellCall = shell("ls src && grep -n LivePreview src/Editor.kt | head -20")
            return guard.observeRound(
                text = "Looking at the results rather than relaunching the same check again.",
                calls = listOf(todoCall, shellCall),
                results = mapOf(
                    todoCall.id to ok("Updated task list (4/5 completed). Fix Live Preview in_progress."),
                    shellCall.id to ok("Editor.kt:42 LivePreview snippet unchanged"),
                ),
                readOnlyNames = setOf("shell"),
            )
        }
        assertStage(LoopGuardStage.NONE, cycle())
        val blocked = cycle()
        assertStage(LoopGuardStage.STEER, blocked)
        assertEquals(LoopGuardReason.CYCLE, blocked.reason)
        assertStage(LoopGuardStage.ANSWER_ONLY, cycle())
        assertStage(LoopGuardStage.STOP, cycle())
    }

    @Test fun todoOnlyRepeatedBlocksTodoWriteAfterTwoRounds() {
        val guard = LoopGuard()
        val updated = ok("Updated task list (4/5 completed).")
        assertStage(LoopGuardStage.NONE, round(guard, todo("in_progress", "Fix Live Preview"), updated,
            thinking = "Evaluating tool-call order, todo first."))
        val blocked = round(guard, todo("in_progress", "Fix Live Preview"), updated,
            thinking = "Breaking repeated todo_write loop.")
        assertStage(LoopGuardStage.STEER, blocked)
        assertEquals(LoopGuardReason.TODO_NO_PROGRESS, blocked.reason)
        assertTrue(blocked.blockTodoWrite)
        assertTrue(blocked.note.contains("todo_write is removed next round"))
        // Third unchanged todo-only attempt: tools removed, force final.
        assertStage(LoopGuardStage.ANSWER_ONLY, round(guard, todo("in_progress", "Fix Live Preview"), updated))
        // Persisting after answer-only stops the turn, bounded.
        assertStage(LoopGuardStage.STOP, round(guard, todo("in_progress", "Fix Live Preview"), updated))
    }

    @Test fun substantiveToolSameRoundResetsTodoOnlyCount() {
        val guard = LoopGuard()
        val updated = ok("Updated task list (4/5 completed).")
        assertStage(LoopGuardStage.NONE, round(guard, todo("in_progress", "Fix Live Preview"), updated))
        val todoCall = todo("in_progress", "Fix Live Preview")
        val readCall = read("src/Editor.kt")
        val verdict = guard.observeRound(
            calls = listOf(todoCall, readCall),
            results = mapOf(todoCall.id to updated, readCall.id to ok("new editor contents line 42")),
            readOnlyNames = setOf("read_file"),
        )
        assertStage(LoopGuardStage.NONE, verdict)
        assertFalse(verdict.blockTodoWrite)
    }

    @Test fun sleepPollingSteersAfterThreeRounds() {
        val guard = LoopGuard()
        val outputs = listOf(
            "sweep output file is still missing after the first wait period",
            "sweep output file is still missing after the second wait period",
            "sweep output file is still missing after the third wait period",
        )
        var verdict: LoopGuardVerdict? = null
        for (output in outputs) {
            verdict = round(guard, shell("sleep 30; test -f sweep.json && cat sweep.json"), ok(output))
        }
        assertStage(LoopGuardStage.STEER, verdict!!)
        assertEquals(LoopGuardReason.SLEEP_POLLING, verdict.reason)
        assertTrue(verdict.note.contains("shell_background"))
    }

    @Test fun oneLongSleepSteersByCumulativeSeconds() {
        val guard = LoopGuard()
        val verdict = round(
            guard,
            shell("sleep 180; cat sweep.json"),
            ok("sweep output appeared after the long silent wait finished"),
        )
        assertStage(LoopGuardStage.STEER, verdict)
        assertEquals(LoopGuardReason.SLEEP_POLLING, verdict.reason)
    }

    @Test fun secondTimeoutSteers() {
        val guard = LoopGuard()
        val first = round(
            guard, shell("./sweep.sh --whole-note"),
            err("[hang guard: killed after no output and no CPU progress for 90s]"),
        )
        assertStage(LoopGuardStage.NONE, first)
        val second = round(
            guard, shell("./sweep.sh --whole-note --retry"),
            err("[killed after 180s timeout; output below is what was written before the kill]"),
        )
        assertStage(LoopGuardStage.STEER, second)
        assertEquals(LoopGuardReason.TIMEOUT_REPEAT, second.reason)
    }

    @Test fun variedReadsWithoutHardProgressCheckpointAtThreshold() {
        val guard = LoopGuard(
            LoopGuardConfig(noProgressRoundThreshold = 5, noProgressGraceRounds = 3),
        )
        val outputs = listOf(
            "Alpha module describes its parser entry points and error handling.",
            "Beta module describes its renderer entry points and frame timing.",
            "Gamma module describes its storage entry points and migration path.",
            "Delta module describes its network entry points and retry policy.",
            "Epsilon module describes its plugin entry points and sandbox rules.",
        )
        var verdict: LoopGuardVerdict? = null
        for ((index, output) in outputs.withIndex()) {
            verdict = round(guard, read("module$index.md"), ok(output))
            if (index < 4) assertStage(LoopGuardStage.NONE, verdict)
        }
        assertStage(LoopGuardStage.STEER, verdict!!)
        assertEquals(LoopGuardReason.NO_PROGRESS_ROUNDS, verdict.reason)

        // A todo change is hard progress and resets the checkpoint clock.
        assertStage(LoopGuardStage.NONE, round(guard, todo("in_progress"), ok("Task list updated.")))
        assertStage(LoopGuardStage.NONE, round(guard, read("zeta.md"), ok(
            "Zeta module describes its update entry points and release checks.",
        )))
    }

    private fun ask(question: String) = call(
        "ask_user",
        "{\"question\":${jsonString(question)},\"options\":[\"Apply\",\"Not now\"]}",
    )

    private fun autoAnswered(answer: String) = ok(QuestionAutoContinue.toolResult(answer))

    @Test fun repeatedAutoAnsweredQuestionsSteerThenAnswerOnlyThenStop() {
        // Reworded asks with fresh-looking auto-answers: neither exact
        // repeat nor result stagnation can see this loop, and the
        // auto-answer must not count as progress that resets strikes.
        val guard = LoopGuard()
        assertStage(LoopGuardStage.NONE,
            round(guard, ask("Apply the first set of rules?"), autoAnswered("Apply")))
        // A varied read between asks is soft progress; it must not
        // launder the count.
        assertStage(LoopGuardStage.NONE,
            round(guard, read("notes.md"), ok(fileBody)))
        val steer = round(guard, ask("Apply the second set of rules?"), autoAnswered("Apply"))
        assertStage(LoopGuardStage.STEER, steer)
        assertEquals(LoopGuardReason.QUESTION_AUTO_CONTINUE, steer.reason)
        val answerOnly = round(guard, ask("Apply the third set of rules?"), autoAnswered("Apply"))
        assertStage(LoopGuardStage.ANSWER_ONLY, answerOnly)
        // ask_user after answer-only defies it like any other tool.
        assertStage(LoopGuardStage.STOP,
            round(guard, ask("Apply the fourth set of rules?"), autoAnswered("Apply")))
    }

    @Test fun aDistinctMutationBetweenAutoAnsweredQuestionsClearsTheCount() {
        val guard = LoopGuard()
        assertStage(LoopGuardStage.NONE,
            round(guard, ask("Apply the first set of rules?"), autoAnswered("Apply")))
        assertStage(LoopGuardStage.NONE,
            round(guard, shell("mkdir -p build/output"), ok("created build/output directory")))
        assertStage(LoopGuardStage.NONE,
            round(guard, ask("Apply the second set of rules?"), autoAnswered("Apply")))
        val steer = round(guard, ask("Apply the third set of rules?"), autoAnswered("Apply"))
        assertStage(LoopGuardStage.STEER, steer)
        assertEquals(LoopGuardReason.QUESTION_AUTO_CONTINUE, steer.reason)
    }

    @Test fun aTodoFlipDoesNotLaunderAutoAnsweredQuestions() {
        val guard = LoopGuard()
        assertStage(LoopGuardStage.NONE,
            round(guard, ask("Apply the first set of rules?"), autoAnswered("Apply")))
        assertStage(LoopGuardStage.NONE, round(guard, todo("in_progress"), ok("todo updated")))
        val steer = round(guard, ask("Apply the second set of rules?"), autoAnswered("Apply"))
        assertStage(LoopGuardStage.STEER, steer)
        assertEquals(LoopGuardReason.QUESTION_AUTO_CONTINUE, steer.reason)
    }

    @Test fun questionsAPersonAnsweredNeverCountTowardTheCap() {
        val guard = LoopGuard()
        for ((question, answer) in listOf(
            "Which library?" to "Room", "Which layout?" to "Grid", "Which name?" to "Atlas")) {
            assertStage(LoopGuardStage.NONE, round(guard, ask(question),
                ok(QuestionAutoContinue.answeredToolResult(answer))))
        }
    }

    // -- Hypothesis-thrash research escalation gate (v161) --

    private fun edit(path: String, content: String) = call(
        "edit_file",
        "{\"path\":${jsonString(path)},\"old_string\":${jsonString("old $content")}," +
            "\"new_string\":${jsonString("new $content")}}",
    )

    private fun verifyShell(command: String) = shell(command)

    @Test fun twoFailedHypothesesOnSameTargetFireResearchSteer() {
        val guard = LoopGuard()
        assertStage(LoopGuardStage.NONE,
            round(guard, edit("src/Renderer.kt", "a"), ok("edited Renderer a")))
        assertStage(LoopGuardStage.NONE,
            round(guard, verifyShell("grep -n clip src/Renderer.kt"),
                err("line 171 offset 31.8px still clipped, verification failed")))
        assertStage(LoopGuardStage.NONE,
            round(guard, edit("src/Renderer.kt", "b"), ok("edited Renderer b")))
        // Shifting line numbers/offsets must not fork the counter.
        val steer = round(guard, verifyShell("grep -n caption src/Renderer.kt"),
            err("line 204 offset 12.1px still clipped, verification failed"))
        assertStage(LoopGuardStage.STEER, steer)
        assertEquals(LoopGuardReason.HYPOTHESIS_THRASH, steer.reason)
        assertTrue(steer.note.contains("web_search"))
        assertTrue(steer.note.contains("web_fetch"))
        assertTrue(steer.note.contains("no source found"))
        assertTrue(steer.note.contains("cite"))
        assertEquals(1, guard.hypothesisSteerCount)
    }

    @Test fun differentTargetsDoNotAccumulateThrash() {
        val guard = LoopGuard()
        round(guard, edit("src/Alpha.kt", "a"), ok("edited Alpha"))
        round(guard, verifyShell("grep -n x src/Alpha.kt"), err("still failing alpha"))
        round(guard, edit("src/Beta.kt", "b"), ok("edited Beta"))
        val verdict = round(guard, verifyShell("grep -n y src/Beta.kt"), err("still failing beta"))
        assertFalse(verdict.reason == LoopGuardReason.HYPOTHESIS_THRASH)
    }

    @Test fun verifiedFixClearsThrashStrikes() {
        val guard = LoopGuard()
        round(guard, edit("src/Renderer.kt", "a"), ok("edited a"))
        round(guard, verifyShell("grep -n clip src/Renderer.kt"), err("still clipped"))
        round(guard, edit("src/Renderer.kt", "b"), ok("edited b"))
        round(guard, verifyShell("grep -n caption src/Renderer.kt"),
            ok("caption verified fixed, now matches reading view"))
        round(guard, edit("src/Renderer.kt", "c"), ok("edited c"))
        val verdict = round(guard, verifyShell("grep -n clip2 src/Renderer.kt"),
            err("still clipped again"))
        assertFalse(verdict.reason == LoopGuardReason.HYPOTHESIS_THRASH)
    }

    @Test fun threeEditsSameTargetWithoutVerifiedFixSteer() {
        val guard = LoopGuard()
        round(guard, edit("src/Renderer.kt", "a"), ok("edited a"))
        round(guard, edit("src/Renderer.kt", "b"), ok("edited b"))
        val steer = round(guard, edit("src/Renderer.kt", "c"), ok("edited c"))
        assertStage(LoopGuardStage.STEER, steer)
        assertEquals(LoopGuardReason.HYPOTHESIS_THRASH, steer.reason)
    }

    @Test fun thirdPartyTargetSteersAfterFirstFailedHypothesis() {
        val guard = LoopGuard()
        round(guard, edit("ZNotes/.obsidian/snippets/pure-black-red.css", "a"), ok("edited css a"))
        val steer = round(guard, call("read_screen", "{}"),
            ok("screenshot shows caption still clipped under the embed"))
        assertStage(LoopGuardStage.STEER, steer)
        assertEquals(LoopGuardReason.HYPOTHESIS_THRASH, steer.reason)
    }

    @Test fun researchCompletionCapsSteerAtOncePerKey() {
        val guard = LoopGuard()
        round(guard, edit("src/Renderer.kt", "a"), ok("edited a"))
        round(guard, verifyShell("grep -n clip src/Renderer.kt"), err("still clipped"))
        round(guard, edit("src/Renderer.kt", "b"), ok("edited b"))
        val steer = round(guard, verifyShell("grep -n caption src/Renderer.kt"),
            err("still clipped"))
        assertEquals(LoopGuardReason.HYPOTHESIS_THRASH, steer.reason)
        // Real research runs and finds nothing usable: accepted, and
        // the same key never re-steers this turn.
        round(guard, call("web_search", "{\"query\":\"renderer clip known issue\"}"),
            ok("search results with no usable solution for this clip"))
        round(guard, call("web_fetch", "{\"url\":\"https://example.com/docs\"}"),
            ok("fetched docs page, nothing usable, no source found"))
        round(guard, edit("src/Renderer.kt", "c"), ok("edited c"))
        round(guard, verifyShell("grep -n clip3 src/Renderer.kt"), err("still clipped"))
        round(guard, edit("src/Renderer.kt", "d"), ok("edited d"))
        val verdict = round(guard, verifyShell("grep -n clip4 src/Renderer.kt"),
            err("still clipped"))
        assertFalse(verdict.reason == LoopGuardReason.HYPOTHESIS_THRASH)
        assertEquals(1, guard.hypothesisSteerCount)
    }

    @Test fun trivialLocalScriptBugsDoNotFireResearchSteer() {
        val guard = LoopGuard()
        round(guard, edit("tools/parse.py", "a"), ok("edited parse a"))
        round(guard, shell("python3 tools/parse.py"),
            err("SyntaxError: invalid syntax at line 4"))
        round(guard, edit("tools/parse.py", "b"), ok("edited parse b"))
        round(guard, shell("python3 tools/parse.py --verbose"),
            err("NameError: name 'rows' is not defined"))
        round(guard, edit("tools/parse.py", "c"), ok("edited parse c"))
        val verdict = round(guard, shell("python3 tools/parse.py --all"),
            err("AttributeError: 'NoneType' object has no attribute 'strip'"))
        assertFalse(verdict.reason == LoopGuardReason.HYPOTHESIS_THRASH)
        assertEquals(0, guard.hypothesisSteerCount)
    }

    @Test fun identicalRepeatEditIsNotNewHypothesis() {
        val guard = LoopGuard()
        round(guard, edit("src/Renderer.kt", "a"), ok("edited a"))
        round(guard, edit("src/Renderer.kt", "a"), ok("edited a again"))
        val verdict = round(guard, edit("src/Renderer.kt", "a"), ok("edited a thrice"))
        assertFalse(verdict.reason == LoopGuardReason.HYPOTHESIS_THRASH)
        round(guard, edit("src/Renderer.kt", "b"), ok("edited b"))
        val steer = round(guard, edit("src/Renderer.kt", "c"), ok("edited c"))
        assertEquals(LoopGuardReason.HYPOTHESIS_THRASH, steer.reason)
    }

    @Test fun neutralDiagnosticDoesNotResetThrashStrikes() {
        val guard = LoopGuard()
        round(guard, edit("src/Renderer.kt", "a"), ok("edited a"))
        round(guard, verifyShell("grep -n clip src/Renderer.kt"), err("still clipped"))
        round(guard, edit("src/Renderer.kt", "b"), ok("edited b"))
        // Neutral diagnostic data: no success, no failure marker.
        round(guard, verifyShell("grep -n width src/Renderer.kt"),
            ok("width 411.429 offset 31.8"))
        val steer = round(guard, edit("src/Renderer.kt", "c"), ok("edited c"))
        assertEquals(LoopGuardReason.HYPOTHESIS_THRASH, steer.reason)
    }

    @Test fun researchCompletionScopedPerKeyAndRequiresOk() {
        val guard = LoopGuard()
        // Steer target A (2 failed hypotheses).
        round(guard, edit("src/Alpha.kt", "a"), ok("edited Alpha a"))
        round(guard, verifyShell("grep -n x src/Alpha.kt"), err("still failing alpha"))
        round(guard, edit("src/Alpha.kt", "b"), ok("edited Alpha b"))
        assertEquals(LoopGuardReason.HYPOTHESIS_THRASH,
            round(guard, verifyShell("grep -n y src/Alpha.kt"),
                err("still failing alpha")).reason)
        // Steer target B (third-party, 1 failed hypothesis).
        round(guard, edit("ZNotes/.obsidian/snippets/x.css", "a"), ok("edited css"))
        assertEquals(LoopGuardReason.HYPOTHESIS_THRASH,
            round(guard, call("read_screen", "{}"),
                ok("caption still clipped")).reason)
        // Failed fetch completes nothing.
        round(guard, call("web_search", "{\"query\":\"alpha clip\"}"),
            ok("search results"))
        round(guard, call("web_fetch", "{\"url\":\"https://example.com/a\"}"),
            err("fetch failed"))
        assertEquals(0, guard.hypothesisResearchCompletedCount)
        // Successful fetch completes exactly one key, not both.
        round(guard, call("web_fetch", "{\"url\":\"https://example.com/a\"}"),
            ok("fetched source page"))
        assertEquals(1, guard.hypothesisResearchCompletedCount)
        // Second research round completes the second key.
        round(guard, call("web_search", "{\"query\":\"css clip\"}"),
            ok("search results"))
        round(guard, call("web_fetch", "{\"url\":\"https://example.com/b\"}"),
            ok("fetched source page"))
        assertEquals(2, guard.hypothesisResearchCompletedCount)
    }

    @Test fun thirdPartyMarkerInContentOnlyDoesNotTriggerOneFail() {
        val guard = LoopGuard()
        round(guard, edit("src/Notes.kt", "obsidian snippet codemirror"), ok("edited notes"))
        val verdict = round(guard, verifyShell("grep -n x src/Notes.kt"),
            err("still failing notes"))
        assertFalse(verdict.reason == LoopGuardReason.HYPOTHESIS_THRASH)
    }
}
