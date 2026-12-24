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

    @Test fun legacyCacheKeySharesSlotPerHeadWithinWireCap() {
        val session = "123e4567-e89b-12d3-a456-426614174000"
        val head = "0123abcdef456789"
        val key = SubagentPrefix.legacyCacheKey(session, head)!!
        // Identical head shares one slot across spawns (the round-12
        // hybrid unshard); the suffix keeps legacy traffic off the
        // parent's own slot, and only the first 12 hex chars ride.
        assertEquals("$session:subagent:0123abcdef45", key)
        assertTrue(key != session)
        assertTrue(key.length <= 64)
        // A different head (action vs read-only prefix) is a different
        // slot; a blank or non-hex head still shares the plain slot
        // instead of minting per-spawn keys.
        assertTrue(SubagentPrefix.legacyCacheKey(session, "fedcba9876543210") != key)
        assertEquals("$session:subagent", SubagentPrefix.legacyCacheKey(session, ""))
        assertEquals("$session:subagent", SubagentPrefix.legacyCacheKey(session, "zzzz!"))
        // A parent key at or past the cap must not truncate the suffix
        // away into the parent slot or collide distinct heads.
        val longParent = "s".repeat(80)
        val a = SubagentPrefix.legacyCacheKey(longParent, head)!!
        val b = SubagentPrefix.legacyCacheKey(longParent, "fedcba9876543210")!!
        assertEquals(64, a.length)
        assertTrue(a != b)
        assertTrue(a.endsWith(":subagent:0123abcdef45"))
        // Deterministic across iterations; no parent, no key (the
        // derived identity downstream is already shared per head).
        assertEquals(a, SubagentPrefix.legacyCacheKey(longParent, head))
        assertNull(SubagentPrefix.legacyCacheKey(null, head))
        assertNull(SubagentPrefix.legacyCacheKey("  ", head))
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
