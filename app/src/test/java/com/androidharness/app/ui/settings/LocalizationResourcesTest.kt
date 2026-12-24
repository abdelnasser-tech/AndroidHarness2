package com.androidharness.app.ui.settings

import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

class LocalizationResourcesTest {
    private fun strings(locale: String): Map<String, String> = buildMap {
        File("src/main/res/$locale").listFiles().orEmpty().filter { it.extension == "xml" }.forEach { file ->
            val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
                .getElementsByTagName("string")
            for (index in 0 until nodes.length) {
                val node = nodes.item(index) as Element
                if (node.getAttribute("translatable") == "false") continue
                val name = node.getAttribute("name")
                assertFalse("Duplicate resource $name", containsKey(name))
                put(name, node.textContent)
            }
        }
    }

    @Test fun chineseCoversEveryTranslatableUiString() {
        assertEquals(strings("values").keys, strings("values-zh-rCN").keys)
    }

    @Test fun translatedTemplatesKeepValidArgumentTypesAndFormatSuccessfully() {
        val english = strings("values")
        val chinese = strings("values-zh-rCN")
        val argument = Regex("%(\\d+)\\$([-+ #0,(]*\\d*(?:\\.\\d+)?[sdf])")
        english.forEach { (name, format) ->
            val expected = argument.findAll(format).associate { it.groupValues[1].toInt() to it.groupValues[2].last() }
            val translated = chinese.getValue(name)
            argument.findAll(translated).forEach {
                assertEquals("Unexpected format argument in $name", expected[it.groupValues[1].toInt()], it.groupValues[2].last())
            }
            if (expected.isNotEmpty()) {
                val args = Array<Any>(expected.keys.max()) { index ->
                    when (expected[index + 1]) { 'd' -> 2; 'f' -> 2.5; else -> "sample" }
                }
                String.format(Locale.ENGLISH, format, *args)
                String.format(Locale.SIMPLIFIED_CHINESE, translated, *args)
            }
        }
    }
    @Test fun russianCoversEveryTranslatableUiString() {
        assertEquals(strings("values").keys, strings("values-ru").keys)
    }

    @Test fun russianTemplatesPreserveValuesWithoutEnglishGrammarSuffixes() {
        val english = strings("values")
        val russian = strings("values-ru")
        // These arguments contain English words (file/files, reference/references) or the suffix s.
        // Russian supplies its own grammar; every count and user value is still required.
        val grammarOnly = mapOf("ui_in" to setOf(2, 4), "ui_use_workspace" to setOf(2),
            "ui_updated" to setOf(2), "ui_replace_in" to setOf(2),
            "ui_renamed_in_review_the_open_drafts_and" to setOf(2), "ui_rename_in" to setOf(2))
        val argument = Regex("%(\\d+)\\$([-+ #0,(]*\\d*(?:\\.\\d+)?[sdf])")
        english.forEach { (name, format) ->
            val expected = argument.findAll(format).associate { it.groupValues[1].toInt() to it.groupValues[2].last() }
            val translated = russian.getValue(name)
            val actual = argument.findAll(translated).associate { it.groupValues[1].toInt() to it.groupValues[2].last() }
            assertEquals("Format arguments in $name", expected.filterKeys { it !in grammarOnly[name].orEmpty() }, actual)
            if (expected.isNotEmpty()) {
                val args = Array<Any>(expected.keys.max()) { index ->
                    when (expected[index + 1]) { 'd' -> 21; 'f' -> 2.5; else -> "sample" }
                }
                String.format(Locale.forLanguageTag("ru"), translated, *args)
            }
        }
    }

    @Test fun russianPluralsCoverEveryCountResourceAndRussianForms() {
        fun plurals(locale: String): Map<String, Map<String, String>> = buildMap {
            File("src/main/res/$locale").listFiles().orEmpty().filter { it.extension == "xml" }.forEach { file ->
                val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("plurals")
                for (index in 0 until nodes.length) {
                    val node = nodes.item(index) as Element
                    val items = node.getElementsByTagName("item")
                    put(node.getAttribute("name"), (0 until items.length).associate { item ->
                        val entry = items.item(item) as Element
                        entry.getAttribute("quantity") to entry.textContent
                    })
                }
            }
        }
        val english = plurals("values")
        val russian = plurals("values-ru")
        assertEquals(english.keys, russian.keys)
        russian.forEach { (name, forms) ->
            assertEquals(name, setOf("one", "few", "many", "other"), forms.keys)
            forms.values.forEach { form ->
                assertTrue(name, form.contains("%1\$d"))
                String.format(Locale.forLanguageTag("ru"), form, 21, "workspace")
            }
        }
    }

    @Test fun indonesianCoversEveryTranslatableUiString() {
        assertEquals(strings("values").keys, strings("values-in").keys)
    }

    @Test fun indonesianTemplatesPreserveValuesWithoutEnglishGrammarSuffixes() {
        val english = strings("values")
        val indonesian = strings("values-in")
        // These arguments contain English words (file/files, reference/references) or the suffix s.
        // Indonesian supplies its own grammar; every count and user value is still required.
        val grammarOnly = mapOf("ui_in" to setOf(2, 4), "ui_use_workspace" to setOf(2),
            "ui_updated" to setOf(2), "ui_replace_in" to setOf(2),
            "ui_renamed_in_review_the_open_drafts_and" to setOf(2), "ui_rename_in" to setOf(2))
        val argument = Regex("%(\\d+)\\$([-+ #0,(]*\\d*(?:\\.\\d+)?[sdf])")
        english.forEach { (name, format) ->
            val expected = argument.findAll(format).associate { it.groupValues[1].toInt() to it.groupValues[2].last() }
            val translated = indonesian.getValue(name)
            val actual = argument.findAll(translated).associate { it.groupValues[1].toInt() to it.groupValues[2].last() }
            assertEquals("Format arguments in $name", expected.filterKeys { it !in grammarOnly[name].orEmpty() }, actual)
            if (expected.isNotEmpty()) {
                val args = Array<Any>(expected.keys.max()) { index ->
                    when (expected[index + 1]) { 'd' -> 21; 'f' -> 2.5; else -> "sample" }
                }
                String.format(Locale.forLanguageTag("id"), translated, *args)
            }
        }
    }

    @Test fun indonesianPluralsCoverEveryCountResourceAndIndonesianForms() {
        fun plurals(locale: String): Map<String, Map<String, String>> = buildMap {
            File("src/main/res/$locale").listFiles().orEmpty().filter { it.extension == "xml" }.forEach { file ->
                val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("plurals")
                for (index in 0 until nodes.length) {
                    val node = nodes.item(index) as Element
                    val items = node.getElementsByTagName("item")
                    put(node.getAttribute("name"), (0 until items.length).associate { item ->
                        val entry = items.item(item) as Element
                        entry.getAttribute("quantity") to entry.textContent
                    })
                }
            }
        }
        val english = plurals("values")
        val indonesian = plurals("values-in")
        assertEquals(english.keys, indonesian.keys)
        indonesian.forEach { (name, forms) ->
            assertEquals(name, setOf("other"), forms.keys)
            forms.values.forEach { form ->
                assertTrue(name, form.contains("%1\$d"))
                String.format(Locale.forLanguageTag("id"), form, 21, "workspace")
            }
        }
    }

    @Test fun arabicCoversEveryTranslatableUiString() {
        assertEquals(strings("values").keys, strings("values-ar").keys)
    }

    @Test fun arabicTemplatesPreserveValuesWithoutEnglishGrammarSuffixes() {
        val english = strings("values")
        val arabic = strings("values-ar")
        // These arguments contain English words (file/files, reference/references) or the suffix s.
        // Arabic supplies its own grammar; every count and user value is still required.
        val grammarOnly = mapOf("ui_in" to setOf(2, 4), "ui_use_workspace" to setOf(2),
            "ui_updated" to setOf(2), "ui_replace_in" to setOf(2),
            "ui_renamed_in_review_the_open_drafts_and" to setOf(2), "ui_rename_in" to setOf(2))
        val argument = Regex("%(\\d+)\\$([-+ #0,(]*\\d*(?:\\.\\d+)?[sdf])")
        english.forEach { (name, format) ->
            val expected = argument.findAll(format).associate { it.groupValues[1].toInt() to it.groupValues[2].last() }
            val translated = arabic.getValue(name)
            val actual = argument.findAll(translated).associate { it.groupValues[1].toInt() to it.groupValues[2].last() }
            assertEquals("Format arguments in $name", expected.filterKeys { it !in grammarOnly[name].orEmpty() }, actual)
            if (expected.isNotEmpty()) {
                val args = Array<Any>(expected.keys.max()) { index ->
                    when (expected[index + 1]) { 'd' -> 21; 'f' -> 2.5; else -> "sample" }
                }
                String.format(Locale.forLanguageTag("ar"), translated, *args)
            }
        }
    }

    @Test fun arabicPluralsCoverEveryCountResourceAndArabicForms() {
        fun plurals(locale: String): Map<String, Map<String, String>> = buildMap {
            File("src/main/res/$locale").listFiles().orEmpty().filter { it.extension == "xml" }.forEach { file ->
                val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("plurals")
                for (index in 0 until nodes.length) {
                    val node = nodes.item(index) as Element
                    val items = node.getElementsByTagName("item")
                    put(node.getAttribute("name"), (0 until items.length).associate { item ->
                        val entry = items.item(item) as Element
                        entry.getAttribute("quantity") to entry.textContent
                    })
                }
            }
        }
        val english = plurals("values")
        val arabic = plurals("values-ar")
        assertEquals(english.keys, arabic.keys)
        arabic.forEach { (name, forms) ->
            assertEquals(name, setOf("zero", "one", "two", "few", "many", "other"), forms.keys)
            forms.values.forEach { form ->
                assertTrue(name, form.contains("%1\$d"))
                String.format(Locale.forLanguageTag("ar"), form, 21, "workspace")
            }
        }
    }

    @Test fun persianCoversEveryTranslatableUiString() {
        assertEquals(strings("values").keys, strings("values-fa").keys)
    }

    @Test fun persianTemplatesPreserveValuesWithoutEnglishGrammarSuffixes() {
        val english = strings("values")
        val persian = strings("values-fa")
        // These arguments contain English words (file/files, reference/references) or the suffix s.
        // Persian supplies its own grammar; every count and user value is still required.
        val grammarOnly = mapOf("ui_in" to setOf(2, 4), "ui_use_workspace" to setOf(2),
            "ui_updated" to setOf(2), "ui_replace_in" to setOf(2),
            "ui_renamed_in_review_the_open_drafts_and" to setOf(2), "ui_rename_in" to setOf(2))
        val argument = Regex("%(\\d+)\\$([-+ #0,(]*\\d*(?:\\.\\d+)?[sdf])")
        english.forEach { (name, format) ->
            val expected = argument.findAll(format).associate { it.groupValues[1].toInt() to it.groupValues[2].last() }
            val translated = persian.getValue(name)
            val actual = argument.findAll(translated).associate { it.groupValues[1].toInt() to it.groupValues[2].last() }
            assertEquals("Format arguments in $name", expected.filterKeys { it !in grammarOnly[name].orEmpty() }, actual)
            if (expected.isNotEmpty()) {
                val args = Array<Any>(expected.keys.max()) { index ->
                    when (expected[index + 1]) { 'd' -> 21; 'f' -> 2.5; else -> "sample" }
                }
                String.format(Locale.forLanguageTag("fa"), translated, *args)
            }
        }
    }

    @Test fun persianPluralsCoverEveryCountResourceAndPersianForms() {
        fun plurals(locale: String): Map<String, Map<String, String>> = buildMap {
            File("src/main/res/$locale").listFiles().orEmpty().filter { it.extension == "xml" }.forEach { file ->
                val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("plurals")
                for (index in 0 until nodes.length) {
                    val node = nodes.item(index) as Element
                    val items = node.getElementsByTagName("item")
                    put(node.getAttribute("name"), (0 until items.length).associate { item ->
                        val entry = items.item(item) as Element
                        entry.getAttribute("quantity") to entry.textContent
                    })
                }
            }
        }
        val english = plurals("values")
        val persian = plurals("values-fa")
        assertEquals(english.keys, persian.keys)
        persian.forEach { (name, forms) ->
            assertEquals(name, setOf("one", "other"), forms.keys)
            forms.values.forEach { form ->
                assertTrue(name, form.contains("%1\$d"))
                String.format(Locale.forLanguageTag("fa"), form, 21, "workspace")
            }
        }
    }

    @Test fun retranslationDebtStringsAreTranslatedInEveryLocale() {
        // These shipped English in all 22 locales (keepalive Option C disclosure,
        // Delete-message dialog, assistant-message dialog, btw side-thread actions,
        // plugin update diagnostics, skills group/delete/move hints). The skills
        // group-action strings below shipped English in 9 locales; pinning them in
        // every locale keeps the already-translated ones from regressing too.
        // voice/provider settings, and copy options). copy_format_markdown and
        // copy_format_xml stay identical: Markdown/XML are format proper names.
        // and the strings.xml group below).
        val keys = listOf(
            "cache_keepalive_title", "cache_keepalive_on", "cache_keepalive_off",
            "cache_keepalive_interval", "cache_keepalive_max_pings", "cache_keepalive_status",
            "cache_keepalive_cost_disclosure", "ui_assistant_message",
            "ui_delete_this_message", "ui_delete_message_body",
            "btw_clear", "btw_hide", "btw_expand", "btw_collapse",
            "pm_copy_update_diagnostics",
            "sk_delete_hint", "sk_groups_hint", "sk_group_empty", "sk_delete_group_hint",
            "sk_group_name_hint", "sk_group_failed", "sk_move_hint", "sk_move_readonly",
            "sk_bundled_readonly", "sk_delete_result", "sk_delete_refused",
            "sk_new_group", "sk_ungrouped", "sk_rename_group", "sk_delete_group",
            "sk_delete_group_title", "sk_group_name", "sk_group_created",
            "sk_group_renamed", "sk_move", "sk_group_actions", "sk_expand_group",
            "sk_collapse_group",
            "provider_test_key", "provider_test_key_description", "provider_testing_key", "provider_key_works",
            "provider_key_works_model", "provider_key_failed", "provider_test_key_hint", "settings_voice_status_ready",
            "settings_voice_status_ready_body", "settings_voice_status_attention", "settings_voice_status_attention_body", "settings_voice_status_missing_body",
            "settings_voice_status_add_key", "settings_voice_hear_title", "settings_voice_hear_desc", "settings_voice_speak_title",
            "settings_voice_speak_desc", "settings_voice_engine_phone", "settings_voice_engine_phone_lower", "settings_voice_engine_phone_hear",
            "settings_voice_engine_phone_speak", "settings_voice_chip_add", "settings_voice_pill_ready", "settings_voice_pill_free",
            "settings_voice_pill_missing", "settings_voice_pill_phone", "settings_voice_key_title_add", "settings_voice_key_body",
            "settings_voice_key_saved_for", "settings_voice_key_saved_body", "settings_voice_free_title", "settings_voice_free_body",
            "settings_voice_provider_details", "settings_voice_provider_details_desc", "settings_voice_providers_title", "settings_voice_providers_desc",
            "settings_voice_add_provider_desc", "settings_voice_cap_listen", "settings_voice_cap_speak", "settings_voice_use_listening",
            "settings_voice_use_speaking", "settings_voice_in_use", "settings_voice_switch_to", "settings_voice_edit_details",
            "settings_voice_remove_provider", "settings_voice_remove_title", "settings_voice_remove_body", "settings_voice_editor_new_help",
            "settings_voice_editor_edit_title", "settings_voice_can_do", "settings_voice_can_listen", "settings_voice_can_listen_desc",
            "settings_voice_can_speak", "settings_voice_can_speak_desc", "settings_voice_requires_key_desc", "settings_voice_defaults",
            "settings_voice_defaults_desc", "settings_voice_url_invalid", "settings_voice_protocol_locked", "settings_voice_name_hint",
            "settings_voice_test_preparing", "settings_voice_test_stop", "settings_voice_test_desc", "settings_voice_choice_loading",
            "settings_voice_choice_search", "settings_voice_choice_custom", "settings_voice_choice_use", "settings_voice_show_key",
            "settings_voice_hide_key", "settings_voice_key_cancel", "settings_voice_preview_play", "settings_voice_preview_stop",
            "settings_voice_preview_hint", "copy_plain_text", "copy_markdown", "copy_share",
            "copy_code", "copy_code_markdown", "copy_share_code", "copy_table_markdown",
            "copy_share_table", "copy_thoughts", "copy_activity", "copy_share_activity",
            "copy_tool_input", "copy_tool_output", "copy_tool_both", "copy_share_tool",
            "copy_options", "copy_xml_source", "copy_message", "copy_whole_turn",
            "copy_all_assistant", "copy_thoughts_activity_tools", "copy_user_assistant", "copy_this_message",
            "copy_only_fails", "copy_no_fails",
            "copy_format_plain", "copy_nothing", "copy_char_count", "copy_share_file",
            "copy_too_large_shared_file", "copy_share_whole_turn",
            // strings.xml group: backup, summary, mass transfer, worldbook editor,
            // memory bulk actions, model auto-refresh (112 strings).
            "daily_backup_desc", "daily_backup_notify_permission", "daily_backup_notify_desc", "chat_activity_label",
            "chat_no_summary", "chat_no_summary_tokens", "chat_thoughts_not_returned", "chat_thoughts_not_returned_tokens",
            "chat_thoughts_not_returned_responses", "chat_thoughts_not_returned_responses_tokens", "summary_settings_title", "summary_settings_enable",
            "summary_settings_enable_desc", "summary_settings_token_threshold", "summary_settings_by_message_count", "summary_settings_message_count_threshold",
            "summary_settings_message_count_invalid", "mass_transfer_title", "mass_export_all", "mass_export_selected",
            "mass_import_file", "mass_import_paste", "mass_share", "mass_preview_title",
            "mass_preview_counts", "mass_mode_merge", "mass_mode_replace", "mass_mode_skip",
            "mass_apply", "mass_done", "mass_backup_note", "mass_exported",
            "mass_paste_hint", "daily_backup_keep_error", "restore_everything_settings", "restore_everything_skills",
            "restore_everything_worldbook", "restore_everything_plugins", "restore_everything_workspace_files", "restore_everything_includes_keys",
            "restore_everything_mode_label", "restore_everything_merge", "restore_everything_replace", "meta_reasoning_summary_title",
            "meta_reasoning_summary_desc", "meta_reasoning_summary_auto", "meta_reasoning_summary_concise", "meta_reasoning_summary_detailed",
            "model_auto_refresh_title", "model_auto_refresh_on", "model_auto_refresh_off", "model_auto_refresh_every_hours",
            "model_auto_refresh_all", "model_auto_refresh_now", "model_auto_refresh_last", "model_auto_refresh_failed",
            "model_auto_refresh_never", "ui_model_new", "ui_model_unavailable", "worldbook_basic_info",
            "worldbook_basic_info_desc", "worldbook_insert_template", "worldbook_insert_template_hint", "worldbook_character_card",
            "worldbook_no_character_card", "worldbook_no_character_card_desc", "worldbook_character_card_hint", "worldbook_matching_enablement",
            "worldbook_enable_entry", "worldbook_enable_entry_desc", "worldbook_always_active", "worldbook_always_active_desc",
            "worldbook_regex", "worldbook_regex_desc", "worldbook_case_sensitive", "worldbook_case_sensitive_desc",
            "worldbook_injection_strategy", "worldbook_injection_strategy_desc", "worldbook_priority", "worldbook_scan_depth",
            "worldbook_scan_depth_hint", "worldbook_injection_target", "worldbook_target_system", "worldbook_target_user",
            "worldbook_target_assistant", "worldbook_injection_target_hint", "worldbook_injection_position", "worldbook_position_prepend",
            "worldbook_position_append", "worldbook_position_at_depth", "worldbook_injection_position_hint", "worldbook_insertion_depth",
            "worldbook_insertion_depth_hint", "worldbook_disabled_entry", "memory_status_all", "memory_status_enabled",
            "memory_status_disabled", "memory_disabled_badge", "memory_bulk_enable", "memory_bulk_disable",
            "memory_move_scope", "memory_move_scope_title", "memory_move_scope_destination", "memory_move_scope_preview",
            "memory_move_all_filtered", "memory_move_scope_done", "memory_move_scope_undo", "pm_update_failed_next",
            "pm_update_next_attempt", "pm_revision", "pm_installed_on", "pm_update_pushed",
        )
        val locales = listOf(
            "values-ar", "values-b+fil", "values-b+zh+Hant", "values-bn", "values-de",
            "values-es", "values-fa", "values-fr", "values-hi", "values-in", "values-ja",
            "values-ko", "values-ms", "values-pt-rBR", "values-ru", "values-si",
            "values-ta", "values-th", "values-tr", "values-vi", "values-zh-rCN",
        )
        val english = strings("values")
        val argument = Regex("%(\\d+)\\$([-+ #0,(]*\\d*(?:\\.\\d+)?[sdf])|%%")
        locales.forEach { locale ->
            val translated = strings(locale)
            keys.forEach { key ->
                val value = translated.getValue(key)
                assertNotEquals("$locale/$key is still English", english.getValue(key), value)
                assertEquals(
                    "Format arguments in $locale/$key",
                    argument.findAll(english.getValue(key)).map { it.value }.sorted().toList(),
                    argument.findAll(value).map { it.value }.sorted().toList(),
                )
            }
        }
    }

    @Test fun keepaliveProbeStringsAreCurrentInEveryLocale() {
        // 4.1-84 rewrote these two English strings for spacing probes
        // (30/45/60/90/120) and dropped the stale 7.9-hour coverage claim;
        // the not-English check above cannot catch a stale translation,
        // so pin the language-independent numbers in every locale.
        val locales = listOf(
            "values-ar", "values-b+fil", "values-b+zh+Hant", "values-bn", "values-de",
            "values-es", "values-fa", "values-fr", "values-hi", "values-in", "values-ja",
            "values-ko", "values-ms", "values-pt-rBR", "values-ru", "values-si",
            "values-ta", "values-th", "values-tr", "values-vi", "values-zh-rCN",
        )
        (listOf("values") + locales).forEach { locale ->
            val translated = strings(locale)
            val on = translated.getValue("cache_keepalive_on")
            listOf("45", "60", "90", "120").forEach { probe ->
                assertTrue("$locale/cache_keepalive_on missing probe $probe", on.contains(probe))
            }
            val disclosure = translated.getValue("cache_keepalive_cost_disclosure")
            assertFalse("$locale disclosure still claims 7.9 hours", disclosure.contains("7.9"))
            assertTrue("$locale disclosure missing 30 hour cap", disclosure.contains("30"))
            // Overnight extension tranche disclosed in every locale:
            // 60 percent budget, about 20 pings, 45 minute spacing gate.
            listOf("60", "20", "45").forEach { token ->
                assertTrue("$locale disclosure missing extension $token",
                    disclosure.contains(token))
            }
        }
    }

    @Test fun cachePartialAndPolicyRecoveryStringsAreTranslatedInEveryLocale() {
        // ui_cache_partial shipped as the English placeholder in all 21
        // locales, and the policy-block recovery buttons ("Drop last tool
        // result" / "Compact chat") were hardcoded English in TaskControls.
        // chat_compact_chat was already translated everywhere; pinning it
        // here keeps the reused resource from regressing.
        val keys = listOf("ui_cache_partial", "ui_drop_last_tool_result", "chat_compact_chat")
        val locales = listOf(
            "values-ar", "values-b+fil", "values-b+zh+Hant", "values-bn", "values-de",
            "values-es", "values-fa", "values-fr", "values-hi", "values-in", "values-ja",
            "values-ko", "values-ms", "values-pt-rBR", "values-ru", "values-si",
            "values-ta", "values-th", "values-tr", "values-vi", "values-zh-rCN",
        )
        assertEquals(21, locales.size)
        val english = strings("values")
        locales.forEach { locale ->
            val translated = strings(locale)
            keys.forEach { key ->
                val value = translated.getValue(key)
                assertTrue("$locale/$key is blank", value.isNotBlank())
                assertNotEquals("$locale/$key is still English", english.getValue(key), value)
            }
        }
    }

    @Test fun providerDebugStringsAreTranslatedInEveryLocale() {
        // The whole provider request log (provider_debug_strings.xml, 96 strings)
        // shipped English in all 22 locales. Only the HTTP status template and
        // the seconds unit are legitimately identical across locales.
        val legitimatelyIdentical = setOf("debug_console_cause_http", "debug_console_seconds")
        val locales = listOf(
            "values-ar", "values-b+fil", "values-b+zh+Hant", "values-bn", "values-de",
            "values-es", "values-fa", "values-fr", "values-hi", "values-in", "values-ja",
            "values-ko", "values-ms", "values-pt-rBR", "values-ru", "values-si",
            "values-ta", "values-th", "values-tr", "values-vi", "values-zh-rCN",
        )
        val english = strings("values")
        val keys = english.keys.filter { it.startsWith("debug_console_") }
        assertEquals(96, keys.size)
        val argument = Regex("%(\\d+)\\$([-+ #0,(]*\\d*(?:\\.\\d+)?[sdf])|%%")
        locales.forEach { locale ->
            val translated = strings(locale)
            keys.forEach { key ->
                val value = translated.getValue(key)
                if (key !in legitimatelyIdentical) {
                    assertNotEquals("$locale/$key is still English", english.getValue(key), value)
                }
                assertEquals(
                    "Format arguments in $locale/$key",
                    argument.findAll(english.getValue(key)).map { it.value }.sorted().toList(),
                    argument.findAll(value).map { it.value }.sorted().toList(),
                )
            }
        }
    }

    @Test fun workspaceProjectStringsAreTranslatedInEveryLocale() {
        // The whole workspace/project group shipped English in all 22 locales
        // (105 of 109 strings; only the shared-folder strings were translated).
        fun groupNames(locale: String): List<String> {
            val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(File("src/main/res/$locale/workspace_project_strings.xml"))
                .getElementsByTagName("string")
            return (0 until nodes.length).map { (nodes.item(it) as Element).getAttribute("name") }
        }
        val keys = groupNames("values")
        // Legitimately identical: loanwords/cognates the locale already uses
        // elsewhere (de Chats/Tools, es/fr/pt chats, fil workspace/chat/folder).
        val identicalOk = mapOf(
            "values-b+fil" to setOf("wp_workspace_count_one", "wp_chat_count_one",
                "wp_add_picker", "wp_picker_parent", "wp_workspace_page"),
            "values-de" to setOf("wp_project_chats", "wp_workspace_tools"),
            "values-es" to setOf("wp_chat_count_one", "wp_chat_count", "wp_project_chats"),
            "values-fr" to setOf("wp_chat_count_one", "wp_chat_count", "wp_project_chats"),
            "values-in" to setOf("wp_chat_count_one"),
            "values-pt-rBR" to setOf("wp_chat_count_one", "wp_chat_count", "wp_project_chats"),
        )
        val locales = listOf(
            "values-ar", "values-b+fil", "values-b+zh+Hant", "values-bn", "values-de",
            "values-es", "values-fa", "values-fr", "values-hi", "values-in", "values-ja",
            "values-ko", "values-ms", "values-pt-rBR", "values-ru", "values-si",
            "values-ta", "values-th", "values-tr", "values-vi", "values-zh-rCN",
        )
        val english = strings("values")
        val argument = Regex("%(\\d+)\\$([-+ #0,(]*\\d*(?:\\.\\d+)?[sdf])|%%")
        locales.forEach { locale ->
            assertEquals("$locale workspace_project_strings keys", keys.toSet(), groupNames(locale).toSet())
            val translated = strings(locale)
            keys.forEach { key ->
                val value = translated.getValue(key)
                if (key !in identicalOk[locale].orEmpty()) {
                    assertNotEquals("$locale/$key is still English",
                        english.getValue(key), value.removeSurrounding("\""))
                }
                assertEquals(
                    "Format arguments in $locale/$key",
                    argument.findAll(english.getValue(key)).map { it.value }.sorted().toList(),
                    argument.findAll(value).map { it.value }.sorted().toList(),
                )
            }
        }
    }

    @Test fun partialLocaleDebtStringsAreTranslatedAndWorkspaceTermsAligned() {
        // Final audit: per-locale partial English-identical debt beyond the
        // all-locale groups. Most partial-identical strings are legitimate
        // cognates/loanwords/proper nouns (terminal keys, language names,
        // de/es/fr/pt/fil tech loans); these were the genuine phrases.
        val english = strings("values")
        val filipino = strings("values-b+fil")
        listOf(
            "resume_prompt_value_builtin", "resume_prompt_value_app",
            "storage_role_plugin_registry", "storage_role_skill_bundled_note",
            "storage_role_linux_package_note", "storage_role_npm_note",
            "storage_role_codegraph", "storage_role_linux_home", "storage_role_gpu",
            "settings_voice_auto_send", "settings_search_auto_send_title",
            "settings_anchor_auto_send", "ui_access", "ui_chat_workspace",
            "ui_forked_session", "ui_command_palette", "ui_workspace_root",
            "ui_history_forward", "ui_fullscreen", "ui_hands_free",
            "ui_native_on_off_control", "ui_fork_chat", "ui_collapse_hunk",
            "ui_workspace_root_732", "ui_code_outline", "ui_github_sign_in_code",
            "ui_inbuilt", "ui_github_push_preset", "ui_access_mode",
            "ui_androidharness_icon",
        ).forEach { key ->
            assertNotEquals("values-b+fil/$key is still English",
                english.getValue(key), filipino.getValue(key))
        }
        assertNotEquals(english.getValue("ui_workspace_mcp_servers_aren_t_available_in"),
            strings("values-es").getValue("ui_workspace_mcp_servers_aren_t_available_in"))
        assertNotEquals(english.getValue("ui_is_missing_from_the_installed_linux_environment"),
            strings("values-pt-rBR").getValue("ui_is_missing_from_the_installed_linux_environment"))
        assertNotEquals(english.getValue("pr_commits_header"),
            strings("values-si").getValue("pr_commits_header"))
        // Workspace term alignment: pt-BR uses "área de trabalho" everywhere
        // (was mixed with "espaço de trabalho"); si uses වැඩබිම everywhere
        // (was mixed with වැඩපිළිවෙළ = workflow and වැඩ අවකාශ), except the
        // GitHub Actions workflows string where workflow is the right sense.
        assertTrue(strings("values-pt-rBR").values.none {
            it.contains("espaço de trabalho") || it.contains("Espaço de trabalho")
        })
        strings("values-si").forEach { (key, value) ->
            if (key != "settings_github_allow_workflows") {
                assertFalse("values-si/$key still uses workflow term for workspace",
                    value.contains("වැඩපිළිවෙළ") || value.contains("වැඩ අවකාශ"))
            }
        }
    }

    @Test fun androidLanguageListDeclaresAllSupportedLanguages() {
        val locales = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/xml/locales_config.xml")).getElementsByTagName("locale")
        val tags = (0 until locales.length).map { (locales.item(it) as Element).getAttribute("android:name") }
        assertTrue(tags.containsAll(listOf("en", "zh-CN", "ru", "ar", "fa", "pt-BR", "de", "es", "ja", "id", "si", "vi", "tr", "ms", "th", "fr", "hi", "ko", "ta", "bn", "fil", "zh-Hant")))
    }

    @Test fun brazilianPortugueseCoversEveryUiResourceInItsOriginalGroup() = assertUiResourceCoverage("values-pt-rBR")

    @Test fun germanCoversEveryUiResourceInItsOriginalGroup() = assertUiResourceCoverage("values-de")

    @Test fun spanishCoversEveryUiResourceInItsOriginalGroup() = assertUiResourceCoverage("values-es")

    @Test fun japaneseCoversEveryUiResourceInItsOriginalGroup() = assertUiResourceCoverage("values-ja")

    @Test fun sinhalaCoversEveryUiResourceInItsOriginalGroup() = assertUiResourceCoverage("values-si")

    @Test fun vietnameseCoversEveryUiResourceInItsOriginalGroup() {
        assertUiResourceCoverage("values-vi")
        val vietnamese = strings("values-vi")
        strings("values").filterValues { it.startsWith("@string/") }.forEach { (name, reference) ->
            assertEquals("Resource reference $name", reference, vietnamese.getValue(name))
        }
    }

    @Test fun turkishCoversEveryUiResourceInItsOriginalGroup() {
        assertUiResourceCoverage("values-tr")
        val turkish = strings("values-tr")
        strings("values").filterValues { it.startsWith("@string/") }.forEach { (name, reference) ->
            assertEquals("Resource reference $name", reference, turkish.getValue(name))
        }
    }

    @Test fun malayCoversEveryUiResourceInItsOriginalGroup() {
        assertUiResourceCoverage("values-ms")
        val malay = strings("values-ms")
        strings("values").filterValues { it.startsWith("@string/") }.forEach { (name, reference) ->
            assertEquals("Resource reference $name", reference, malay.getValue(name))
        }
    }

    @Test fun thaiCoversEveryUiResourceInItsOriginalGroup() {
        assertUiResourceCoverage("values-th")
        val thai = strings("values-th")
        strings("values").filterValues { it.startsWith("@string/") }.forEach { (name, reference) ->
            assertEquals("Resource reference $name", reference, thai.getValue(name))
        }
    }

    private val additionalLocales = listOf(
        Triple("values-fr", "fr", setOf("one", "many", "other")),
        Triple("values-hi", "hi", setOf("one", "other")),
        Triple("values-ko", "ko", setOf("other")),
        Triple("values-ta", "ta", setOf("one", "other")),
        Triple("values-bn", "bn", setOf("one", "other")),
        Triple("values-b+fil", "fil", setOf("one", "other")),
        Triple("values-b+zh+Hant", "zh-Hant", setOf("other")),
    )

    @Test fun additionalLanguagesCoverEveryResourceAndKeepReferences() {
        additionalLocales.forEach { (folder, _, _) ->
            assertUiResourceCoverage(folder)
            val translated = strings(folder)
            strings("values").filterValues { it.startsWith("@string/") }.forEach { (name, reference) ->
                assertEquals("Resource reference $folder/$name", reference, translated.getValue(name))
            }
        }
    }

    @Test fun additionalLanguagesPreserveFormattingAndTechnicalValues() {
        additionalLocales.forEach { (folder, tag, _) -> assertFormattingAndTechnicalValues(folder, tag) }
    }

    @Test fun additionalLanguagesPreserveAllPluralArgumentsAndForms() {
        additionalLocales.forEach { (folder, tag, forms) ->
            assertPluralCoverage(folder, tag, forms, preserveAllArguments = true)
        }
    }

    private fun assertUiResourceCoverage(resourceFolder: String) {
        assertEquals(strings("values").keys, strings(resourceFolder).keys)
        for (group in listOf("strings.xml", "ui_strings.xml", "ui_extra_strings.xml", "rich_strings.xml")) {
            fun names(locale: String): Set<String> {
                val root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                    .parse(File("src/main/res/$locale/$group")).documentElement.childNodes
                return (0 until root.length).mapNotNull { root.item(it) as? Element }
                    .filter { it.tagName in setOf("string", "plurals") && it.getAttribute("translatable") != "false" }
                    .map { it.getAttribute("name") }.toSet()
            }
            assertEquals("Resource group $group", names("values"), names(resourceFolder))
        }
    }

    @Test fun brazilianPortuguesePreservesFormattingAndTechnicalValues() = assertFormattingAndTechnicalValues("values-pt-rBR", "pt-BR")

    @Test fun germanPreservesFormattingAndTechnicalValues() = assertFormattingAndTechnicalValues("values-de", "de")

    @Test fun spanishPreservesFormattingAndTechnicalValues() = assertFormattingAndTechnicalValues("values-es", "es")

    @Test fun japanesePreservesFormattingAndTechnicalValues() = assertFormattingAndTechnicalValues("values-ja", "ja")

    @Test fun sinhalaPreservesFormattingAndTechnicalValues() = assertFormattingAndTechnicalValues("values-si", "si")

    @Test fun vietnamesePreservesFormattingAndTechnicalValues() = assertFormattingAndTechnicalValues("values-vi", "vi")

    @Test fun turkishPreservesFormattingAndTechnicalValues() = assertFormattingAndTechnicalValues("values-tr", "tr")

    @Test fun malayPreservesFormattingAndTechnicalValues() = assertFormattingAndTechnicalValues("values-ms", "ms")

    @Test fun thaiPreservesFormattingAndTechnicalValues() = assertFormattingAndTechnicalValues("values-th", "th")

    private fun assertFormattingAndTechnicalValues(resourceFolder: String, languageTag: String) {
        val english = strings("values")
        val translations = strings(resourceFolder)
        // These arguments supply English grammar, rather than counts or user values.
        val grammarOnly = mapOf("ui_in" to setOf(2, 4), "ui_use_workspace" to setOf(2),
            "ui_updated" to setOf(2), "ui_replace_in" to setOf(2),
            "ui_renamed_in_review_the_open_drafts_and" to setOf(2), "ui_rename_in" to setOf(2))
        val argument = Regex("%(\\d+)\\$([-+ #0,(]*\\d*(?:\\.\\d+)?[sdf])")
        val url = Regex("https?://[^\\s<>\"\\\\]+")
        english.forEach { (name, format) ->
            val translated = translations.getValue(name)
            val expected = argument.findAll(format).filter {
                it.groupValues[1].toInt() !in grammarOnly[name].orEmpty()
            }.map { it.value }.sorted().toList()
            assertEquals("Format arguments in $name", expected,
                argument.findAll(translated).map { it.value }.sorted().toList())
            assertEquals("URLs in $name", url.findAll(format).map { it.value }.toList(),
                url.findAll(translated).map { it.value }.toList())
            val types = argument.findAll(format).associate { it.groupValues[1].toInt() to it.groupValues[2].last() }
            if (types.isNotEmpty()) {
                val args = Array<Any>(types.keys.max()) { index ->
                    when (types[index + 1]) { 'd' -> 21; 'f' -> 2.5; else -> "sample" }
                }
                String.format(Locale.forLanguageTag(languageTag), translated, *args)
            }
            for (token in listOf("Shizuku", "AndroidHarness", "GitHub", "CodeGraph", "localhost", "mcpServers")) {
                assertEquals("Technical value $token in $name", format.split(token).size, translated.split(token).size)
            }
        }
        for (name in english.keys.filter { it.startsWith("settings_language_") &&
            it.substringAfter("settings_language_") in setOf("english", "chinese", "russian", "arabic", "persian", "indonesian", "portuguese", "german", "spanish", "japanese", "sinhala", "vietnamese", "turkish", "malay", "thai", "french", "hindi", "korean", "tamil", "bengali", "filipino", "traditional_chinese") }) {
            assertEquals("Native language name $name", english.getValue(name).removeSurrounding("\""),
                translations.getValue(name).removeSurrounding("\""))
        }
    }

    @Test fun brazilianPortuguesePluralsPreserveCountsAndCoverOneAndOther() = assertPluralCoverage("values-pt-rBR", "pt-BR")

    @Test fun germanPluralsPreserveCountsAndCoverOneAndOther() = assertPluralCoverage("values-de", "de")

    @Test fun spanishPluralsPreserveCountsAndCoverOneAndOther() = assertPluralCoverage("values-es", "es")

    @Test fun japanesePluralsPreserveCountsAndUseOther() = assertPluralCoverage("values-ja", "ja", setOf("other"))

    @Test fun sinhalaPluralsPreserveCountsAndCoverOneAndOther() = assertPluralCoverage("values-si", "si")

    @Test fun vietnamesePluralsPreserveCountsAndUseOther() =
        assertPluralCoverage("values-vi", "vi", setOf("other"), preserveAllArguments = true)

    @Test fun turkishPluralsPreserveAllArgumentsAndCoverOneAndOther() =
        assertPluralCoverage("values-tr", "tr", preserveAllArguments = true)

    @Test fun malayPluralsPreserveAllArgumentsAndUseOther() =
        assertPluralCoverage("values-ms", "ms", setOf("other"), preserveAllArguments = true)

    @Test fun thaiPluralsPreserveAllArgumentsAndUseOther() =
        assertPluralCoverage("values-th", "th", setOf("other"), preserveAllArguments = true)

    private fun assertPluralCoverage(resourceFolder: String, languageTag: String, quantities: Set<String> = setOf("one", "other"), preserveAllArguments: Boolean = false) {
        fun plurals(locale: String): Map<String, Map<String, String>> = buildMap {
            File("src/main/res/$locale").listFiles().orEmpty().filter { it.extension == "xml" }.forEach { file ->
                val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("plurals")
                for (index in 0 until nodes.length) {
                    val node = nodes.item(index) as Element
                    val items = node.getElementsByTagName("item")
                    put(node.getAttribute("name"), (0 until items.length).associate { item ->
                        val entry = items.item(item) as Element
                        entry.getAttribute("quantity") to entry.textContent
                    })
                }
            }
        }
        val english = plurals("values")
        val translated = plurals(resourceFolder)
        assertEquals(english.keys, translated.keys)
        val argument = Regex("%(\\d+)\\$([-+ #0,(]*\\d*(?:\\.\\d+)?[sdf])")
        translated.forEach { (name, forms) ->
            assertEquals(name, quantities, forms.keys)
            forms.values.forEach { form ->
                assertTrue(name, form.contains("%1\$d"))
                if (preserveAllArguments) {
                    assertEquals("Plural arguments in $name",
                        argument.findAll(english.getValue(name).getValue("other")).map { it.value }.sorted().toList(),
                        argument.findAll(form).map { it.value }.sorted().toList())
                }
                val types = argument.findAll(form).associate { it.groupValues[1].toInt() to it.groupValues[2].last() }
                val args = Array<Any>(types.keys.max()) { index ->
                    when (types[index + 1]) { 'd' -> 21; 'f' -> 2.5; else -> "sample" }
                }
                String.format(Locale.forLanguageTag(languageTag), form, *args)
            }
        }
    }

}
