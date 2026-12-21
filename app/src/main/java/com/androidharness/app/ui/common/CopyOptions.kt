package com.androidharness.app.ui.common

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.androidharness.app.R
import com.androidharness.app.core.CopyText

internal fun copyToClipboard(context: Context, label: String, text: String) {
    if (text.isEmpty()) return
    runCatching {
        context.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(label, CopyText.clipboard(text)))
    }
}

internal fun shareText(context: Context, title: String, text: String) {
    if (text.isEmpty()) return
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, title)
        putExtra(Intent.EXTRA_TEXT, CopyText.clipboard(text))
    }
    runCatching {
        context.startActivity(Intent.createChooser(intent, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

internal data class CopyOption(val labelRes: Int, val share: Boolean = false, val text: () -> String)

@Composable
internal fun CopyOptionsMenuItems(options: List<CopyOption>, title: String, onDone: () -> Unit) {
    val context = LocalContext.current
    options.forEach { option ->
        ExpressiveDropdownMenuItem(
            text = { Text(context.getString(option.labelRes)) },
            onClick = {
                onDone()
                val text = option.text()
                if (option.share) shareText(context, title, text)
                else copyToClipboard(context, title, text)
            },
        )
    }
}

internal fun plainMarkdownShareOptions(plain: () -> String, markdown: () -> String, role: String = "assistant"): List<CopyOption> = listOf(
    CopyOption(R.string.copy_plain_text, text = plain),
    CopyOption(R.string.copy_markdown, text = markdown),
    CopyOption(R.string.copy_xml_source, text = { CopyText.xmlSource(role, markdown()) }),
    CopyOption(R.string.copy_share, share = true, text = markdown),
)
