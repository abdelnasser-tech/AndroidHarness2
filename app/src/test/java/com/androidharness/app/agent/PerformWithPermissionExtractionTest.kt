package com.androidharness.app.agent

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the performWithPermission extraction: the approval /
 * execution core lives in ToolExecutionGuard behind the PerformHost seam,
 * AgentEngine only delegates with its own members as providers, and the
 * approval branch order plus behavior-bearing literals moved verbatim —
 * no approval, containment, checkpoint, or subagent semantics change may
 * ride along with the extraction.
 */
class PerformWithPermissionExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/agent/$name").readText()

    @Test
    fun engineDelegatesWithOwnMembersAsHost() {
        val engine = source("AgentEngine.kt")
        assertTrue(engine.contains("ToolExecutionGuard.performWithPermission("))
        assertTrue(engine.contains("performHost(), hookedCall, mode, sessionAllowedTools"))
        for (wiring in listOf(
            "cavemanSettings = cavemanSettings",
            "configuredSubagent = configuredSubagent",
            "prepareGitHub = prepareGitHub",
            "deviceAccess = deviceAccess",
            "linuxEnv = linuxEnv",
            "checkpointer = checkpointer",
            "activitySink = { activityEventSink }",
            "askUserDumpRejections = askUserDumpRejections",
            "subagentsOffMessage = SUBAGENTS_OFF_MESSAGE",
        )) {
            assertTrue(wiring, engine.contains(wiring))
        }
        // The approval core itself no longer lives in the engine.
        assertFalse(engine.contains("The user denied permission to run"))
        assertFalse(engine.contains("Plugin hook asks for approval"))
        assertEquals(1, Regex("performWithPermission\\(").findAll(engine).count())
    }

    @Test
    fun approvalBranchOrderIsUnchanged() {
        val guard = source("ToolExecutionGuard.kt")
        val branches = listOf(
            "hookAsk != null && !isPkgInstall",
            "configPermission == \"ask\"",
            "tool is com.androidharness.app.tools.AppSettingsChangeTool",
            "tool is com.androidharness.app.tools.AppPluginsTool",
            "call.name in com.androidharness.app.tools.ReminderTools.confirmed",
            "tool is com.androidharness.app.tools.AutomationCreateTool",
            "isPkgInstall && !InstallApproval.required(mode) -> true",
            "isPkgInstall -> {",
            "mode == PermissionMode.FULL_ACCESS -> true",
            "hookAllow -> true",
            "grantKey in sessionAllowedTools",
            "mode == PermissionMode.FULL_AUTO -> true",
            "call.name == \"remember\" -> true",
            "mode == PermissionMode.CONFIRM_RISKY && tool.isReadOnlyCall(parsedArgs) -> true",
        )
        val positions = branches.map { guard.indexOf(it) }
        assertTrue("every approval branch present", positions.all { it >= 0 })
        assertEquals("approval branches keep their exact order",
            positions.sorted(), positions)
        // Denial is a refusal result, never an execution.
        assertTrue(guard.contains(
            "return ToolResult(false, \"The user denied permission to run \${call.name}.\")"))
    }

    @Test
    fun grantsCheckpointsAndSubagentsMovedVerbatim() {
        val guard = source("ToolExecutionGuard.kt")
        for (literal in listOf(
            // Exact grants: workspace-bound key, shell grant fallback only
            // when the tool has no grant key of its own.
            "route.binding?.let { \"workspace:\${it.id}:\$baseGrantKey\" } ?: baseGrantKey",
            "com.androidharness.app.tools.ShellPolicy.isGranted(call.name, command, sessionAllowedTools, shellAccessArg, shellCwdArg)",
            "mode != PermissionMode.FULL_ACCESS",
            "com.androidharness.app.tools.ShellPolicy.denyReason(",
            // Hook ask/allow and permission-hook flow.
            "\"Plugin hook asks for approval (\${hookAsk.take(300)})",
            "HookEvents.PERMISSION",
            "HookEvents.NOTIFICATION",
            // Checkpoints: snapshot before, save after, non-cancellable.
            "host.checkpointer.snapshot(sessionId, turnId, checkpointWorkspace, route.path(path))",
            "host.checkpointer.saveVersion(sessionId, checkpointWorkspace, route.path(path), \"after \${call.name}\"",
            "kotlinx.coroutines.NonCancellable",
            // SubagentRuns foreground/background preserved.
            "runs.background(run, kotlin.coroutines.coroutineContext, execute)",
            "return runs.foreground(run, emitEvent, execute)",
            "!background && agentMode == AgentMode.ACT && capability != CapabilityMode.READ_ONLY && host.cavemanSettings().subagentFullAccess)",
            // Phone-control gate keys.
            "\"\$PHONE_CONTROL_KEY\$PHONE_CONTROL_ONCE\$sessionId\"",
            // ask_user report-dump hard stop state stays engine-owned.
            "host.askUserDumpRejections[dumpKey]",
        )) {
            assertTrue(literal, guard.contains(literal))
        }
    }
}
