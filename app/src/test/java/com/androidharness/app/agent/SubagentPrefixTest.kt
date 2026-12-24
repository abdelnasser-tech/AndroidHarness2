package com.androidharness.app.agent

import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderHeader
import com.androidharness.app.llm.ProviderType
import com.androidharness.app.llm.ToolSchema
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentPrefixTest {
    private val main = ProviderConfig("main", "Main", ProviderType.OPENAI_COMPAT, "https://main.example/v1", "model-a")
    private val tools = listOf(ToolSchema("read_file", "Read", JsonObject(emptyMap())))

    private fun prefix(eligible: Boolean = true) = SubagentPrefixContext(
        systemPrompt = "MAIN SYSTEM",
        tools = tools,
        providerId = main.id,
        providerType = main.type.name,
        baseUrl = main.baseUrl,
        model = main.model,
        eligible = eligible,
    )

    @Test fun reuseOnlyForSameProviderEndpointAndModel() {
        assertTrue(prefix().reusableFor(main))
        assertFalse(prefix().reusableFor(main.copy(model = "model-b")))
        assertFalse(prefix().reusableFor(main.copy(id = "other")))
        assertFalse(prefix().reusableFor(main.copy(baseUrl = "https://other.example/v1")))
        assertFalse(prefix().reusableFor(main.copy(type = ProviderType.ANTHROPIC)))
        assertFalse(prefix(eligible = false).reusableFor(main))
    }

    @Test fun reuseRequiresSameCustomHeaders() {
        val tenant = listOf(ProviderHeader("x-tenant", "alpha"))
        val captured = SubagentPrefixContext(
            systemPrompt = "MAIN SYSTEM", tools = tools,
            providerId = main.id, providerType = main.type.name,
            baseUrl = main.baseUrl, model = main.model, eligible = true,
            headersFingerprint = SubagentPrefix.headersFingerprint(tenant),
        )
        assertTrue(captured.reusableFor(main.copy(headers = tenant)))
        // Name case and order are not identity; the value is.
        assertTrue(captured.reusableFor(main.copy(
            headers = listOf(ProviderHeader(" X-Tenant ", "alpha")))))
        assertFalse(captured.reusableFor(main.copy(
            headers = listOf(ProviderHeader("x-tenant", "beta")))))
        assertFalse(captured.reusableFor(main))
        assertFalse(prefix().reusableFor(main.copy(headers = tenant)))
        // Disabled headers never reach the wire, so they are not identity.
        assertEquals("", SubagentPrefix.headersFingerprint(
            listOf(ProviderHeader("x-tenant", "alpha", enabled = false))))
        assertEquals("", SubagentPrefix.headersFingerprint(emptyList()))
    }

    @Test fun legacyCacheKeyShardSurvivesWireCap() {
        val session = "123e4567-e89b-12d3-a456-426614174000"
        val key = SubagentPrefix.legacyCacheKey(session, "call-1")!!
        assertTrue(key.startsWith("$session:subagent:"))
        assertTrue(key.length <= 64)
        // A parent key at or past the cap used to truncate the shard
        // away, unsharding every parallel spawn onto one slot.
        val longParent = "s".repeat(80)
        val a = SubagentPrefix.legacyCacheKey(longParent, "call-1")!!
        val b = SubagentPrefix.legacyCacheKey(longParent, "call-2")!!
        assertEquals(64, a.length)
        assertTrue(a != b)
        assertTrue(a.contains(":subagent:"))
        // Same spawn, same key across iterations; no parent, no key.
        assertEquals(a, SubagentPrefix.legacyCacheKey(longParent, "call-1"))
        assertNull(SubagentPrefix.legacyCacheKey(null, "call-1"))
        assertNull(SubagentPrefix.legacyCacheKey("  ", "call-1"))
    }

    @Test fun firstUserMessageCarriesRoleGateEnvironmentThenTask() {
        val message = SubagentPrefix.firstUserMessage(
            actionTools = false,
            prompt = "Find the config sources.",
            environment = "\n## Live environment\nWorkspace: demo\n",
        )
        assertTrue(message.startsWith("You are a read-only research subagent"))
        assertTrue(message.contains("task, subagent_status, subagent_wait, subagent_stop, ask_user, remember"))
        assertTrue(message.contains("rejected at execution"))
        // Shared role and environment precede the task so parallel
        // subagents share those bytes and diverge only at the task.
        assertTrue(message.indexOf("Live environment") < message.indexOf("Delegated task:"))
        assertTrue(message.endsWith("Delegated task:\nFind the config sources."))
    }

    @Test fun actionRoleAllowsEditsButKeepsGate() {
        val message = SubagentPrefix.firstUserMessage(true, "Fix it.", "env")
        assertTrue(message.startsWith("You are a coding subagent"))
        assertTrue(message.contains("may edit files"))
        assertTrue(message.contains("todo_write are rejected"))
    }

    @Test fun forbiddenToolsRefusedInBothModes() {
        for (name in listOf("task", "ask_user", "remember", "todo_write", "subagent_wait", "subagent_stop", "subagent_status")) {
            assertNotNull(name, SubagentPrefix.refusal(name, isReadOnly = true, actionTools = true, storageCards = true))
            assertNotNull(name, SubagentPrefix.refusal(name, isReadOnly = true, actionTools = false, storageCards = true))
            assertTrue(SubagentPrefix.isForbidden(name))
        }
    }

    @Test fun readOnlyGateRefusesMutatingToolsOnly() {
        assertNotNull(SubagentPrefix.refusal("write_file", isReadOnly = false, actionTools = false, storageCards = true))
        assertNull(SubagentPrefix.refusal("read_file", isReadOnly = true, actionTools = false, storageCards = true))
        assertNull(SubagentPrefix.refusal("write_file", isReadOnly = false, actionTools = true, storageCards = true))
    }

    @Test fun storageCardGateFollowsSettings() {
        assertNotNull(SubagentPrefix.refusal(
            "request_storage_access", isReadOnly = true, actionTools = false, storageCards = false))
        assertNull(SubagentPrefix.refusal(
            "request_storage_access", isReadOnly = true, actionTools = false, storageCards = true))
    }

    @Test fun parallelFirstMessagesShareHeadBeforeTask() {
        val a = SubagentPrefix.firstUserMessage(false, "Task A", "env")
        val b = SubagentPrefix.firstUserMessage(false, "Task B", "env")
        assertEquals(a.substringBefore("Delegated task:"), b.substringBefore("Delegated task:"))
    }
}
