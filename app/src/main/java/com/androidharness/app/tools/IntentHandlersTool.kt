package com.androidharness.app.tools

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.webkit.MimeTypeMap
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** One activity that can handle an intent, as reported by PackageManager. */
data class IntentHandlerInfo(
    val packageName: String,
    val className: String,
    val label: String,
    val priority: Int,
    val isDefault: Boolean,
    val enabled: Boolean,
    val exported: Boolean,
    /** Why [enabled] is false ("app disabled", ...), or null when enabled. */
    val disabledReason: String? = null,
) {
    /** Can another app actually launch this handler via an implicit intent? */
    val usable: Boolean get() = enabled && exported
}

/**
 * Which apps handle an intent (e.g. VIEW a .mkv file), answered by
 * PackageManager.queryIntentActivities instead of scraping
 * `dumpsys package` output through shell. The dumpsys route took
 * ~49s on device, exited 141 (SIGPIPE from head/grep), and repeated
 * the same filter block per match; this returns one deduped line per
 * handler in milliseconds and never spawns a shell.
 *
 * Visibility (Android 11+ package filtering): only packages matching
 * the <queries> intent signatures in the manifest are visible, so the
 * manifest declares VIEW/SEND/SEND_MULTIPLE/EDIT by MIME type and by
 * scheme, plus SENDTO/DIAL by scheme and GET_CONTENT/OPEN_DOCUMENT by
 * MIME type. A handler for any other action can exist yet stay hidden;
 * the output says so instead of claiming none is installed. There is
 * deliberately no QUERY_ALL_PACKAGES permission.
 *
 * Disabled handlers are included (MATCH_DISABLED_COMPONENTS) and
 * tagged with the reason, because "installed but disabled" and "not
 * installed" need different advice. The default tag comes from
 * resolveActivity on the primary query variant only; when several
 * usable handlers have no default among them the output says Android
 * will show a chooser, rather than letting the first line look chosen.
 */
class IntentHandlersTool(
    private val query: (
        action: String,
        mimeType: String?,
        scheme: String?,
        extension: String?,
        resolveDefault: Boolean,
    ) -> List<IntentHandlerInfo>,
    private val mimeForExtension: (String) -> String? = { ext ->
        KNOWN_MIME[ext] ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    },
) : Tool {

    constructor(context: Context) : this(query = { action, mimeType, scheme, extension, resolveDefault ->
        queryPackageManager(context.applicationContext, action, mimeType, scheme, extension, resolveDefault)
    })

    override val name = "intent_handlers"
    override val description =
        "List installed apps/activities that handle an Android intent, e.g. which players open .mkv files " +
        "(action=VIEW, extension=mkv). Uses PackageManager directly — fast and deduped, marks the default " +
        "and disabled handlers. Use this instead of dumpsys/pm shell scraping for intent or MIME handler questions."
    override val parametersSchema = Schema.obj(
        mapOf(
            "action" to Schema.string(
                "Intent action: VIEW (default), SEND, SEND_MULTIPLE, EDIT, SENDTO, DIAL, " +
                    "GET_CONTENT, OPEN_DOCUMENT, or a full dotted action string (visibility may hide its handlers).",
            ),
            "extension" to Schema.string("File extension without dot, e.g. mkv, pdf, apk. Resolved to a MIME type."),
            "mime_type" to Schema.string("MIME type, e.g. video/x-matroska. Overrides extension."),
            "scheme" to Schema.string(
                "URI scheme to match, e.g. https, tel, mailto. Omit for files: content, file, " +
                    "and type-only handlers are all tried.",
            ),
            "package_name" to Schema.string("Only report handlers from this package."),
        ),
    )
    override val isReadOnly = true

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        fun arg(key: String) = runCatching { args[key]?.jsonPrimitive?.contentOrNull }.getOrNull()
            ?.trim()?.takeIf { it.isNotEmpty() }
        val rawAction = arg("action")
        val action = normalizeAction(rawAction)
        if (rawAction != null && action == rawAction && '.' !in rawAction) {
            return ToolResult(
                false,
                "Unknown action '$rawAction': use VIEW, SEND, SEND_MULTIPLE, EDIT, SENDTO, DIAL, " +
                    "GET_CONTENT, OPEN_DOCUMENT, or a full dotted action string. Next: retry with one of those.",
            )
        }
        val extension = arg("extension")?.substringAfterLast('.')?.lowercase()
        if (extension != null && !EXTENSION_PATTERN.matches(extension)) {
            return ToolResult(false, "extension '$extension' is not a file extension. Next: pass e.g. extension=mkv or mime_type instead.")
        }
        val mimeType = arg("mime_type")?.substringBefore(';')?.trim()?.lowercase()
            ?: extension?.let { mimeForExtension(it) }
        if (extension != null && mimeType == null) {
            return ToolResult(false, "Unknown file extension '$extension': pass mime_type explicitly. Next: retry with mime_type set.")
        }
        if (mimeType != null && !MIME_PATTERN.matches(mimeType)) {
            return ToolResult(false, "mime_type '$mimeType' is not a MIME type (expected type/subtype). Next: fix mime_type or pass extension instead.")
        }
        val scheme = arg("scheme")?.lowercase()
        if (scheme != null && !SCHEME_PATTERN.matches(scheme)) {
            return ToolResult(false, "scheme '$scheme' is not a URI scheme. Next: pass e.g. scheme=https or omit scheme for files.")
        }
        val onlyPackage = arg("package_name")
        // A file handler may declare content+mime, file+mime, or mime
        // only; one query shape misses the others, so try each variant
        // and dedupe. The default is resolved on the first (primary)
        // variant only, so [default] always means the same intent.
        val variants = queryVariants(action, mimeType, scheme)
        val handlers = try {
            variants.flatMapIndexed { index, variantScheme ->
                query(action, mimeType, variantScheme, extension, index == 0)
            }
        } catch (e: Exception) {
            return ToolResult(false, "Intent handler query failed: ${e.message}. Next: check the action/MIME values, do not fall back to dumpsys scraping.")
        }.filter { onlyPackage == null || it.packageName == onlyPackage }
        val schemeDisplay = when {
            scheme != null -> scheme
            mimeType != null -> "content+file+type-only"
            variants.size > 1 -> variants.joinToString("+")
            else -> variants.firstOrNull()
        }
        return ToolResult(
            true,
            formatHandlers(
                action = action,
                mimeType = mimeType,
                extension = extension,
                scheme = schemeDisplay,
                handlers = handlers,
                declaredAction = action in DECLARED_ACTIONS,
            ),
        )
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

        /** Actions with a <queries> signature in the manifest. */
        internal val DECLARED_ACTIONS = setOf(
            Intent.ACTION_VIEW,
            Intent.ACTION_SEND,
            Intent.ACTION_SEND_MULTIPLE,
            Intent.ACTION_EDIT,
            Intent.ACTION_SENDTO,
            Intent.ACTION_DIAL,
            Intent.ACTION_GET_CONTENT,
            Intent.ACTION_OPEN_DOCUMENT,
        )

        private val EXTENSION_PATTERN = Regex("[a-z0-9][a-z0-9+-]{0,15}")
        private val MIME_PATTERN = Regex("""(\*/\*|[a-z0-9][a-z0-9!#\$&^_.+-]*/(\*|[a-z0-9][a-z0-9!#\$&^_.+-]*))""")
        private val SCHEME_PATTERN = Regex("[a-z][a-z0-9+.-]*")

        internal fun normalizeAction(raw: String?): String = when (raw?.uppercase()) {
            null, "", "VIEW", "OPEN" -> Intent.ACTION_VIEW
            "SEND" -> Intent.ACTION_SEND
            "SEND_MULTIPLE" -> Intent.ACTION_SEND_MULTIPLE
            "EDIT" -> Intent.ACTION_EDIT
            "SENDTO" -> Intent.ACTION_SENDTO
            "DIAL" -> Intent.ACTION_DIAL
            "GET_CONTENT" -> Intent.ACTION_GET_CONTENT
            "OPEN_DOCUMENT" -> Intent.ACTION_OPEN_DOCUMENT
            else -> raw!!
        }

        /**
         * Schemes to query, primary first; a null entry is a type-only
         * (or bare-action) intent with no data URI.
         */
        internal fun queryVariants(action: String, mimeType: String?, scheme: String?): List<String?> = when {
            scheme != null -> listOf(scheme)
            mimeType != null -> listOf("content", "file", null)
            action == Intent.ACTION_DIAL -> listOf("tel")
            action == Intent.ACTION_SENDTO -> listOf("mailto", "smsto")
            else -> listOf(null)
        }

        internal fun formatHandlers(
            action: String,
            mimeType: String?,
            extension: String?,
            scheme: String?,
            handlers: List<IntentHandlerInfo>,
            declaredAction: Boolean = true,
        ): String {
            val what = buildString {
                append(action.substringAfterLast('.'))
                if (mimeType != null) append(' ').append(mimeType)
                if (extension != null) append(" (.").append(extension).append(')')
                if (scheme != null) append(" scheme=").append(scheme)
            }
            val visibilityNote = if (declaredAction) {
                ""
            } else {
                " Note: this action has no <queries> declaration, so package visibility " +
                    "may hide handlers that are installed."
            }
            // PackageManager can repeat a component per matching filter
            // and per query variant; one line per component, usable
            // handlers first, then the default, then priority. Merge
            // flags across repeats so a [default] or enabled report
            // from any variant is not lost to a higher-priority repeat.
            val deduped = handlers
                .groupBy { it.packageName to it.className }
                .values.map { group ->
                    val best = group.maxBy { it.priority }
                    val anyEnabled = group.any { it.enabled }
                    best.copy(
                        isDefault = group.any { it.isDefault },
                        enabled = anyEnabled,
                        disabledReason = if (anyEnabled) null else group.firstNotNullOfOrNull { it.disabledReason },
                    )
                }
                .sortedWith(
                    compareByDescending<IntentHandlerInfo> { it.usable }
                        .thenByDescending { it.isDefault }
                        .thenByDescending { it.priority }
                        .thenBy { it.label.lowercase() },
                )
            if (deduped.isEmpty()) {
                return "No visible installed app handles $what. " +
                    "Package visibility can hide handlers not declared in <queries>; " +
                    "a handler that only declares a different scheme/type will not match either." +
                    visibilityNote
            }
            val usable = deduped.count { it.usable }
            val disabled = deduped.count { !it.enabled }
            val notExported = deduped.count { it.enabled && !it.exported }
            return buildString {
                append(deduped.size).append(" handler(s) for ").append(what)
                    .append(" (").append(usable).append(" usable")
                if (disabled > 0) append(", ").append(disabled).append(" disabled")
                if (notExported > 0) append(", ").append(notExported).append(" not exported")
                append("):\n")
                when {
                    usable == 0 -> append(
                        "No usable handler: every listed handler is disabled or not exported, " +
                            "so nothing here can open it until one is enabled.\n",
                    )
                    deduped.none { it.isDefault && it.usable } && usable > 1 -> append(
                        "default: none listed — Android will show a chooser " +
                            "(unless a default outside this list applies).\n",
                    )
                    deduped.none { it.isDefault && it.usable } -> append(
                        "default: the only usable handler listed.\n",
                    )
                }
                deduped.take(MAX_HANDLERS).forEach { h ->
                    append("- ").append(h.label)
                        .append(" (").append(h.packageName).append('/').append(h.className).append(')')
                    if (h.isDefault && h.usable) append(" [default]")
                    if (h.isDefault && !h.usable) append(" [stale default]")
                    if (!h.enabled) {
                        append(" [disabled")
                        if (h.disabledReason != null) append(": ").append(h.disabledReason)
                        append(']')
                    }
                    if (!h.exported) append(" [not exported]")
                    append(" priority=").append(h.priority).append('\n')
                }
                if (deduped.size > MAX_HANDLERS) {
                    append("…and ").append(deduped.size - MAX_HANDLERS).append(" more (narrow with package_name).")
                }
                append(visibilityNote)
            }.trimEnd()
        }

        private const val MAX_HANDLERS = 50

        private fun queryPackageManager(
            context: Context,
            action: String,
            mimeType: String?,
            scheme: String?,
            extension: String?,
            resolveDefault: Boolean,
        ): List<IntentHandlerInfo> {
            val pm = context.packageManager
            val intent = Intent(action).addCategory(Intent.CATEGORY_DEFAULT)
            when {
                mimeType != null && scheme != null -> intent.setDataAndType(
                    // The extension in the path lets pathPattern /
                    // pathSuffix filters (e.g. ".*\\.mkv") match too.
                    Uri.parse(
                        scheme + "://intent-handlers.invalid/file" +
                            if (extension != null) ".$extension" else "",
                    ),
                    mimeType,
                )
                mimeType != null -> intent.setType(mimeType)
                scheme != null -> intent.data = Uri.parse("$scheme://intent-handlers.invalid/")
            }
            // Explicit disabled flags instead of MATCH_ALL: disabled
            // handlers are reported (and tagged), but nothing else
            // about result filtering changes. DISABLED_UNTIL_USED apps
            // come back reported as enabled, so the enabled setting is
            // checked per package below and they are tagged disabled.
            @Suppress("DEPRECATION")
            val resolved = pm.queryIntentActivities(
                intent,
                PackageManager.MATCH_DISABLED_COMPONENTS or
                    PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS,
            )
            val defaultComponent = if (!resolveDefault) {
                null
            } else {
                @Suppress("DEPRECATION")
                pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
                    ?.activityInfo
                    // No default set: resolveActivity returns the system
                    // chooser (package "android"), which is not a handler.
                    ?.takeIf { it.packageName != "android" }
                    ?.let { it.packageName to it.name }
            }
            val appSettings = mutableMapOf<String, Int>()
            return resolved.mapNotNull { info ->
                val activity = info.activityInfo ?: return@mapNotNull null
                val appSetting = appSettings.getOrPut(activity.packageName) {
                    runCatching { pm.getApplicationEnabledSetting(activity.packageName) }
                        .getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
                }
                val componentSetting = runCatching {
                    pm.getComponentEnabledSetting(ComponentName(activity.packageName, activity.name))
                }.getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
                // activity.enabled alone is the manifest value: it
                // misses a disabled app, a runtime-disabled component,
                // and disabled-until-used. isEnabled() folds in the
                // application state; the settings catch the rest.
                val disabledReason = when {
                    appSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED ->
                        "disabled until used"
                    appSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
                        appSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ->
                        "app disabled"
                    componentSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ->
                        "component disabled"
                    activity.applicationInfo?.enabled == false -> "app disabled"
                    !activity.enabled -> "manifest disabled"
                    else -> null
                }
                IntentHandlerInfo(
                    packageName = activity.packageName,
                    className = activity.name,
                    label = runCatching { info.loadLabel(pm).toString() }.getOrNull()
                        ?.takeIf { it.isNotBlank() } ?: activity.packageName,
                    priority = info.priority,
                    isDefault = (activity.packageName to activity.name) == defaultComponent,
                    enabled = disabledReason == null && activity.isEnabled,
                    exported = activity.exported,
                    disabledReason = disabledReason,
                )
            }
        }
    }
}
