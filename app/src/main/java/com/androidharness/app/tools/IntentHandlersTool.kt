package com.androidharness.app.tools

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.webkit.MimeTypeMap
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/** One activity that can handle an intent, as reported by PackageManager. */
internal data class IntentHandlerInfo(
    val packageName: String,
    val className: String,
    val label: String,
    val priority: Int,
    val isDefault: Boolean,
    val enabled: Boolean,
    val exported: Boolean,
)

/**
 * Which apps handle an intent (e.g. VIEW a .mkv file), answered by
 * PackageManager.queryIntentActivities instead of scraping
 * `dumpsys package` output through shell. The dumpsys route took
 * ~49s on device, exited 141 (SIGPIPE from head/grep), and repeated
 * the same filter block per match; this returns one deduped line per
 * handler in milliseconds and never spawns a shell.
 */
class IntentHandlersTool(
    private val query: (action: String, mimeType: String?, scheme: String?) -> List<IntentHandlerInfo>,
    private val mimeForExtension: (String) -> String? = { ext ->
        KNOWN_MIME[ext] ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    },
) : Tool {

    constructor(context: Context) : this(query = { action, mimeType, scheme ->
        queryPackageManager(context.applicationContext, action, mimeType, scheme)
    })

    override val name = "intent_handlers"
    override val description =
        "List installed apps/activities that handle an Android intent, e.g. which players open .mkv files " +
        "(action=VIEW, extension=mkv). Uses PackageManager directly — fast and deduped. " +
        "Use this instead of dumpsys/pm shell scraping for intent or MIME handler questions."
    override val parametersSchema = Schema.obj(
        mapOf(
            "action" to Schema.string("Intent action: VIEW (default), SEND, EDIT, or a full action string."),
            "extension" to Schema.string("File extension without dot, e.g. mkv, pdf, apk. Resolved to a MIME type."),
            "mime_type" to Schema.string("MIME type, e.g. video/x-matroska. Overrides extension."),
            "scheme" to Schema.string("URI scheme to match, e.g. content (default for files), file, http, https."),
            "package_name" to Schema.string("Only report handlers from this package."),
        ),
    )
    override val isReadOnly = true

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        fun arg(key: String) = args[key]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() }
        val action = normalizeAction(arg("action"))
        val extension = arg("extension")?.removePrefix(".")?.lowercase()
        val mimeType = arg("mime_type")?.lowercase()
            ?: extension?.let { mimeForExtension(it) }
        if (extension != null && mimeType == null) {
            return ToolResult(false, "Unknown file extension '$extension': pass mime_type explicitly. Next: retry with mime_type set.")
        }
        if (mimeType != null && !mimeType.contains('/')) {
            return ToolResult(false, "mime_type '$mimeType' is not a MIME type (expected type/subtype). Next: fix mime_type or pass extension instead.")
        }
        val scheme = arg("scheme")?.lowercase() ?: if (mimeType != null) "content" else null
        val onlyPackage = arg("package_name")
        val handlers = try {
            query(action, mimeType, scheme)
        } catch (e: Exception) {
            return ToolResult(false, "Intent handler query failed: ${e.message}. Next: check the action/MIME values, do not fall back to dumpsys scraping.")
        }.filter { onlyPackage == null || it.packageName == onlyPackage }
        return ToolResult(true, formatHandlers(action, mimeType, extension, scheme, handlers))
    }

    companion object {
        // Extensions Android's MimeTypeMap misses or maps inconsistently.
        internal val KNOWN_MIME = mapOf(
            "mkv" to "video/x-matroska",
            "mka" to "audio/x-matroska",
            "webm" to "video/webm",
            "avi" to "video/x-msvideo",
            "mov" to "video/quicktime",
            "flac" to "audio/flac",
            "opus" to "audio/opus",
            "epub" to "application/epub+zip",
            "apk" to "application/vnd.android.package-archive",
        )

        internal fun normalizeAction(raw: String?): String = when (raw?.uppercase()) {
            null, "", "VIEW" -> Intent.ACTION_VIEW
            "SEND" -> Intent.ACTION_SEND
            "EDIT" -> Intent.ACTION_EDIT
            "OPEN" -> Intent.ACTION_VIEW
            else -> raw
        }

        internal fun formatHandlers(
            action: String,
            mimeType: String?,
            extension: String?,
            scheme: String?,
            handlers: List<IntentHandlerInfo>,
        ): String {
            val what = buildString {
                append(action.substringAfterLast('.'))
                if (mimeType != null) append(' ').append(mimeType)
                if (extension != null) append(" (.").append(extension).append(')')
                if (scheme != null) append(" scheme=").append(scheme)
            }
            // PackageManager can repeat a component per matching filter;
            // one line per component, default first, then priority.
            val deduped = handlers
                .groupBy { it.packageName to it.className }
                .values.map { group -> group.maxBy { it.priority } }
                .sortedWith(compareByDescending<IntentHandlerInfo> { it.isDefault }
                    .thenByDescending { it.priority }
                    .thenBy { it.label.lowercase() })
            if (deduped.isEmpty()) {
                return "No installed app handles $what. " +
                    "Package visibility can hide handlers not declared in <queries>; " +
                    "a handler that only declares a different scheme/type will not match either."
            }
            return buildString {
                append(deduped.size).append(" handler(s) for ").append(what).append(":\n")
                deduped.take(MAX_HANDLERS).forEach { h ->
                    append("- ").append(h.label)
                        .append(" (").append(h.packageName).append('/').append(h.className).append(')')
                    if (h.isDefault) append(" [default]")
                    if (!h.enabled) append(" [disabled]")
                    if (!h.exported) append(" [not exported]")
                    append(" priority=").append(h.priority).append('\n')
                }
                if (deduped.size > MAX_HANDLERS) {
                    append("…and ").append(deduped.size - MAX_HANDLERS).append(" more (narrow with package_name).")
                }
            }.trimEnd()
        }

        private const val MAX_HANDLERS = 50

        private fun queryPackageManager(
            context: Context,
            action: String,
            mimeType: String?,
            scheme: String?,
        ): List<IntentHandlerInfo> {
            val pm = context.packageManager
            val intent = Intent(action).addCategory(Intent.CATEGORY_DEFAULT)
            when {
                mimeType != null -> intent.setDataAndType(
                    Uri.parse("${scheme ?: "content"}://intent-handlers.invalid/file"),
                    mimeType,
                )
                scheme != null -> intent.data = Uri.parse("$scheme://intent-handlers.invalid/")
            }
            @Suppress("DEPRECATION")
            val resolved = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            val defaultComponent = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.let { it.packageName to it.name }
            return resolved.mapNotNull { info ->
                val activity = info.activityInfo ?: return@mapNotNull null
                IntentHandlerInfo(
                    packageName = activity.packageName,
                    className = activity.name,
                    label = info.loadLabel(pm).toString(),
                    priority = info.priority,
                    isDefault = (activity.packageName to activity.name) == defaultComponent,
                    enabled = activity.enabled,
                    exported = activity.exported,
                )
            }
        }
    }
}
