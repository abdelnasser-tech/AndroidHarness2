package com.androidharness.app.ui.chat

import com.androidharness.app.llm.ProviderConfig
import com.androidharness.app.llm.ProviderType
import com.androidharness.app.ui.chat.components.pickerVisibleProviders
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelPickerFilterTest {
    private fun provider(id: String) =
        ProviderConfig(id, id, ProviderType.OPENAI_COMPAT, "https://example.invalid/v1", "default")

    private val providers = listOf(provider("meta"), provider("other"), provider("third"))

    @Test fun restrictedProviderIsHiddenEntirely() {
        // user_blocked restricts the key, not one model: the picker
        // must not offer the provider back at all, or picking a
        // sibling model just re-enters the append/resume gate loop.
        assertEquals(listOf("other", "third"),
            pickerVisibleProviders(providers, "meta").map { it.id })
    }

    @Test fun onlyRestrictedProviderLeavesNothingToPick() {
        // The sheet then shows its add-a-provider empty state instead
        // of a model that can only earn another refusal.
        assertEquals(emptyList<String>(),
            pickerVisibleProviders(listOf(provider("meta")), "meta").map { it.id })
    }

    @Test fun noExclusionKeepsEveryProvider() {
        assertEquals(providers, pickerVisibleProviders(providers, null))
        assertEquals(providers, pickerVisibleProviders(providers, " "))
        assertEquals(providers, pickerVisibleProviders(providers, "missing"))
    }
}
