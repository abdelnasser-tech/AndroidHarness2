package com.androidharness.app.tools

import java.net.InetAddress
import java.security.MessageDigest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Per-call effect classification for the network tools.
 *
 * A tool-level `isReadOnly = true` used to auto-approve every http_request in
 * Confirm-risky mode, including POST/DELETE with a body and the stored GitHub
 * token attached. Read-only is a property of the *call*, not the tool: only a
 * plain, anonymous GET/HEAD to a public-looking URL with no body, no custom
 * headers and no long query payload may skip approval. Everything else asks.
 *
 * Residual risk, by design: a short public GET can still encode a small
 * secret in its path/query (that is true of web_search too). The query cap
 * below keeps bulk exfiltration behind an approval card; it cannot make an
 * arbitrary URL fetch information-theoretically safe.
 */
internal object NetCallPolicy {
    /** Encoded query longer than this is treated as a payload, not a lookup. */
    const val MAX_AUTO_QUERY_CHARS = 256

    private fun argString(args: JsonObject, key: String): String? =
        runCatching { args[key]?.jsonPrimitive?.contentOrNull }.getOrNull()

    /**
     * True when [host] is a literal private/loopback/link-local address or a
     * name that only ever resolves locally (localhost, *.local, *.lan, ...).
     * Hostnames that merely *resolve* privately are caught at fetch time by
     * DNS validation in the tools; this check is the synchronous, no-network
     * half used for approval classification.
     */
    fun isLocalOrPrivateHost(host: String?): Boolean {
        val h = host?.lowercase()?.trimEnd('.')?.trim('[', ']') ?: return true
        if (h.isEmpty()) return true
        if (h == "localhost" || h.endsWith(".localhost")) return true
        // IP literals first: an IPv6 literal contains no dot, so the
        // bare-name rule below would call every public IPv6 address local.
        // A zone id (fe80::1%eth0) names a local interface; classify the
        // address part, which is link-local in every zoned case that matters.
        ipLiteral(h.substringBefore('%'))?.let { return !PublicHttpAddresses.isPublic(it) }
        if (listOf(".local", ".lan", ".internal", ".home", ".intranet", ".test", ".invalid", ".example")
            .any(h::endsWith)) return true
        if (!h.contains('.')) return true // bare intranet name, never a public FQDN
        return false
    }

    /** Parses [host] only when it is written as an IP literal; never does DNS. */
    fun ipLiteral(host: String): InetAddress? {
        val v4 = host.split('.')
        val isV4 = v4.size == 4 && v4.all { part ->
            part.isNotEmpty() && part.all(Char::isDigit) && (part.toIntOrNull() ?: 999) in 0..255
        }
        val isV6 = ':' in host && host.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
        if (!isV4 && !isV6) return null
        return runCatching { InetAddress.getByName(host) }.getOrNull()
    }

    /** A URL that may be fetched without asking: public-looking, no credentials, no payload query. */
    fun isAutoFetchableUrl(url: HttpUrl?): Boolean {
        if (url == null) return false
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
        if (isLocalOrPrivateHost(url.host)) return false
        if ((url.encodedQuery?.length ?: 0) > MAX_AUTO_QUERY_CHARS) return false
        return true
    }

    fun isAutoFetchableUrl(raw: String?): Boolean = isAutoFetchableUrl(raw?.toHttpUrlOrNull())

    /** http_request: only a plain anonymous GET/HEAD is read-only. */
    fun httpRequestIsReadOnly(args: JsonObject): Boolean {
        val method = (argString(args, "method") ?: "GET").uppercase()
        if (method != "GET" && method != "HEAD") return false
        if (!argString(args, "body").isNullOrEmpty()) return false
        val headers = runCatching { args["headers"]?.jsonObject }.getOrNull()
        if (!headers.isNullOrEmpty()) return false
        val url = argString(args, "url")?.toHttpUrlOrNull() ?: return false
        val githubAuth = runCatching { args["github_auth"]?.jsonPrimitive?.booleanOrNull }.getOrNull()
        // Any call the stored token would ride on asks first, even a GET:
        // an authenticated read of a private repo is not a public fetch.
        if (GithubAuthPolicy.shouldAttach(url.host, githubAuth)) return false
        return isAutoFetchableUrl(url)
    }

    /** web_fetch / browser_read: a plain public URL read is read-only. */
    fun urlReadIsReadOnly(args: JsonObject): Boolean = isAutoFetchableUrl(argString(args, "url"))

    /**
     * Grant key for a network call. Bound to the exact request (method, URL,
     * headers, body) and marked `once:` so it can never be saved as a standing
     * approval: remembering "http_request" must not pre-approve the next,
     * different request. Repeating the identical call in the same run is the
     * only reuse.
     */
    fun exactCallGrantKey(tool: String, args: JsonObject): String {
        val canonical = buildString {
            append(tool).append('\n')
            append((argString(args, "method") ?: "GET").uppercase()).append('\n')
            append(argString(args, "url").orEmpty()).append('\n')
            val headers = runCatching { args["headers"]?.jsonObject }.getOrNull()
            headers?.entries?.sortedBy { it.key.lowercase() }?.forEach { (k, v) ->
                append(k.lowercase()).append(": ").append(runCatching { v.jsonPrimitive.contentOrNull }.getOrNull().orEmpty()).append('\n')
            }
            append(argString(args, "body").orEmpty())
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return "$tool#once:" + digest.joinToString("") { "%02x".format(it) }
    }
}
