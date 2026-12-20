package com.androidharness.app.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.androidharness.app.R
import com.androidharness.app.data.ThinkingOrbStyle
import com.androidharness.app.ui.effects.orbs.ThinkingOrb

/** The thinking icon: nine animated orbs plus the classic sparkle, each previewed live. */
@Composable
internal fun ThinkingOrbSection(selected: ThinkingOrbStyle, onSelect: (ThinkingOrbStyle) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.thinking_orb_title), style = MaterialTheme.typography.bodyLarge)
        Text(
            stringResource(R.string.thinking_orb_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ThinkingOrbStyle.entries.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { style ->
                        OrbChoice(style, style == selected, { onSelect(style) }, Modifier.weight(1f))
                    }
                    repeat(3 - row.size) { androidx.compose.foundation.layout.Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun OrbChoice(style: ThinkingOrbStyle, isSelected: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (isSelected) scheme.secondaryContainer else scheme.surfaceContainerLow,
        contentColor = if (isSelected) scheme.onSecondaryContainer else scheme.onSurface,
        border = BorderStroke(1.dp, if (isSelected) scheme.primary else scheme.outlineVariant),
        modifier = modifier.selectable(selected = isSelected, role = Role.RadioButton, onClick = onClick),
    ) {
        Column(
            Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (style == ThinkingOrbStyle.CLASSIC) {
                Icon(
                    painterResource(R.drawable.ic_chat_sparkle), null,
                    Modifier.size(44.dp), tint = scheme.primary,
                )
            } else {
                ThinkingOrb(style, displaySize = 44.dp, color = scheme.primary)
            }
            Text(
                stringResource(style.labelRes),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private val ThinkingOrbStyle.labelRes: Int
    get() = when (this) {
        ThinkingOrbStyle.CLASSIC -> R.string.thinking_orb_classic
        ThinkingOrbStyle.ORBITS -> R.string.thinking_orb_orbits
        ThinkingOrbStyle.GLOBE -> R.string.thinking_orb_globe
        ThinkingOrbStyle.RUBIK -> R.string.thinking_orb_rubik
        ThinkingOrbStyle.WAVE -> R.string.thinking_orb_wave
        ThinkingOrbStyle.WEB -> R.string.thinking_orb_web
        ThinkingOrbStyle.BRAID -> R.string.thinking_orb_braid
        ThinkingOrbStyle.RIBBON -> R.string.thinking_orb_ribbon
        ThinkingOrbStyle.RING -> R.string.thinking_orb_ring
        ThinkingOrbStyle.MORPH -> R.string.thinking_orb_morph
    }
