package com.androidharness.app

import com.androidharness.app.llm.ProviderFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * God-object slice: the provider static wiring, deploy listener, and
 * keys/safety-secret init clusters extracted verbatim from
 * AppContainer. The container keeps each init position and only
 * delegates, so installation order is identical: proxy + safety
 * secret right after keys exist (before any provider can run),
 * provider statics right after providers/chatGpt/localModels exist,
 * deploy listener right after linuxEnv/shizuku exist. Every lambda
 * captures the container and resolves the same members at call time
 * as before. No prompt, tool, schema, settings, or cache-prefix
 * change; the safety secret value and its install timing are
 * untouched.
 */

internal fun AppContainer.installKeysAndSafetySecret() =
    StartupDeferral.timed("installKeysAndSafetySecret") { installKeysAndSafetySecretTimed() }

private fun AppContainer.installKeysAndSafetySecretTimed() {
    com.androidharness.app.llm.ProviderNetwork.settings = keys::providerProxy
    // Stable per-install Meta safety_identifier, installed before any
    // provider can run. A keystore failure must not crash startup; the
    // policy fallback covers that process and the next launch retries.
    runCatching {
        com.androidharness.app.llm.PromptCachePolicy.installSafetySecret(keys.safetyInstallSecret())
    }
}

internal fun AppContainer.installProviderStatics() {
    com.androidharness.app.llm.RotatingKeyProvider.pools = providers::controls
    ProviderFactory.chatGptProvider = com.androidharness.app.chatgpt.ChatGptProvider(chatGpt::accessToken,
        modelEntry = { id, model -> chatGpt.state.value.accounts.firstOrNull { it.providerId == id }?.models?.firstOrNull { it.id == model } })
    com.androidharness.app.llm.ModelCatalog.chatGptModels = { chatGpt.refreshModels(it) }
    ProviderFactory.localProvider = com.androidharness.app.local.LocalModelProvider(localModels) {
        settings.settings.first().localModelAgentContext
    }
}

internal fun AppContainer.installDeployListener() {
    // Package-set changes must invalidate the deployed-copy cache, or the
    // privileged tier keeps serving the old toolchain until a restart.
    // The new package set is also re-staged and deployed right away, in the
    // background, so the work overlaps the model's next turn instead of
    // stalling the first privileged shell command after an install.
    linuxEnv.deployStateListener = {
        shizuku.invalidateDeployState()
        if (shizuku.state.value == com.androidharness.app.data.env.ShizukuState.GRANTED &&
            shizuku.serviceState.value.isReady
        ) {
            deployScope.launch {
                runCatching { linuxEnv.ensureShellDeploy(shizuku) }
                    .onFailure {
                        if (it is CancellationException) throw it
                        android.util.Log.e("HarnessApp", "background shell-tier deploy failed", it)
                        BackgroundWork.record("deploy", it)
                    }
            }
        }
    }
}
