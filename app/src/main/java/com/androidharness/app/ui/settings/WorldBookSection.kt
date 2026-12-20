package com.androidharness.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidharness.app.AppContainer
import com.androidharness.app.R
import com.androidharness.app.data.AppSettings
import com.androidharness.app.data.WorldBook
import com.androidharness.app.ui.common.OutlinedButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings surface for native worldbook injection. The test match reads the
 * current workspace store and renders exactly the bounded tail block that a
 * turn would receive, without sending anything to a model.
 */
@Composable
internal fun WorldBookSection(container: AppContainer, settings: AppSettings) {
    val workspace by container.workspace.current.collectAsStateWithLifecycle(initialValue = null)
    val scope = rememberCoroutineScope()
    var loadResult by remember { mutableStateOf<WorldBook.LoadResult?>(null) }
    var query by remember { mutableStateOf("") }
    var character by remember { mutableStateOf("") }
    var group by remember { mutableStateOf("") }
    var testMatch by remember { mutableStateOf<WorldBook.Match?>(null) }

    LaunchedEffect(workspace) {
        loadResult = null
        testMatch = null
        val current = workspace ?: return@LaunchedEffect
        loadResult = withContext(Dispatchers.IO) { WorldBook.load(current) }
    }

    SettingsAnchor(R.string.worldbook_title) {
        SettingsPanel(Modifier.fillMaxWidth()) {
            Column {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            stringResource(R.string.worldbook_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            stringResource(R.string.worldbook_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = settings.worldBookEnabled,
                        onCheckedChange = { scope.launch { container.settings.setWorldBookEnabled(it) } },
                    )
                }
                HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    when (val result = loadResult) {
                        null -> Text(
                            stringResource(R.string.worldbook_missing),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        WorldBook.LoadResult.Missing -> Text(
                            stringResource(R.string.worldbook_missing),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        is WorldBook.LoadResult.Failed -> Text(
                            stringResource(R.string.worldbook_error, result.message),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        is WorldBook.LoadResult.Loaded -> Text(
                            stringResource(
                                R.string.worldbook_status,
                                result.book.entries.size,
                                result.book.groups.size,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!settings.worldBookEnabled) {
                        Text(
                            stringResource(R.string.worldbook_disabled),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it; testMatch = null },
                        label = { Text(stringResource(R.string.worldbook_test_query)) },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                        maxLines = 4,
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedTextField(
                            value = character,
                            onValueChange = { character = it; testMatch = null },
                            label = { Text(stringResource(R.string.worldbook_test_character)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = group,
                            onValueChange = { group = it; testMatch = null },
                            label = { Text(stringResource(R.string.worldbook_test_group)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    OutlinedButton(
                        enabled = loadResult is WorldBook.LoadResult.Loaded,
                        onClick = {
                            val book = (loadResult as? WorldBook.LoadResult.Loaded)?.book
                            if (book != null) {
                                testMatch = WorldBook.match(
                                    book = book,
                                    latestUserText = query,
                                    characterIds = listOf(character),
                                    group = group.takeIf { it.isNotBlank() },
                                )
                            }
                        },
                    ) {
                        Text(stringResource(R.string.worldbook_test_match))
                    }
                    testMatch?.let { match ->
                        if (match.entries.isEmpty()) {
                            Text(
                                stringResource(R.string.worldbook_test_none),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            Text(
                                stringResource(
                                    R.string.worldbook_test_result,
                                    match.entries.size,
                                    match.rendered.length,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            SelectionContainer {
                                Text(match.rendered, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }
}
