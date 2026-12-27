package com.androidharness.app.ui.settings

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidharness.app.AppContainer
import com.androidharness.app.R
import com.androidharness.app.data.AppSettings
import com.androidharness.app.llm.ProviderApiKey
import com.androidharness.app.llm.ProviderKeyCheck
import com.androidharness.app.llm.ProviderKeyPool
import com.androidharness.app.tools.SearchKeyCheck
import com.androidharness.app.tools.SearchKeyPaste
import com.androidharness.app.tools.SearchProviders
import com.androidharness.app.tools.SearchTrio
import com.androidharness.app.ui.common.SecureScreenEffect
import com.androidharness.app.ui.theme.LocalStatusColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun descriptionFor(id: String): Int = when (id) {
    "marginalia" -> R.string.ws_desc_marginalia
    "brave" -> R.string.ws_desc_brave
    "serper" -> R.string.ws_desc_serper
    "serpapi" -> R.string.ws_desc_serpapi
    "tavily" -> R.string.ws_desc_tavily
    "linkup" -> R.string.ws_desc_linkup
    "exa" -> R.string.ws_desc_exa
    "langsearch" -> R.string.ws_desc_langsearch
    "jina" -> R.string.ws_desc_jina
    "firecrawl" -> R.string.ws_desc_firecrawl
    else -> R.string.ws_desc_keyless
}

/** Where one provider stands, which decides its pill and whether search can use it. */
private enum class Readiness { OFF, FREE, KEYS, SHARED, KEYLESS_FALLBACK, NEEDS_KEY }

private fun readiness(id: String, on: Boolean, pool: ProviderKeyPool?, keylessOn: Boolean): Readiness {
    val info = SearchProviders.info(id)
    return when {
        !on -> Readiness.OFF
        info == null -> Readiness.FREE
        (pool?.keys?.count { it.enabled } ?: 0) > 0 -> Readiness.KEYS
        info.sharedKey != null -> Readiness.SHARED
        // Tavily answers keyless while the public engines are on; calling
        // that "Needs key" contradicted the working fallback (and trio slot).
        info.keylessFallback && keylessOn -> Readiness.KEYLESS_FALLBACK
        else -> Readiness.NEEDS_KEY
    }
}

/**
 * Counted in the overview card. KEYLESS_FALLBACK is left out on purpose:
 * the public engines already count once, and the keyless mode is their
 * fallback plus the trio slot, not a separate ready provider.
 */
private fun Readiness.usable() = this == Readiness.FREE || this == Readiness.KEYS || this == Readiness.SHARED

/**
 * Web search settings. Every provider that is on and ready takes part in
 * search, and the agent picks between them per call. A card on top says which
 * ones that is; each row below has its own switch and opens its keys in place.
 */
@Composable
internal fun WebSearchSettingsSection(container: AppContainer) {
    val scope = rememberCoroutineScope()
    val settings by container.settings.settings.collectAsStateWithLifecycle(initialValue = AppSettings())
    val disabled = settings.disabledSearchProviders
    var keyEpoch by remember { mutableIntStateOf(0) }
    // Every provider's saved pool, so each row can show its own key count.
    val pools = remember(keyEpoch) {
        SearchProviders.apiIds.associateWith { id -> runCatching { container.keys.searchKeyPool(id) }.getOrDefault(ProviderKeyPool()) }
    }
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    // Set by the trio card's Add button so the LangSearch row opens straight
    // into its paste field; any manual row press clears it.
    var addLangSearch by rememberSaveable { mutableStateOf(false) }
    val keylessOn = SearchProviders.KEYLESS !in disabled
    val states = SearchProviders.ids.associateWith { readiness(it, it !in disabled, pools[it], keylessOn) }
    val trio = SearchTrio.status(
        disabled,
        pools.mapValues { (_, pool) -> pool.keys.count { it.enabled } },
        keylessEnabled = keylessOn,
    )
    val context = LocalContext.current

    SearchOverviewCard(
        ready = SearchProviders.ids.filter { states[it]?.usable() == true },
        modifier = Modifier.settingsAnchor(R.string.settings_search_web_backend_label),
    )

  
    SearchControlsCard(settings, container, scope)
InternalBrowserCard(settings, container, scope)
    
    val groups = listOf(
        R.string.ws_group_free to listOf(SearchProviders.KEYLESS) + SearchProviders.apis.filter { it.kind == SearchProviders.Kind.FREE }.map { it.id },
        R.string.ws_group_engines to SearchProviders.apis.filter { it.kind == SearchProviders.Kind.ENGINE }.map { it.id },
        R.string.ws_group_ai to SearchProviders.apis.filter { it.kind == SearchProviders.Kind.AI }.map { it.id },
    )
    groups.forEach { (label, ids) ->
        SettingsSectionLabel(stringResource(label))
        SettingsGroup {
            ids.forEach { id ->
                val on = id !in disabled
                pressItem(selected = open == id, onClick = { addLangSearch = false; open = if (open == id) null else id }) { pressed ->
                    ProviderRow(
                        container, id, on, states.getValue(id), pressed, open == id, pools[id] ?: ProviderKeyPool(),
                        startEditing = addLangSearch && id == "langsearch",
                        onToggle = { scope.launch { container.settings.setSearchProviderEnabled(id, it) } },
                        onKeysChanged = { keyEpoch++ },
                    )
                }
            }
        }
    }
}

/** How many providers web search can use right now, and their names. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SearchOverviewCard(ready: List<String>, modifier: Modifier) {
    val motion = MaterialTheme.motionScheme
    val enterMove = motion.defaultSpatialSpec<androidx.compose.ui.unit.IntOffset>()
    val exitMove = motion.fastSpatialSpec<androidx.compose.ui.unit.IntOffset>()
    val enterFade = motion.defaultEffectsSpec<Float>()
    val exitFade = motion.fastEffectsSpec<Float>()
    val chipIn = motion.fastSpatialSpec<Float>()
    SettingsPanel(modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp).animateContentSize(motion.defaultSpatialSpec()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                SettingsMorphBadge(seed = ready.size * 3 + 1, pressed = false, size = 52.dp,
                    tone = if (ready.isEmpty()) SettingsTone.NEUTRAL else SettingsTone.PRIMARY) { tint ->
                    Icon(Icons.Rounded.TravelExplore, null, Modifier.size(26.dp), tint = tint)
                }
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.ws_overview_label), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    AnimatedContent(
                        ready.size,
                        transitionSpec = {
                            val up = targetState > initialState
                            (slideInVertically(enterMove) { if (up) it / 2 else -it / 2 } + fadeIn(enterFade)) togetherWith
                                (slideOutVertically(exitMove) { if (up) -it / 2 else it / 2 } + fadeOut(exitFade)) using
                                SizeTransform(clip = false)
                        },
                        label = "searchProviderCount",
                    ) { count ->
                        Text(
                            if (count == 0) stringResource(R.string.ws_overview_none)
                            else pluralStringResource(R.plurals.ws_overview_count, count, count),
                            style = MaterialTheme.typography.headlineSmallEmphasized,
                        )
                    }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SearchProviders.ids.forEach { id ->
                    AnimatedVisibility(id in ready, enter = scaleIn(chipIn) + fadeIn(enterFade), exit = scaleOut(chipIn) + fadeOut(exitFade)) {
                        SettingsStatusPill(SearchProviders.name(id) ?: stringResource(R.string.ws_keyless_name), ok = true)
                    }
                }
            }
            Text(
                stringResource(if (ready.isEmpty()) R.string.ws_overview_off else R.string.ws_overview_auto),
                style = MaterialTheme.typography.bodyMedium,
                color = if (ready.isEmpty()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** One provider: its switch and state, and its keys once the row is opened. */
@Composable
private fun ProviderRow(
    container: AppContainer,
    id: String,
    on: Boolean,
    state: Readiness,
    pressed: Boolean,
    open: Boolean,
    pool: ProviderKeyPool,
    startEditing: Boolean = false,
    onToggle: (Boolean) -> Unit,
    onKeysChanged: () -> Unit,
) {
    val info = SearchProviders.info(id)
    val name = info?.name ?: stringResource(R.string.ws_keyless_name)
    val keys = pool.keys.count { it.enabled }
    val motion = MaterialTheme.motionScheme
    val dim by animateFloatAsState(if (on) 1f else 0.62f, motion.defaultEffectsSpec(), label = "searchRowDim")
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            SettingsMorphBadge(
                seed = SearchProviders.ids.indexOf(id) * 3 + 1,
                pressed = pressed || open,
                tone = if (state.usable() || state == Readiness.KEYLESS_FALLBACK) {
                    SettingsTone.PRIMARY
                } else SettingsTone.NEUTRAL,
                modifier = Modifier.alpha(dim),
            ) { tint ->
                if (info == null) Icon(Icons.Rounded.Public, null, Modifier.size(22.dp), tint = tint)
                else Text(name.take(1), style = MaterialTheme.typography.titleMediumEmphasized, color = tint)
            }
            Column(Modifier.weight(1f).alpha(dim), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f, fill = false))
                    AnimatedContent(
                        state to keys,
                        transitionSpec = { (scaleIn(motion.fastSpatialSpec()) + fadeIn()) togetherWith (scaleOut(motion.fastSpatialSpec()) + fadeOut()) },
                        label = "searchRowState",
                    ) { (s, n) ->
                        when (s) {
                            Readiness.OFF -> SettingsStatusPill(stringResource(R.string.ws_status_off), ok = false)
                            Readiness.FREE -> SettingsStatusPill(stringResource(R.string.ws_status_free), ok = true)
                            Readiness.KEYS -> SettingsStatusPill(pluralStringResource(R.plurals.ws_row_keys, n, n), ok = true)
                            Readiness.SHARED -> SettingsStatusPill(stringResource(R.string.ws_status_shared_key), ok = true)
                            Readiness.KEYLESS_FALLBACK ->
                                SettingsStatusPill(stringResource(R.string.ws_trio_ready_keyless), ok = true)
                            Readiness.NEEDS_KEY -> SettingsStatusPill(stringResource(R.string.ws_status_no_key), ok = false)
                        }
                    }
                }
                Text(if (id == "gemini") "Google Search grounding via Gemini API. Requires billing linked for Search Grounding." else stringResource(descriptionFor(id)), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val switchLabel = stringResource(R.string.ws_switch_description, name)
            Switch(on, onCheckedChange = onToggle, modifier = Modifier.semantics { contentDescription = switchLabel })
        }
        AnimatedVisibility(
            open,
            enter = expandVertically(motion.defaultSpatialSpec(), expandFrom = Alignment.Top) + fadeIn(motion.defaultEffectsSpec()),
            exit = shrinkVertically(motion.fastSpatialSpec(), shrinkTowards = Alignment.Top) + fadeOut(motion.fastEffectsSpec()),
        ) {
            ProviderPanel(container, id, state, pool, startEditing, onKeysChanged)
        }
    }
}

/** What a provider needs, and its key editor. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun ProviderPanel(
    container: AppContainer,
    provider: String,
    state: Readiness,
    saved: ProviderKeyPool,
    startEditing: Boolean = false,
    onKeysChanged: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val info = SearchProviders.info(provider)
    val name = info?.name ?: stringResource(R.string.ws_keyless_name)
    // Null while the key list is closed; the pasted keys are only on screen while it is open.
    var draft by remember(provider) { mutableStateOf<ProviderKeyPool?>(null) }
    var saving by remember(provider) { mutableStateOf(false) }
    var status by remember(provider) { mutableStateOf<String?>(null) }
    var confirmRemove by remember(provider) { mutableStateOf(false) }
    val enabled = saved.keys.count { it.enabled }
    SecureScreenEffect(container, draft != null)
    // Trio card's Add button: land directly in the paste field.
    LaunchedEffect(startEditing) {
        if (startEditing && draft == null && saved.keys.isEmpty()) {
            draft = ProviderKeyPool(listOf(ProviderApiKey(value = "")))
            status = null
        }
    }
    val motion = MaterialTheme.motionScheme
    val enterFade = motion.defaultEffectsSpec<Float>()
    val exitFade = motion.fastEffectsSpec<Float>()

    fun openKeyPage() {
        info?.let { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it.keyUrl))) } }
    }

    Column(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp).animateContentSize(motion.defaultSpatialSpec()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            when {
                state == Readiness.OFF -> stringResource(R.string.ws_panel_off, name)
                info == null -> stringResource(R.string.ws_panel_keyless)
                enabled > 0 -> if (saved.rotate) pluralStringResource(R.plurals.ws_summary_keys, enabled, enabled)
                    else pluralStringResource(R.plurals.ws_summary_keys_ordered, enabled, enabled)
                info.sharedKey != null -> stringResource(R.string.ws_panel_shared_key)
                state == Readiness.KEYLESS_FALLBACK -> stringResource(R.string.ws_panel_keyless_fallback, name)
                else -> stringResource(R.string.ws_panel_no_key, name)
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (provider == "langsearch" && saved.keys.isEmpty()) {
            Text(stringResource(R.string.ws_langsearch_steps), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        if (info != null) AnimatedContent(
            draft != null,
            transitionSpec = { fadeIn(enterFade) togetherWith fadeOut(exitFade) },
            label = "searchKeyMode",
        ) { editing ->
            if (editing) Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.search_keys_rotation_hint), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                draft?.let { pool ->
                    ProviderKeysEditor(pool, onChange = { draft = it; status = null }, enabled = !saving,
                        onTest = { key ->
                            // Paste mistakes are caught on-device; only a plausible
                            // key spends a test search from the provider's allowance.
                            SearchKeyPaste.issue(key)?.let { ProviderKeyCheck.Result.Failed(pasteIssueMessage(context, it)) }
                                ?: SearchKeyCheck.check(provider, key)
                        },
                        testHint = stringResource(R.string.ws_test_hint))
                }
                Text(stringResource(R.string.ws_key_storage, info.name), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !saving, onClick = {
                        val pool = draft ?: return@Button
                        pool.error()?.let { status = it; return@Button }
                        val pasteError = pool.keys.withIndex().firstNotNullOfOrNull { (index, key) ->
                            if (!key.enabled || saved.keys.any { it.value == key.value }) null
                            else SearchKeyPaste.issue(key.value)?.let {
                                context.getString(R.string.search_key_check_failed, index + 1, pasteIssueMessage(context, it))
                            }
                        }
                        if (pasteError != null) { status = pasteError; return@Button }
                        saving = true
                        status = null
                        scope.launch {
                            // Only keys that are new or changed cost a check request.
                            val error = pool.keys.withIndex().firstNotNullOfOrNull { (index, key) ->
                                if (!key.enabled || saved.keys.any { it.value == key.value }) null
                                else (SearchKeyCheck.check(provider, key.value) as? ProviderKeyCheck.Result.Failed)
                                    ?.let { context.getString(R.string.search_key_check_failed, index + 1, it.message) }
                            }
                            if (error == null) {
                                val stored = runCatching { withContext(Dispatchers.IO) { container.keys.putSearchKeyPool(provider, pool) } }
                                if (stored.isSuccess) {
                                    draft = null
                                    status = context.getString(R.string.search_keys_verified_and_saved)
                                    onKeysChanged()
                                } else status = stored.exceptionOrNull()?.message
                            } else status = error
                            saving = false
                        }
                    }) {
                        if (saving) {
                            LoadingIndicator(Modifier.size(20.dp), color = MaterialTheme.colorScheme.onPrimary)
                            Text(stringResource(R.string.ws_saving), Modifier.padding(start = 8.dp))
                        } else Text(stringResource(R.string.ui_save_and_check))
                    }
                    TextButton(enabled = !saving, onClick = { draft = null; status = null }) {
                        Text(stringResource(R.string.settings_action_cancel))
                    }
                }
            } else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (saved.keys.isNotEmpty()) {
                    FilledTonalButton(onClick = { draft = saved; status = null }) {
                        Icon(Icons.Rounded.Key, null, Modifier.size(18.dp))
                        Text(stringResource(R.string.search_manage_keys), Modifier.padding(start = 8.dp))
                    }
                    OutlinedButton(onClick = ::openKeyPage) {
                        Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, Modifier.size(16.dp))
                        Text(stringResource(if (provider == "langsearch") R.string.ws_get_free_key else R.string.ws_get_key), Modifier.padding(start = 8.dp))
                    }
                    TextButton(onClick = { confirmRemove = true }) {
                        Text(stringResource(R.string.ws_remove_all), color = MaterialTheme.colorScheme.error)
                    }
                } else {
                    Button(onClick = ::openKeyPage) {
                        Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, Modifier.size(16.dp))
                        Text(stringResource(if (provider == "langsearch") R.string.ws_get_free_key else R.string.ws_get_key), Modifier.padding(start = 8.dp))
                    }
                    OutlinedButton(onClick = { draft = ProviderKeyPool(listOf(ProviderApiKey(value = ""))); status = null }) {
                        Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                        Text(stringResource(if (info.sharedKey != null) R.string.ws_add_own_key else R.string.ws_add_key),
                            Modifier.padding(start = 8.dp))
                    }
                }
            }
        }

        AnimatedVisibility(status != null, enter = fadeIn() + slideInVertically { -it / 3 }, exit = fadeOut()) {
            Text(status.orEmpty(), style = MaterialTheme.typography.bodySmall,
                color = if (status == context.getString(R.string.search_keys_verified_and_saved)) LocalStatusColors.current.success
                    else MaterialTheme.colorScheme.error)
        }
    }

    if (confirmRemove && info != null) AlertDialog(
        onDismissRequest = { confirmRemove = false },
        title = { Text(stringResource(R.string.ws_remove_title, info.name)) },
        text = { Text(stringResource(R.string.ws_remove_body, info.name)) },
        confirmButton = {
            TextButton(onClick = {
                confirmRemove = false
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { container.keys.removeSearchApiKey(provider) } }
                    onKeysChanged()
                }
            }) { Text(stringResource(R.string.settings_action_remove), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text(stringResource(R.string.settings_action_cancel)) } },
    )
}

/** Localized copy for a paste mistake caught on-device, before any test request. */
private fun pasteIssueMessage(context: android.content.Context, issue: SearchKeyPaste.Issue): String =
    context.getString(
        when (issue) {
            SearchKeyPaste.Issue.BLANK -> R.string.ws_key_paste_blank
            SearchKeyPaste.Issue.WRAPPED_IN_QUOTES -> R.string.ws_key_paste_quotes
            SearchKeyPaste.Issue.CONTAINS_SPACE_OR_BREAK -> R.string.ws_key_paste_spaces
            SearchKeyPaste.Issue.LOOKS_LIKE_URL_OR_EMAIL -> R.string.ws_key_paste_url
            SearchKeyPaste.Issue.TOO_SHORT -> R.string.ws_key_paste_short
        },
    )

/**
 * The search trio at a glance: Tavily, LangSearch and Marginalia, the three
 * providers every full search asks (10 results each, same-call retry,
 * disclosed shortfall). Tavily can serve its slot keyless (free fallback,
 * rate-limited) and says so on its pill; LangSearch is the one with no
 * keyless path, so while it is missing the trio is incomplete — never
 * claimed complete on a substitute — and the card carries the free-key
 * route: one tap to its key page, one tap into the paste field below.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SearchTrioCard(
    trio: SearchTrio.Status,
    onGetLangSearchKey: () -> Unit,
    onAddLangSearchKey: () -> Unit,
    onTurnOnLangSearch: () -> Unit,
) {
    val langSearch = trio.slot("langsearch")?.state
    SettingsPanel(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.ws_trio_label), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            trio.slots.forEach { slot ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(SearchProviders.name(slot.id) ?: slot.id, style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f))
                    when (slot.state) {
                        SearchTrio.SlotState.READY_WITH_KEY ->
                            SettingsStatusPill(stringResource(R.string.ws_trio_ready), ok = true)
                        SearchTrio.SlotState.READY_SHARED ->
                            SettingsStatusPill(stringResource(R.string.ws_status_shared_key), ok = true)
                        SearchTrio.SlotState.READY_KEYLESS ->
                            SettingsStatusPill(stringResource(R.string.ws_trio_ready_keyless), ok = true)
                        SearchTrio.SlotState.NEEDS_KEY ->
                            SettingsStatusPill(stringResource(R.string.ws_status_no_key), ok = false)
                        SearchTrio.SlotState.OFF ->
                            SettingsStatusPill(stringResource(R.string.ws_status_off), ok = false)
                    }
                }
            }
            Text(
                when {
                    trio.complete && trio.keylessIds.isNotEmpty() -> stringResource(
                        R.string.ws_trio_complete_keyless,
                        trio.keylessIds.joinToString(", ") { SearchProviders.name(it) ?: it },
                    )
                    trio.complete -> stringResource(R.string.ws_trio_complete)
                    else -> stringResource(
                        R.string.ws_trio_incomplete,
                        trio.missingIds.joinToString(", ") { SearchProviders.name(it) ?: it },
                    )
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when (langSearch) {
                SearchTrio.SlotState.NEEDS_KEY -> FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(onClick = onGetLangSearchKey) {
                        Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, Modifier.size(16.dp))
                        Text(stringResource(R.string.ws_trio_get_langsearch), Modifier.padding(start = 8.dp))
                    }
                    OutlinedButton(onClick = onAddLangSearchKey) {
                        Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                        Text(stringResource(R.string.ws_trio_add_langsearch), Modifier.padding(start = 8.dp))
                    }
                }
                SearchTrio.SlotState.OFF -> OutlinedButton(onClick = onTurnOnLangSearch) {
                    Text(stringResource(R.string.ws_trio_turn_on_langsearch))
                }
                else -> Unit
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SearchControlsCard(
    settings: AppSettings,
    container: AppContainer,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    SettingsPanel(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "Search controls",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
         Text(
    "auto prioritizes engines by query type and falls back on errors or off-topic results.",
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)
Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Text("Results per engine", style = MaterialTheme.typography.bodySmall)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        listOf(3, 5, 10, 15, 20).forEach { n ->
            if (settings.searchTrioCount == n) {
                Button(onClick = {}, colors = androidx.compose.material3.ButtonDefaults.buttonColors(contentColor = androidx.compose.ui.graphics.Color.White)) { Text(n.toString()) }
            } else {
                OutlinedButton(onClick = { scope.launch { container.settings.setSearchTrioCount(n) } }) { Text(n.toString()) }
            }
        }
    }
}
Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Text("SerpApi mode", style = MaterialTheme.typography.bodySmall)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        listOf(false to "Google + Overview", true to "AI Mode").forEach { (v, label) ->
            if (settings.serpApiAiMode == v) {
                Button(onClick = {}, colors = androidx.compose.material3.ButtonDefaults.buttonColors(contentColor = androidx.compose.ui.graphics.Color.White)) { Text(label) }
            } else {
                OutlinedButton(onClick = { scope.launch { container.settings.setSerpApiAiMode(v) } }) { Text(label) }
            }
        }
    }
}
Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Text("Search frequency", style = MaterialTheme.typography.bodySmall)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        listOf(false to "Standard", true to "Search more").forEach { (v, label) ->
            if (settings.searchMoreNudge == v) {
                Button(onClick = {}, colors = androidx.compose.material3.ButtonDefaults.buttonColors(contentColor = androidx.compose.ui.graphics.Color.White)) { Text(label) }
            } else {
                OutlinedButton(onClick = { scope.launch { container.settings.setSearchMoreNudge(v) } }) { Text(label) }
            }
        }
    }
}
Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Text("Debug rigor", style = MaterialTheme.typography.bodySmall)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        listOf(false to "Standard", true to "Max intelligence").forEach { (v, label) ->
            if (settings.maxIntelligenceNudge == v) {
                Button(onClick = {}, colors = androidx.compose.material3.ButtonDefaults.buttonColors(contentColor = androidx.compose.ui.graphics.Color.White)) { Text(label) }
            } else {
                OutlinedButton(onClick = { scope.launch { container.settings.setMaxIntelligenceNudge(v) } }) { Text(label) }
            }
        }
    }
}
}
}
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InternalBrowserCard(
    settings: AppSettings,
    container: AppContainer,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    var cleanUa by remember { mutableStateOf(com.androidharness.app.tools.SearchControls.browserCleanGoogleUa) }
    var uaMode by remember { mutableStateOf(com.androidharness.app.tools.SearchControls.browserUaMode) }
    var jsEnabled by remember { mutableStateOf(com.androidharness.app.tools.SearchControls.browserJsEnabled) }
    var domStorage by remember { mutableStateOf(com.androidharness.app.tools.SearchControls.browserDomStorage) }
    var thirdPartyCookies by remember { mutableStateOf(com.androidharness.app.tools.SearchControls.browserThirdPartyCookies) }
    var allowPopups by remember { mutableStateOf(com.androidharness.app.tools.SearchControls.browserAllowPopups) }
    var timeoutMs by remember { mutableStateOf(com.androidharness.app.tools.SearchControls.browserTimeoutMs) }
    var readMaxChars by remember { mutableStateOf(com.androidharness.app.tools.SearchControls.browserReadMaxChars) }
    var cleared by remember { mutableStateOf("") }
    SettingsPanel(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "Internal browser",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("AI Mode wait", style = MaterialTheme.typography.bodySmall)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(0 to "Off", 5000 to "5s", 8000 to "8s", 12000 to "12s", 20000 to "20s").forEach { (ms, label) ->
                        if (settings.browserAiModeSettleMs == ms) {
                            Button(onClick = {}, colors = androidx.compose.material3.ButtonDefaults.buttonColors(contentColor = androidx.compose.ui.graphics.Color.White)) { Text(label) }
                        } else {
                            OutlinedButton(onClick = { scope.launch { container.settings.setBrowserAiModeSettleMs(ms) } }) { Text(label) }
                        }
                    }
                }
            }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("User-Agent mode", style = MaterialTheme.typography.bodySmall)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(0 to "Clean mobile", 1 to "Desktop", 2 to "Default").forEach { (mode, label) ->
                        if (uaMode == mode) {
                            Button(onClick = {}, colors = androidx.compose.material3.ButtonDefaults.buttonColors(contentColor = androidx.compose.ui.graphics.Color.White)) { Text(label) }
                        } else {
                            OutlinedButton(onClick = {
                                uaMode = mode
                                cleanUa = mode == 0
                                com.androidharness.app.tools.SearchControls.browserUaMode = mode
                                com.androidharness.app.tools.SearchControls.browserCleanGoogleUa = cleanUa
                            }) { Text(label) }
                        }
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("JavaScript", style = MaterialTheme.typography.bodySmall)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(true to "On", false to "Off").forEach { (v, label) ->
                        if (jsEnabled == v) {
                            Button(onClick = {}, colors = androidx.compose.material3.ButtonDefaults.buttonColors(contentColor = androidx.compose.ui.graphics.Color.White)) { Text(label) }
                        } else {
                            OutlinedButton(onClick = {
                                jsEnabled = v
                                com.androidharness.app.tools.SearchControls.browserJsEnabled = v
                            }) { Text(label) }
                        }
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("DOM storage", style = MaterialTheme.typography.bodySmall)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(true to "On", false to "Off").forEach { (v, label) ->
                        if (domStorage == v) {
                            Button(onClick = {}, colors = androidx.compose.material3.ButtonDefaults.buttonColors(contentColor = androidx.compose.ui.graphics.Color.White)) { Text(label) }
                        } else {
                            OutlinedButton(onClick = {
                                domStorage = v
                                com.androidharness.app.tools.SearchControls.browserDomStorage = v
                            }) { Text(label) }
                        }
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Third-party cookies", style = MaterialTheme.typography.bodySmall)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(true to "Allow", false to "Block").forEach { (v, label) ->
                        if (thirdPartyCookies == v) {
                            Button(onClick = {}, colors = androidx.compose.material3.ButtonDefaults.buttonColors(contentColor = androidx.compose.ui.graphics.Color.White)) { Text(label) }
                        } else {
                            OutlinedButton(onClick = {
                                thirdPartyCookies = v
                                com.androidharness.app.tools.SearchControls.browserThirdPartyCookies = v
                            }) { Text(label) }
                        }
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Popups & new windows", style = MaterialTheme.typography.bodySmall)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(true to "Allow", false to "Block").forEach { (v, label) ->
                        if (allowPopups == v) {
                            Button(onClick = {}, colors = androidx.compose.material3.ButtonDefaults.buttonColors(contentColor = androidx.compose.ui.graphics.Color.White)) { Text(label) }
                        } else {
                            OutlinedButton(onClick = {
                                allowPopups = v
                                com.androidharness.app.tools.SearchControls.browserAllowPopups = v
                            }) { Text(label) }
                        }
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Page load timeout", style = MaterialTheme.typography.bodySmall)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(10000L to "10s", 20000L to "20s", 30000L to "30s").forEach { (ms, label) ->
                        if (timeoutMs == ms) {
                            Button(onClick = {}, colors = androidx.compose.material3.ButtonDefaults.buttonColors(contentColor = androidx.compose.ui.graphics.Color.White)) { Text(label) }
                        } else {
                            OutlinedButton(onClick = {
                                timeoutMs = ms
                                com.androidharness.app.tools.SearchControls.browserTimeoutMs = ms
                            }) { Text(label) }
                        }
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Default browser_read cap", style = MaterialTheme.typography.bodySmall)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(8000 to "8k", 20000 to "20k", 40000 to "40k", 60000 to "60k").forEach { (chars, label) ->
                        if (readMaxChars == chars) {
                            Button(onClick = {}, colors = androidx.compose.material3.ButtonDefaults.buttonColors(contentColor = androidx.compose.ui.graphics.Color.White)) { Text(label) }
                        } else {
                            OutlinedButton(onClick = {
                                readMaxChars = chars
                                com.androidharness.app.tools.SearchControls.browserReadMaxChars = chars
                            }) { Text(label) }
                        }
                    }
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(onClick = {
                    com.androidharness.app.tools.SearchControls.browserClearCacheRequested = true
                    cleared = "Cache queued to clear"
                }) {
                    Text("Clear cache")
                }
                OutlinedButton(onClick = {
                    android.webkit.CookieManager.getInstance().removeAllCookies(null)
                    android.webkit.WebStorage.getInstance().deleteAllData()
                    cleared = "Cookies & site data cleared"
                }) {
                    Text("Clear cookies & site data")
                }
            }
            if (cleared.isNotEmpty()) {
                Text(cleared, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
           
