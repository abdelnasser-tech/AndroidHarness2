package com.androidharness.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source pin for the provider-wiring god-object slice: the
 * keys/safety-secret, provider-statics, and deploy-listener init
 * clusters live in ProviderWiring.kt as AppContainer extensions, the
 * container keeps the same init positions and only delegates, and
 * the behavior-bearing literals moved verbatim — no init-order,
 * prompt, tool, schema, settings, or cache-prefix change may ride
 * along with the extraction. The safety secret install in
 * particular must stay right after keys exist, before any provider
 * can run.
 */
class ProviderWiringExtractionTest {
    private fun source(name: String): String =
        File("src/main/java/com/androidharness/app/$name").readText()

    @Test
    fun containerDelegatesAtSameInitPositions() {
        val app = source("HarnessApp.kt")
        assertTrue(app.contains("init { installKeysAndSafetySecret() }"))
        assertTrue(app.contains("init { installProviderStatics() }"))
        assertTrue(app.contains("init { installDeployListener() }"))
        assertEquals(1, Regex("installKeysAndSafetySecret\\(\\)").findAll(app).count())
        assertEquals(1, Regex("installProviderStatics\\(\\)").findAll(app).count())
        assertEquals(1, Regex("installDeployListener\\(\\)").findAll(app).count())
        // The clusters themselves left the container.
        assertFalse(app.contains("ProviderNetwork.settings"))
        assertFalse(app.contains("installSafetySecret"))
        assertFalse(app.contains("RotatingKeyProvider.pools"))
        assertFalse(app.contains("ProviderFactory"))
        assertFalse(app.contains("deployStateListener"))
        assertFalse(app.contains("ensureShellDeploy"))
        // Keys delegate stays right after keys, before settings;
        // provider delegate stays after providers, before
        // screenshotPolicy/db; deploy delegate stays after
        // deployScope, before updates.
        val keysDelegate = app.indexOf("init { installKeysAndSafetySecret() }")
        assertTrue(keysDelegate > app.indexOf("val keys = KeyStoreManager(appContext)"))
        assertTrue(keysDelegate < app.indexOf("val settings = SettingsRepository(appContext)"))
        val providerDelegate = app.indexOf("init { installProviderStatics() }")
        assertTrue(providerDelegate > app.indexOf("val providers: ProviderRepository"))
        assertTrue(providerDelegate < app.indexOf("val screenshotPolicy"))
        val deployDelegate = app.indexOf("init { installDeployListener() }")
        assertTrue(deployDelegate > app.indexOf("val deployScope"))
        assertTrue(deployDelegate < app.indexOf("val updates ="))
    }

    @Test
    fun keysAndSafetySecretAreVerbatimAndInOrder() {
        val moved = source("ProviderWiring.kt")
        assertTrue(moved.contains("internal fun AppContainer.installKeysAndSafetySecret() {"))
        val order = listOf(
            "com.androidharness.app.llm.ProviderNetwork.settings = keys::providerProxy",
            "runCatching {",
            "com.androidharness.app.llm.PromptCachePolicy.installSafetySecret(keys.safetyInstallSecret())",
        )
        val positions = order.map { moved.indexOf(it) }
        assertTrue(positions.all { it >= 0 })
        assertEquals(positions.sorted(), positions)
    }

    @Test
    fun providerStaticsAreVerbatimAndInOrder() {
        val moved = source("ProviderWiring.kt")
        assertTrue(moved.contains("internal fun AppContainer.installProviderStatics() {"))
        val order = listOf(
            "com.androidharness.app.llm.RotatingKeyProvider.pools = providers::controls",
            "ProviderFactory.chatGptProvider = com.androidharness.app.chatgpt.ChatGptProvider(chatGpt::accessToken,",
            "com.androidharness.app.llm.ModelCatalog.chatGptModels = { chatGpt.refreshModels(it) }",
            "ProviderFactory.localProvider = com.androidharness.app.local.LocalModelProvider(localModels) {",
            "settings.settings.first().localModelAgentContext",
        )
        val positions = order.map { moved.indexOf(it) }
        assertTrue(positions.all { it >= 0 })
        assertEquals(positions.sorted(), positions)
    }

    @Test
    fun deployListenerIsVerbatimAndInOrder() {
        val moved = source("ProviderWiring.kt")
        assertTrue(moved.contains("internal fun AppContainer.installDeployListener() {"))
        assertEquals(1, Regex("deployScope\\.launch").findAll(moved).count())
        val order = listOf(
            "linuxEnv.deployStateListener = {",
            "shizuku.invalidateDeployState()",
            "com.androidharness.app.data.env.ShizukuState.GRANTED",
            "deployScope.launch {",
            "runCatching { linuxEnv.ensureShellDeploy(shizuku) }",
            "if (it is CancellationException) throw it",
            "\"background shell-tier deploy failed\"",
            "BackgroundWork.record(\"deploy\", it)",
        )
        val positions = order.map { moved.indexOf(it) }
        assertTrue(positions.all { it >= 0 })
        assertEquals(positions.sorted(), positions)
    }
}
