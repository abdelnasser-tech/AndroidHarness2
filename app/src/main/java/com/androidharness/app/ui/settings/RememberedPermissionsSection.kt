package com.androidharness.app.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidharness.app.R
import com.androidharness.app.AppContainer
import com.androidharness.app.agent.GrantLabel
import com.androidharness.app.agent.grantLabel
import com.androidharness.app.ui.common.SecureScreenEffect
import com.androidharness.app.ui.common.TextButton

@Composable
internal fun RememberedPermissionsSection(container: AppContainer) {
    val grants by container.runManager.rememberedGrants.collectAsStateWithLifecycle()
    // Every grant, not just the current project's: runs scope saved
    // approvals to the chat's whole workspace selection, which the
    // single current project never equals, so filtering hid exactly
    // the grants this revocation surface exists for.
    val selected = grants
    SecureScreenEffect(container, selected.isNotEmpty())
    SettingsPanel(Modifier.fillMaxWidth().settingsAnchor(R.string.settings_permissions_title)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.settings_permissions_title), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.settings_permissions_note),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (selected.isEmpty()) Text(stringResource(R.string.settings_permissions_empty), style = MaterialTheme.typography.bodyMedium)
            else if (selected.size > 1) TextButton(onClick = {
                selected.map { it.workspacePath }.distinct().forEach(container.runManager::revokeAllGrants)
            }) {
                Text(stringResource(R.string.settings_permissions_revoke_all))
            }
            selected.forEach { grant ->
                HorizontalDivider()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        val label = grantLabel(grant.key)
                        Text(if (label.backend != null) stringResource(R.string.settings_permissions_shell,
                            label.title, if (label.backend == "auto")
                                stringResource(R.string.settings_permissions_backend_auto) else label.backend)
                            else label.title, style = MaterialTheme.typography.bodyMedium)
                        label.monospace?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        }
                        label.detail?.let { detail ->
                            Text(when (detail) {
                                is GrantLabel.Detail.ExactCall ->
                                    stringResource(R.string.settings_permissions_exact_call, detail.fingerprint)
                                GrantLabel.Detail.OnceOnly ->
                                    stringResource(R.string.settings_permissions_once)
                                is GrantLabel.Detail.Cwd -> stringResource(R.string.settings_permissions_cwd,
                                    if (detail.path == ".") stringResource(R.string.settings_permissions_workspace_root)
                                    else detail.path)
                                GrantLabel.Detail.Legacy ->
                                    stringResource(R.string.settings_permissions_legacy)
                                is GrantLabel.Detail.Raw -> detail.text
                            }, style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(grant.workspacePath, style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(if (grant.saved) stringResource(R.string.settings_permissions_saved)
                            else stringResource(R.string.settings_permissions_run, grant.sessionId.take(8)), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = { container.runManager.revokeGrant(grant) }) { Text(stringResource(R.string.settings_action_revoke)) }
                }
            }
        }
    }
}
