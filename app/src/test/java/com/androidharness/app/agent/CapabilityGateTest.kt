package com.androidharness.app.agent

import com.androidharness.app.data.CapabilityMode
import com.androidharness.app.tools.Tool
import com.androidharness.app.tools.ToolContext
import com.androidharness.app.tools.ToolResult
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilityGateTest {
    private fun tool(name: String, readOnly: Boolean) = object : Tool {
        override val name = name
        override val description = "test"
        override val parametersSchema = JsonObject(emptyMap())
        override val isReadOnly = readOnly
        override suspend fun execute(args: JsonObject, ctx: ToolContext) = ToolResult(true, "ok")
    }
    private val args = JsonObject(emptyMap())

    @Test fun capabilityTiersBlockWritesAtExecutionOnly() {
        assertNull(CapabilityGate.refusal(CapabilityMode.READ_ONLY, AgentMode.ACT, tool("read_file", true), args))
        assertNotNull(CapabilityGate.refusal(CapabilityMode.READ_ONLY, AgentMode.ACT, tool("write_file", false), args))
        assertNull(CapabilityGate.refusal(CapabilityMode.WORKSPACE_WRITE, AgentMode.ACT, tool("write_file", false), args))
        assertNotNull(CapabilityGate.refusal(CapabilityMode.WORKSPACE_WRITE, AgentMode.ACT, tool("shell", false), args))
        assertNull(CapabilityGate.refusal(CapabilityMode.FULL, AgentMode.ACT, tool("shell", false), args))
        // Dynamic/opaque tools default-deny below Full even if flagged read-only.
        assertEquals(CapabilityMode.FULL, CapabilityGate.requiredTier(tool("mcp__x__y", true), args))
        // Side-effecting read-only-flagged tools are not ReadOnly tier.
        assertEquals(CapabilityMode.WORKSPACE_WRITE, CapabilityGate.requiredTier(tool("create_artifact", true), args))
        assertEquals(CapabilityMode.FULL, CapabilityGate.requiredTier(tool("app_settings_change", false), args))
    }

    @Test fun planModeIsReadOnlyTierRegardlessOfCapability() {
        val refusal = CapabilityGate.refusal(CapabilityMode.FULL, AgentMode.PLAN, tool("write_file", false), args)
        assertNotNull(refusal)
        assertEquals("plan_mode", refusal!!.code)
        assertTrue(refusal.text.contains("approving the plan switches to Act"))
        // No settings/plugins exemption in Plan.
        assertNotNull(CapabilityGate.refusal(CapabilityMode.FULL, AgentMode.PLAN, tool("app_settings_change", false), args))
        assertNull(CapabilityGate.refusal(CapabilityMode.FULL, AgentMode.PLAN, tool("read_file", true), args))
    }

    @Test fun capabilityRefusalNamesExactSwitch() {
        val refusal = CapabilityGate.refusal(CapabilityMode.READ_ONLY, AgentMode.ACT, tool("shell", false), args)!!
        assertEquals("capability_mode", refusal.code)
        assertTrue(refusal.text.contains("Settings > Agent"))
        assertEquals(CapabilityMode.FULL, CapabilityMode.fromStored(null))
        assertEquals(CapabilityMode.FULL, CapabilityMode.fromStored("bogus"))
    }
}
