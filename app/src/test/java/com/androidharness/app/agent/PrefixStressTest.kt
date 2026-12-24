package com.androidharness.app.agent

import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.ImageData
import com.androidharness.app.core.ImageRef
import com.androidharness.app.core.Role
import com.androidharness.app.data.AppSettings
import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderType
import com.androidharness.app.llm.ToolSchema
import com.androidharness.app.tools.ImageInspectionDelivery
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cache prefix stress: one warm session hit with every volatile surface
 * in randomized combination, asserting after every step that the sent
 * prefix (frozen system + attached tool schemas + non-ephemeral
 * history) only ever extends by appending. A single mutated byte early
 * in the prefix re-bills the whole history uncached, so each surface is
 * exercised repeatedly and interleaved, not once in isolation:
 *
 * (a) worldbook rename/edit, (b) plugin enable/disable mid-chat,
 * (c) settings toggles, (d) tool-schema pending-fold queue,
 * (e) restart reload from persisted snapshot, (f) image attach mid-run,
 * (g) steering injection, (h) subagent aside, (i) keepalive ping
 * construction, (k) synthetic ask_user vanilla strings plus the
 * continuation-marker tool result, (l) template-version bump across
 * an app update, and (j) compaction fold then append (separate test:
 * the fold is the one intentional rewrite, after which stability
 * must hold again with pending schemas adopted).
 */
class PrefixStressTest {

    private fun schema(name: String, description: String = "Does $name things.") =
        ToolSchema(name, description, JsonObject(emptyMap()))

    // Deferrable schemas are huge so the catalog defers instead of
    // attaching in full (same shape as ToolSchemaSnapshotTest).
    private fun candidates(pluginOn: Boolean, shellDescription: String) = buildList {
        add(schema("read_file"))
        add(schema("shell", shellDescription))
        add(schema("git_diff", "Diff. " + "x".repeat(50_000)))
        if (pluginOn) add(schema("plugin_tool", "Plugin. " + "y".repeat(50_000)))
    }

    private fun inputs(
        worldBookHash: String,
        bodiesHash: String,
        skills: List<String>,
        cavemanInstalled: Boolean,
        settingsHash: String,
        templateVersion: String = "stress-1",
    ) = SystemKeyInputs(
        isChat = false,
        cavemanInstalled = cavemanInstalled, cavemanIntensity = "OFF",
        cavemanWenyan = false, pinnedInstructions = "",
        enabledSkillNames = skills, skillCatalogHash = "catalog-$skills",
        projectConfigHash = "config-$pluginMarker", repoMapEnabled = true,
        memoryAllowed = true, workspaceDisplayPath = "/ws",
        searchDepth = "AUTO", imageFrequency = "DEFAULT",
        conversationHash = "conv", settingsHash = settingsHash,
        agentContextEnabled = true, worldBookSystemHash = worldBookHash,
        bodiesHash = bodiesHash, templateVersion = templateVersion,
    )

    private var pluginMarker = 0

    private fun headBytes(system: String, attached: List<ToolSchema>): ByteArray =
        buildString {
            append(system).append('\n')
            attached.forEach {
                append(it.name).append('|').append(it.description).append('|')
                    .append(it.parametersJson.toString()).append('\n')
            }
        }.toByteArray(Charsets.UTF_8)

    private fun historyBytes(history: List<ChatMessage>): ByteArray =
        buildString {
            history.filterNot { it.ephemeral }.forEach { msg ->
                append(msg.role.name).append('|').append(msg.text).append('|')
                    .append(msg.images.joinToString(",") { img -> img.name })
                // Tool-call argument bytes are sent history too; a
                // synthetic call changing shape rewrites from its
                // anchor on, so they belong in the prefix assertion.
                msg.toolCalls.forEach {
                    append('|').append(it.name).append(':').append(it.argumentsJson)
                }
                append('\n')
            }
        }.toByteArray(Charsets.UTF_8)

    @Test
    fun `randomized volatile surfaces never mutate the warm prefix`() = runBlocking {
        val dir = Files.createTempDirectory("prefix-stress").toFile()
        val systemDir = File(dir, "frozen-system")
        val toolDir = File(dir, "tool-schemas")
        var frozen = FrozenSystemCache(systemDir)
        var toolStore = ToolSchemaSnapshotStore(toolDir)
        val session = "stress-session"
        val random = Random(42)

        var worldBookHash = "wb-0"
        var bodiesHash = "bodies-0"
        var skills = listOf("alpha")
        var cavemanInstalled = false
        var pluginOn = false
        var shellDescription = "Run a shell command."
        var settings = AppSettings()
        var templateVersion = "stress-1"
        val history = mutableListOf(
            ChatMessage(Role.USER, "Fix the parser.", id = "m1"),
            ChatMessage(Role.ASSISTANT, "Reading it now.", id = "m2"),
        )
        var builds = 0
        var step = 0
        var firstPin: String? = null

        suspend fun currentPrefix(): ByteArray {
            val prefixSettings = PrefixSettings.from(settings)
            val system = frozen.getOrBuild(
                session,
                inputs(
                    worldBookHash, bodiesHash, skills, cavemanInstalled,
                    FrozenSystemCache.sha256(prefixSettings.hashInput()),
                    templateVersion,
                ),
            ) { builds++; "STRESS SYSTEM v$builds\nstable instructions" }
            val resolved = toolStore.resolve(
                session, chat = false,
                candidates = candidates(pluginOn, shellDescription),
                loaded = emptyList(), searchLoaded = emptyList(),
                deferEnabled = true,
            )
            return headBytes(system, resolved.attached) + historyBytes(history)
        }

        var previous = currentPrefix()
        assertEquals(1, builds)
        val surfacesHit = mutableSetOf<Char>()

        repeat(300) {
            step++
            // First twelve steps force each surface once; the rest fuzz.
            when (if (step <= 12) step - 1 else random.nextInt(13)) {
                0 -> { // (a) worldbook rename/edit + ephemeral pin rename
                    surfacesHit += 'a'
                    worldBookHash = "wb-$step"
                    bodiesHash = "bodies-$step"
                    val pinned = frozen.pinText(
                        session, "ephemeral-wb", "## Renamed Heading $step\nbody $step",
                    )
                    if (firstPin == null) firstPin = pinned
                    assertEquals(
                        "ephemeral pin mutated at step $step", firstPin, pinned,
                    )
                }
                1 -> { // (b) plugin enable/disable mid-chat
                    surfacesHit += 'b'
                    pluginOn = !pluginOn
                    pluginMarker++
                    skills = if (pluginOn) listOf("alpha", "plugin-skill") else listOf("alpha")
                    cavemanInstalled = pluginOn
                }
                2 -> { // (c) settings toggles that must not move the prefix
                    surfacesHit += 'c'
                    val before = PrefixSettings.from(settings)
                    settings = settings.copy(
                        subagentsEnabled = !settings.subagentsEnabled,
                        storageAccessCards = !settings.storageAccessCards,
                        autoContinueQuestions = !settings.autoContinueQuestions,
                        deferTools = !settings.deferTools,
                    )
                    val after = PrefixSettings.from(settings)
                    assertEquals(
                        "non-byte settings changed the frozen hash at step $step",
                        before.hashInput(), after.hashInput(),
                    )
                    // Mid-run snapshot pins prefix fields against live writes.
                    val pinnedSettings = before.applyTo(settings)
                    assertEquals(before.subagentsEnabled, pinnedSettings.subagentsEnabled)
                    assertEquals(before.deferTools, pinnedSettings.deferTools)
                }
                3 -> { // (d) live schema change queues for fold, never attaches
                    surfacesHit += 'd'
                    shellDescription = "Run a shell command. Revision $step."
                    val resolved = toolStore.resolve(
                        session, chat = false,
                        candidates = candidates(pluginOn, shellDescription),
                        loaded = emptyList(), searchLoaded = emptyList(),
                        deferEnabled = true,
                    )
                    assertTrue(
                        "changed schema not pending at step $step",
                        "shell" in resolved.pendingSchemaChanges,
                    )
                    assertEquals(
                        "attached shell schema mutated at step $step",
                        "Run a shell command.",
                        resolved.attached.first { it.name == "shell" }.description,
                    )
                }
                4 -> { // (e) restart: fresh instances, same disk snapshots
                    surfacesHit += 'e'
                    frozen = FrozenSystemCache(systemDir)
                    toolStore = ToolSchemaSnapshotStore(toolDir)
                }
                5 -> { // (f) image attach mid-run appends; delivery bytes freeze
                    surfacesHit += 'f'
                    history += ChatMessage(
                        Role.USER, "Look at this screenshot.", id = "img-$step",
                        images = listOf(ImageRef("shot-$step.png", "image/png")),
                    )
                    val envelope = """{"image_attached":true,"attached_image":{"bytes":123},"attached_bytes":123}""" +
                        "\n[took 1.2s]"
                    val toolMsg = ChatMessage(
                        Role.TOOL, envelope, toolName = "view_chat_image", id = "tool-$step",
                    )
                    val updated = ImageInspectionDelivery.update(
                        toolMsg, listOf(ImageData("image/png", "AAAA")),
                    )
                    assertEquals(
                        "image delivery rewrote sent bytes at step $step",
                        envelope, updated.text,
                    )
                    history += updated
                }
                6 -> { // (g) steering injection appends, wrap is idempotent
                    surfacesHit += 'g'
                    val steer = ChatMessage(
                        Role.USER, "Also check the tests.",
                        id = Steering.messageId("p$step"),
                    )
                    val forModel = Steering.forModel(steer)
                    assertEquals(forModel, Steering.forModel(forModel))
                    history += forModel
                }
                7 -> { // (h) subagent aside reuses head verbatim
                    surfacesHit += 'h'
                    val resolved = toolStore.resolve(
                        session, chat = false,
                        candidates = candidates(pluginOn, shellDescription),
                        loaded = emptyList(), searchLoaded = emptyList(),
                        deferEnabled = true,
                    )
                    val system = frozen.getOrBuild(
                        session,
                        inputs(
                            worldBookHash, bodiesHash, skills, cavemanInstalled,
                            FrozenSystemCache.sha256(
                                PrefixSettings.from(settings).hashInput(),
                            ),
                            templateVersion,
                        ),
                    ) { builds++; "REBUILT - must not serve" }
                    val context = SubagentPrefixContext(
                        systemPrompt = system, tools = resolved.attached,
                        providerId = "main", providerType = ProviderType.OPENAI_COMPAT.name,
                        baseUrl = "https://main.example/v1", model = "model-a",
                        eligible = true,
                    )
                    val config = ProviderConfig(
                        "main", "Main", ProviderType.OPENAI_COMPAT,
                        "https://main.example/v1", "model-a",
                    )
                    assertTrue(context.reusableFor(config))
                    assertEquals(system, context.systemPrompt)
                    assertEquals(resolved.attached, context.tools)
                    // Parallel asides share bytes until the task itself.
                    val first = SubagentPrefix.firstUserMessage(false, "Task one", "env")
                    val second = SubagentPrefix.firstUserMessage(false, "Task two", "env")
                    val shared = first.commonPrefixWith(second)
                    assertTrue(shared.endsWith("Delegated task:\nTask "))
                }
                8 -> { // (i) keepalive ping = main prefix + ephemeral tail only
                    surfacesHit += 'i'
                    val ping = cacheKeepaliveMessages(history, history)
                    assertEquals(history.filterNot { it.ephemeral }, ping.dropLast(1))
                    assertTrue(ping.last().ephemeral)
                }
                9 -> { // (k) synthetic ask_user: vanilla strings, marker appends
                    surfacesHit += 'k'
                    val parsed = BoundedChoiceGuard.parse(
                        "Which scope should I take at step $step?\n" +
                            "1. Apply the narrow fix only, regenerate, and re-apply. " +
                            "Everything else stays untouched. Reversible: yes. (recommended)\n" +
                            "2. Apply the narrow fix and also suspend the related packages " +
                            "while locked so they unsuspend on unlock.\n" +
                            "3. Leave everything unchanged.\n" +
                            "Reply with a number, the option text, or your own answer.",
                    )
                    assertTrue("synthetic choice did not parse at step $step", parsed != null)
                    val call = BoundedChoiceGuard.syntheticCall(parsed!!, "ask-user-$step")
                    // History must teach vanilla strings, never rich
                    // {label, description, recommended} objects.
                    assertTrue(
                        "synthetic call emitted rich objects at step $step",
                        !call.argumentsJson.contains("\"label\"") &&
                            !call.argumentsJson.contains("\"description\""),
                    )
                    assertTrue(call.argumentsJson.contains("Reversible: yes"))
                    history += ChatMessage(
                        Role.ASSISTANT, "", id = "ask-call-$step",
                        toolCalls = listOf(call),
                    )
                    val result = if (step % 2 == 0) {
                        QuestionAutoContinue.answeredToolResult("Leave everything unchanged.")
                    } else {
                        QuestionAutoContinue.toolResult("Leave everything unchanged.")
                    }
                    assertTrue(result.endsWith(QuestionAutoContinue.CONTINUATION_MARKER))
                    history += ChatMessage(
                        Role.TOOL, result, toolName = "ask_user", id = "ask-result-$step",
                    )
                }
                10 -> { // (l) app update: template bump defers, bytes exact
                    surfacesHit += 'l'
                    templateVersion = "stress-${1 + step}"
                }
                11 -> { // candidate permutation/duplication never reorders
                    surfacesHit += 'l'
                    val normal = toolStore.resolve(
                        session, chat = false,
                        candidates = candidates(pluginOn, shellDescription),
                        loaded = emptyList(), searchLoaded = emptyList(),
                        deferEnabled = true,
                    )
                    val permuted = toolStore.resolve(
                        session, chat = false,
                        candidates = candidates(pluginOn, shellDescription)
                            .reversed().let { it + it },
                        loaded = emptyList(), searchLoaded = emptyList(),
                        deferEnabled = true,
                    )
                    assertEquals(
                        "candidate order mutated attached schemas at step $step",
                        normal.attached, permuted.attached,
                    )
                }
                else -> { // ordinary append: turn growth extends the tail
                    history += ChatMessage(
                        if (step % 2 == 0) Role.USER else Role.ASSISTANT,
                        "Turn $step.", id = "turn-$step",
                    )
                }
            }
            val current = currentPrefix()
            assertTrue(
                "prefix mutated at step $step (builds=$builds)",
                current.size >= previous.size &&
                    current.copyOf(previous.size).contentEquals(previous),
            )
            previous = current
        }
        assertEquals("every surface must be exercised", "abcdefghikl".toSet(), surfacesHit)
        assertEquals("frozen system rebuilt mid-session", 1, builds)
    }

    @Test
    fun `compaction fold adopts pending schemas once then stability holds`() = runBlocking {
        val dir = Files.createTempDirectory("prefix-stress-fold").toFile()
        val frozen = FrozenSystemCache(File(dir, "frozen-system"))
        val toolStore = ToolSchemaSnapshotStore(File(dir, "tool-schemas"))
        val session = "fold-session"
        var builds = 0
        val systemInputs = inputs("wb-1", "bodies-1", listOf("alpha"), false, "settings")
        val system = frozen.getOrBuild(session, systemInputs) {
            builds++; "FOLD SYSTEM\nstable"
        }
        val before = toolStore.resolve(
            session, chat = false,
            candidates = candidates(pluginOn = false, shellDescription = "Old shell."),
            loaded = emptyList(), searchLoaded = emptyList(), deferEnabled = true,
        )
        assertEquals("Old shell.", before.attached.first { it.name == "shell" }.description)

        // Live schema changes: pending only, attached bytes frozen.
        val pending = toolStore.resolve(
            session, chat = false,
            candidates = candidates(pluginOn = false, shellDescription = "New shell."),
            loaded = emptyList(), searchLoaded = emptyList(), deferEnabled = true,
        )
        assertEquals(before.attached, pending.attached)
        assertTrue("shell" in pending.pendingSchemaChanges)

        // The fold: history rewrites once (summary head + retained tail),
        // pending schemas adopt, frozen system does NOT rebuild.
        val foldedHistory = listOf(
            ContextHygiene.summaryMessage("Earlier work summarized."),
            ChatMessage(Role.USER, "Continue.", id = "after-fold"),
        )
        val adopted = toolStore.adoptAtFold(
            session, chat = false,
            candidates = candidates(pluginOn = false, shellDescription = "New shell."),
            loaded = emptyList(), searchLoaded = emptyList(), deferEnabled = true,
        )
        assertEquals("New shell.", adopted.attached.first { it.name == "shell" }.description)
        assertTrue(adopted.pendingSchemaChanges.isEmpty())
        val systemAfterFold = frozen.getOrBuild(
            session, inputs("wb-2", "bodies-2", listOf("alpha", "beta"), true, "settings"),
        ) { builds++; "REBUILT AT FOLD - must not serve" }
        assertEquals(system, systemAfterFold)
        assertEquals(1, builds)

        // After the fold, appends extend only; further live changes pend.
        var previous = headBytes(systemAfterFold, adopted.attached) +
            historyBytes(foldedHistory)
        val history = foldedHistory.toMutableList()
        repeat(20) { i ->
            history += ChatMessage(Role.USER, "Post-fold turn $i.", id = "pf-$i")
            val resolved = toolStore.resolve(
                session, chat = false,
                candidates = candidates(
                    pluginOn = i % 2 == 0,
                    shellDescription = "New shell. Revision $i.",
                ),
                loaded = emptyList(), searchLoaded = emptyList(), deferEnabled = true,
            )
            val current = headBytes(systemAfterFold, resolved.attached) +
                historyBytes(history)
            assertTrue(
                "post-fold prefix mutated at $i",
                current.size >= previous.size &&
                    current.copyOf(previous.size).contentEquals(previous),
            )
            previous = current
        }
    }
}
