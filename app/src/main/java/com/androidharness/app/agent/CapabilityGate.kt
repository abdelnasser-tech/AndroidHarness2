package com.androidharness.app.agent

import com.androidharness.app.data.CapabilityMode
import com.androidharness.app.tools.Tool
import kotlinx.serialization.json.JsonObject

/**
 * Capability / plan execution gate (Operit2 borrow, cache-safe form).
 *
 * This is plan_mode_tool_filter as execution blocking, NOT schema
 * filtering: frozen tool schemas, order, descriptions and the system
 * prompt are never mutated. A refusal is an ordinary append-only tool
 * result at the history tail. Default FULL preserves legacy behavior.
 */
internal object CapabilityGate {
    data class Refusal(val text: String, val code: String, val nextAction: String)

    /** Mutation confined to the selected workspace / session state. */
    private val workspaceWriteTools = setOf(
        "write_file", "edit_file", "multi_edit", "apply_patch", "create_dir",
        "delete_file", "move_file", "file_restore", "memory_write",
        "git_commit", "git_checkout", "git_branch_manage",
        "create_artifact", "codegraph_sync", "todo_write", "lsp",
    )

    /** Declared read-only but side-effecting / global: never workspace tier. */
    private val fullDespiteReadOnlyFlag = setOf(
        "subagent_stop", "remember", "skill_manage",
        "app_settings_change", "app_plugins",
    )

    fun requiredTier(tool: Tool, args: JsonObject): CapabilityMode = when {
        // task/ask_user are intercepted by the guard; the child inherits
        // this run's capability and action children are capped there.
        tool.name == "task" || tool.name == "ask_user" -> CapabilityMode.READ_ONLY
        tool.name in workspaceWriteTools -> CapabilityMode.WORKSPACE_WRITE
        tool.name in fullDespiteReadOnlyFlag -> CapabilityMode.FULL
        // Dynamic names are default-deny: MCP/Jadx/opaque execution is Full
        // even if a server marks itself read-only.
        tool.name.startsWith("mcp__") || tool.name.startsWith("jadx_") -> CapabilityMode.FULL
        tool.isReadOnlyCall(args) -> CapabilityMode.READ_ONLY
        else -> CapabilityMode.FULL
    }

    fun effectiveTier(capability: CapabilityMode, agentMode: AgentMode): CapabilityMode =
        if (agentMode == AgentMode.PLAN) CapabilityMode.READ_ONLY else capability

    fun refusal(
        capability: CapabilityMode,
        agentMode: AgentMode,
        tool: Tool,
        args: JsonObject,
    ): Refusal? {
        val required = requiredTier(tool, args)
        val effective = effectiveTier(capability, agentMode)
        if (required.ordinal <= effective.ordinal) return null
        return if (agentMode == AgentMode.PLAN) Refusal(
            "Plan mode is active: ${tool.name} was rejected. Writes and execution are not allowed in Plan mode. " +
                "Finish your turn and present your plan for user approval; approving the plan switches to Act mode.",
            "plan_mode", "present the plan and wait for user approval",
        ) else Refusal(
            "Capability mode ${effective.name} blocks ${tool.name}: it requires ${required.name}. " +
                "Do not retry it in this mode. Use a ${effective.name} tool, or tell the user to raise " +
                "Capability mode in Settings > Agent if this action is needed.",
            "capability_mode", "use an allowed tool or ask the user to raise Capability mode in Settings > Agent",
        )
    }
}
