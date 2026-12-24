package com.androidharness.app.tools.mcp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Persisted per-server OAuth state: the discovered authorization-server
 * plumbing plus the current tokens. One JSON blob in the app's KeyStore.
 */
@Serializable
data class McpOAuthState(
    val context: McpOAuthContext,
    val accessToken: String = "",
    val refreshToken: String? = null,
    /** Epoch ms when the access token expires; null when the server says nothing. */
    val expiresAtMs: Long? = null,
    /**
     * SHA-256 config digest ([McpServerConfig.grantBinding]) of the exact
     * server configuration these tokens were minted for: transport, full
     * endpoint URL (path included, not just origin), and static headers.
     * Null on records written before config binding existed; those fail
     * closed and require one re-authentication rather than being adopted
     * by whatever same-named, same-origin config is current now.
     */
    val configBinding: String? = null,
) {
    fun accessTokenValid(nowMs: Long = System.currentTimeMillis()): Boolean =
        accessToken.isNotBlank() && (expiresAtMs == null || nowMs < expiresAtMs - 30_000)
}

/** Discovered OAuth endpoints for one MCP server (RFC 9728 + RFC 8414). */
@Serializable
data class McpOAuthContext(
    /** Canonical resource identifier sent as the RFC 8707 `resource` parameter. */
    val resource: String,
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val registrationEndpoint: String? = null,
    val clientId: String? = null,
    val clientSecret: String? = null,
    val scopes: String? = null,
    val resourceMetadataUrl: String? = null,
    /** Authorization-server issuer validated during discovery (RFC 8414). */
    val issuer: String? = null,
    /** Origin (scheme://host:port) of the configured MCP server these tokens belong to. */
    val serverOrigin: String? = null,
    /** RFC 9207: the AS promises an `iss` parameter on the redirect. */
    val authorizationResponseIssSupported: Boolean = false,
)

@Serializable
data class McpOAuthTokens(
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresAtMs: Long? = null,
)

/**
 * The MCP authorization flow (spec 2025-06-18): OAuth 2.1 with PKCE against
 * an authorization server discovered through Protected Resource Metadata,
 * self-registering via Dynamic Client Registration when available.
 * Verified against Supabase's MCP: 401 + `WWW-Authenticate: …
 * resource_metadata="https://mcp.supabase.com/.well-known/oauth-protected-resource/mcp?…"`
 * → authorization_servers ["https://api.supabase.com"] → AS metadata with a
 * registration_endpoint and S256 PKCE.
 */
object McpOAuth {

    /**
     * Redirect target for the browser round-trip. The MCP spec asks for
     * localhost/HTTPS redirects; a custom scheme is the pragmatic choice for
     * a native Android app and is accepted because we register it ourselves
     * during Dynamic Client Registration.
     *
     * Residual that cannot be fixed on a custom scheme: Android never
     * verifies private-use schemes (RFC 8252 §7.1), so any installed app
     * can claim this one and receive the redirect (code + state) or force a
     * chooser. PKCE S256 means a claimant cannot exchange the code, and the
     * 48-byte state + strict parse + single-use consume stop forged/replayed
     * redirects, but code/state disclosure and denial of the flow remain
     * possible. Verified App Links (RFC 8252 §7.2 claimed HTTPS) would close
     * it and are not available: they need an HTTPS domain we control serving
     * /.well-known/assetlinks.json, and this app has no such domain. The
     * available hardening is detection: [competingRedirectHandlers] +
     * [redirectHijackRefusal] refuse to start when another app claims the
     * scheme, so the code is never sent into a contested redirect.
     */
    const val REDIRECT_URI = "androidharness2://mcp/oauth"

    /**
     * Packages other than [ownPackage] that resolve the redirect intent —
     * i.e. apps that could receive the OAuth redirect instead of us.
     * Deterministic (distinct, sorted) so the refusal message is stable.
     */
    fun competingRedirectHandlers(
        handlerPackages: Collection<String>,
        ownPackage: String,
    ): List<String> = handlerPackages
        .map { it.trim() }
        .filter { it.isNotEmpty() && it != ownPackage }
        .distinct()
        .sorted()

    /**
     * Honest refusal when the redirect scheme is contested, or null when it
     * is ours alone. Refusing before discovery/registration means no code,
     * state, or PKCE challenge is ever minted into a hijackable flow; the
     * cost is that a claimant can deny MCP sign-in until removed, which is
     * the same denial it could already cause by taking the redirect — now
     * named instead of silent.
     */
    fun redirectHijackRefusal(claimants: List<String>): String? {
        if (claimants.isEmpty()) return null
        val named = claimants.take(3).joinToString(", ")
        val more = if (claimants.size > 3) " and ${claimants.size - 3} more" else ""
        return "Another app ($named$more) also claims $REDIRECT_URI, so the " +
            "sign-in redirect could go to it instead of AndroidHarness. " +
            "Authentication was not started. Disable or uninstall that app, " +
            "or clear its \"open by default\" for this link, then try again."
    }

    private val json = Json { ignoreUnknownKeys = true }

    // --- endpoint validation -----------------------------------------------------
    //
    // Every URL in the OAuth chain is server-controlled (WWW-Authenticate
    // header, protected-resource metadata, AS metadata), yet the app GETs
    // them, POSTs codes/verifiers/refresh tokens to them, and opens one in a
    // browser for credential entry. Without a gate, a malicious or
    // compromised MCP server turns Authenticate (and unattended refresh)
    // into SSRF against loopback/LAN and secret exfiltration to an arbitrary
    // host. The gate: https only, except http to a loopback endpoint when
    // the configured server itself is loopback (local dev); no userinfo or
    // fragment; private/link-local/.local/single-label hosts only when the
    // configured server is in the same class, so metadata cannot redirect
    // secrets to a different LAN host than the one the user configured.
    // Hostname checks are literal only — a public name resolving to a
    // private address (DNS rebinding) is not caught here.

    private enum class HostClass { PUBLIC, LOOPBACK, PRIVATE, MDNS }

    private data class ParsedHttpUrl(
        val scheme: String,
        val host: String,
        val port: Int,
        val path: String,
        val hostClass: HostClass,
    ) {
        val origin: String get() =
            "$scheme://${if (host.contains(':')) "[$host]" else host}:$port"
    }

    /** Normalized origin (scheme://host:effective-port), or null if not http(s). */
    fun serverOrigin(url: String?): String? =
        url?.let { parseHttpUrl(it)?.origin }

    /** Origin a stored context is bound to; legacy state derives it from the resource. */
    internal fun boundServerOrigin(ctx: McpOAuthContext): String? =
        ctx.serverOrigin ?: serverOrigin(ctx.resource)

    /**
     * Whole-state gate before any token is emitted or refreshed: the state
     * must carry the config digest of the *current* configuration (legacy
     * unbound records and any endpoint/path/transport/header change fail),
     * its origin must be the configured origin, and its discovered context
     * must still pass [validateContext]. Origin alone was not enough: a
     * same-host path swap (another tenant/resource on one origin) used to
     * inherit the previous endpoint's bearer and refresh tokens.
     */
    internal fun stateUsableFor(state: McpOAuthState, config: McpServerConfig): Boolean {
        val url = config.url ?: return false
        if (!config.isRemote) return false
        val binding = state.configBinding ?: return false
        if (!MessageDigest.isEqual(
                binding.toByteArray(Charsets.UTF_8),
                config.grantBinding().toByteArray(Charsets.UTF_8),
            )
        ) return false
        val bound = boundServerOrigin(state.context) ?: return false
        if (bound != serverOrigin(url)) return false
        return validateContext(state.context, url)
    }

    /** True when [candidate] is an http(s) URL on exactly [base]'s origin. */
    internal fun sameOrigin(base: String, candidate: String): Boolean {
        val origin = serverOrigin(base) ?: return false
        return serverOrigin(candidate) == origin
    }

    internal fun validateOAuthUrl(url: String, serverUrl: String): Boolean {
        val server = parseHttpUrl(serverUrl) ?: return false
        val endpoint = parseHttpUrl(url) ?: return false
        if (endpoint.scheme == "http" &&
            (server.hostClass != HostClass.LOOPBACK ||
                endpoint.hostClass != HostClass.LOOPBACK)
        ) return false
        if (endpoint.hostClass != HostClass.PUBLIC &&
            endpoint.hostClass != server.hostClass
        ) return false
        return true
    }

    /**
     * Whole-context gate, re-applied to persisted state before any token is
     * emitted or refreshed: resource origin must be the configured server's
     * origin, every endpoint must pass [validateOAuthUrl], and a stored
     * server origin must match the current config.
     */
    internal fun validateContext(ctx: McpOAuthContext, serverUrl: String): Boolean {
        val origin = serverOrigin(serverUrl) ?: return false
        if (ctx.serverOrigin != null && ctx.serverOrigin != origin) return false
        if (!validateOAuthUrl(ctx.resource, serverUrl)) return false
        if (serverOrigin(ctx.resource) != origin) return false
        if (!validateOAuthUrl(ctx.authorizationEndpoint, serverUrl)) return false
        if (!validateOAuthUrl(ctx.tokenEndpoint, serverUrl)) return false
        ctx.registrationEndpoint?.let {
            if (!validateOAuthUrl(it, serverUrl)) return false
        }
        ctx.resourceMetadataUrl?.let {
            if (!validateOAuthUrl(it, serverUrl)) return false
        }
        ctx.issuer?.let { if (!validateOAuthUrl(it, serverUrl)) return false }
        ctx.clientId?.let {
            if (it.isBlank() || it.length > 512 || it.any { c -> c.isISOControl() }) {
                return false
            }
        }
        ctx.scopes?.let {
            if (it.length > 4096 || it.any { c -> c.isISOControl() }) return false
        }
        return true
    }

    /** Issuer comparison tolerant of case, default port, and trailing slash. */
    internal fun issuersEqual(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        fun canonical(raw: String): String? {
            val parsed = parseHttpUrl(raw) ?: return null
            val path = parsed.path.trimEnd('/')
            return parsed.origin + path
        }
        val ca = canonical(a) ?: return false
        return ca == canonical(b)
    }

    /**
     * RFC 9207 mix-up defense: an `iss` on the redirect must name the
     * discovered issuer, and must be present when the AS advertised it.
     */
    internal fun redirectIssuerValid(ctx: McpOAuthContext, iss: String?): Boolean = when {
        iss != null -> issuersEqual(iss, ctx.issuer)
        ctx.authorizationResponseIssSupported -> false
        else -> true
    }

    private fun parseHttpUrl(raw: String): ParsedHttpUrl? {
        if (raw.isEmpty() || raw.length > 8192) return null
        if (raw.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
        val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "https" && scheme != "http") return null
        if (uri.userInfo != null || uri.fragment != null) return null
        val rawHost = uri.host?.lowercase()?.trimEnd('.')
            ?.removePrefix("[")?.removeSuffix("]") ?: return null
        if (rawHost.isEmpty()) return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        val hostClass = classifyHost(rawHost) ?: return null
        val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80
        return ParsedHttpUrl(scheme, rawHost, port, uri.path ?: "", hostClass)
    }

    private fun classifyHost(host: String): HostClass? {
        if (host.contains(':')) return classifyIpv6(host)
        if (host == "localhost" || host.endsWith(".localhost")) return HostClass.LOOPBACK
        // Numeric-looking hosts must be strict dotted quads; integer/octal/hex
        // forms (2130706433, 0177.0.0.1, 0x7f000001) are resolver-dependent.
        if (host.all { it.isDigit() || it == '.' } || host.startsWith("0x")) {
            val octets = parseIpv4(host) ?: return null
            return classifyIpv4(octets)
        }
        if (host.startsWith(".") || host.contains("..")) return null
        val labels = host.split('.')
        if (labels.any { label ->
                label.isEmpty() || label.length > 63 ||
                    label.first() == '-' || label.last() == '-' ||
                    !label.all { it.isLetterOrDigit() || it == '-' }
            }
        ) return null
        return when {
            host.endsWith(".local") -> HostClass.MDNS
            labels.size == 1 -> HostClass.PRIVATE
            host.endsWith(".internal") || host.endsWith(".lan") ||
                host.endsWith(".home") || host.endsWith(".corp") -> HostClass.PRIVATE
            else -> HostClass.PUBLIC
        }
    }

    private fun parseIpv4(host: String): List<Int>? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        return parts.map { part ->
            if (part.isEmpty() || part.length > 3) return null
            if (part.length > 1 && part.first() == '0') return null
            part.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
        }
    }

    private fun classifyIpv4(o: List<Int>): HostClass? = when {
        o[0] == 127 -> HostClass.LOOPBACK
        o.all { it == 0 } -> null // unspecified: never a real endpoint
        o[0] == 10 || o[0] == 0 ||
            (o[0] == 172 && o[1] in 16..31) ||
            (o[0] == 192 && o[1] == 168) ||
            (o[0] == 169 && o[1] == 254) ||
            (o[0] == 100 && o[1] in 64..127) ||
            (o[0] == 192 && o[1] == 0) ||
            (o[0] == 198 && o[1] in 18..19) ||
            o[0] >= 240 ||
            (o[0] == 192 && o[1] == 0 && o[2] == 2) ||
            (o[0] == 198 && o[1] == 51 && o[2] == 100) ||
            (o[0] == 203 && o[1] == 0 && o[2] == 113) -> HostClass.PRIVATE
        else -> HostClass.PUBLIC
    }

    private fun classifyIpv6(host: String): HostClass? {
        if (!host.all { it.isDigit() || it in 'a'..'f' || it == ':' || it == '.' }) return null
        val lower = host.lowercase()
        if (lower == "::") return null
        if (lower == "::1") return HostClass.LOOPBACK
        // IPv4-mapped/compatible forms classify by the embedded address.
        val embedded = lower.substringAfterLast(':', "")
        if (embedded.contains('.')) {
            val octets = parseIpv4(embedded) ?: return null
            return classifyIpv4(octets)
        }
        val first = lower.substringBefore(':').toIntOrNull(16) ?: return null
        return when {
            first in 0xfe80..0xfebf -> HostClass.PRIVATE // link-local
            first in 0xfc00..0xfdff -> HostClass.PRIVATE // unique-local
            first in 0xff00..0xffff -> HostClass.PRIVATE // multicast/reserved-ish
            else -> HostClass.PUBLIC
        }
    }

    /**
     * OAuth calls never follow redirects (a 307 would resend codes/verifiers/
     * refresh tokens to the redirect target) and never hang on the shared
     * client's 5-minute read timeout.
     */
    private fun oauthClient(client: OkHttpClient, callTimeoutSeconds: Long): OkHttpClient =
        client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(minOf(10L, callTimeoutSeconds), TimeUnit.SECONDS)
            .readTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
            .callTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
            .build()

    private fun readBodyCapped(resp: okhttp3.Response, maxBytes: Int): String {
        val body = resp.body ?: return ""
        val bytes = body.byteStream().use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (out.size() + count > maxBytes) {
                    throw McpOAuthException("OAuth response exceeded the size limit.")
                }
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        }
        return String(bytes, body.contentType()?.charset() ?: Charsets.UTF_8)
    }

    /** Lenient JSON check: absent content type passes, a declared non-JSON one fails. */
    private fun requireJsonContentType(resp: okhttp3.Response) {
        val type = resp.body?.contentType() ?: return
        val ok = type.type == "application" &&
            (type.subtype == "json" || type.subtype.endsWith("+json"))
        if (!ok) throw McpOAuthException("OAuth endpoint returned a non-JSON response.")
    }

    // --- discovery -------------------------------------------------------------

    /**
     * Follows the discovery chain from a 401 challenge: protected resource
     * metadata → authorization server → authorization server metadata.
     * [challengeMetadataUrl] is the `resource_metadata` URL from the
     * WWW-Authenticate header; [serverUrl] seeds the fallback probe when the
     * header omitted it. Returns null when the server offers no OAuth.
     */
    suspend fun discover(
        client: OkHttpClient,
        challengeMetadataUrl: String?,
        serverUrl: String,
    ): McpOAuthContext? = withContext(Dispatchers.IO) {
        val server = parseHttpUrl(serverUrl) ?: return@withContext null
        val candidates = buildList {
            // The challenge URL is server-controlled: only fetch it if it
            // passes the same gate as every other OAuth endpoint.
            challengeMetadataUrl?.takeIf { validateOAuthUrl(it, serverUrl) }
                ?.let { add(it) }
            val base = server.origin
            add("$base/.well-known/oauth-protected-resource${server.path}")
            add("$base/.well-known/oauth-protected-resource")
        }.distinct()
        val prm = candidates.firstNotNullOfOrNull { url ->
            fetchJson(client, url, serverUrl)
                ?.takeIf { it.containsKey("authorization_servers") }
        } ?: return@withContext null
        // RFC 9728 §3.3: the resource must be this server, not an audience
        // the metadata invented.
        val resource = prm.string("resource") ?: serverUrl
        if (!validateOAuthUrl(resource, serverUrl) ||
            serverOrigin(resource) != server.origin
        ) return@withContext null
        val servers = (prm["authorization_servers"] as? kotlinx.serialization.json.JsonArray)
            ?: return@withContext null
        val scopes = (prm["scopes_supported"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
            ?.joinToString(" ")?.ifBlank { null }
        // Try each advertised issuer in order; one bad/compromised entry
        // must not poison discovery, and none is trusted until its AS
        // metadata names the same issuer (RFC 8414 §3.3).
        for (entry in servers) {
            val issuer = runCatching { entry.jsonPrimitive.contentOrNull }
                .getOrNull()?.ifBlank { null } ?: continue
            if (!validateOAuthUrl(issuer, serverUrl)) continue
            val parsedIssuer = parseHttpUrl(issuer) ?: continue
            // RFC 8414 §3.1: for a path issuer the well-known segment goes
            // between host and path; try that before the root document so a
            // multi-tenant AS cannot substitute another tenant's metadata.
            val issuerPath = parsedIssuer.path.trimEnd('/')
            val metadataUrls = buildList {
                if (issuerPath.isNotEmpty()) {
                    add("${parsedIssuer.origin}/.well-known/oauth-authorization-server$issuerPath")
                }
                add("${parsedIssuer.origin}/.well-known/oauth-authorization-server")
            }.distinct()
            val asMeta = metadataUrls.firstNotNullOfOrNull { url ->
                fetchJson(client, url, serverUrl)
                    ?.takeIf { issuersEqual(it.string("issuer"), issuer) }
            } ?: continue
            val authEndpoint = asMeta.string("authorization_endpoint") ?: continue
            val tokenEndpoint = asMeta.string("token_endpoint") ?: continue
            if (!validateOAuthUrl(authEndpoint, serverUrl) ||
                !validateOAuthUrl(tokenEndpoint, serverUrl)
            ) continue
            // Optional endpoint: an invalid one is dropped, never POSTed to.
            val registrationEndpoint = asMeta.string("registration_endpoint")
                ?.takeIf { validateOAuthUrl(it, serverUrl) }
            val methods = (asMeta["code_challenge_methods_supported"]
                as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
            if (methods != null && "S256" !in methods) continue
            val responseTypes = (asMeta["response_types_supported"]
                as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
            if (responseTypes != null && "code" !in responseTypes) continue
            val grantTypes = (asMeta["grant_types_supported"]
                as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
            if (grantTypes != null && "authorization_code" !in grantTypes) continue
            val ctx = McpOAuthContext(
                resource = resource,
                authorizationEndpoint = authEndpoint,
                tokenEndpoint = tokenEndpoint,
                registrationEndpoint = registrationEndpoint,
                scopes = scopes,
                resourceMetadataUrl = challengeMetadataUrl
                    ?.takeIf { validateOAuthUrl(it, serverUrl) },
                issuer = issuer,
                serverOrigin = server.origin,
                authorizationResponseIssSupported =
                    (asMeta["authorization_response_iss_parameter_supported"]
                        as? JsonPrimitive)?.contentOrNull == "true",
            )
            if (validateContext(ctx, serverUrl)) return@withContext ctx
        }
        null
    }

    /**
     * RFC 7591 registration payload, serialized structurally: scopes come
     * from the server's discovery document, so interpolating them into a
     * JSON string would let a crafted scope inject arbitrary fields.
     */
    internal fun registrationBody(scopes: String?): String = buildJsonObject {
        put("client_name", "AndroidHarness")
        put("redirect_uris", buildJsonArray { add(REDIRECT_URI) })
        put("grant_types", buildJsonArray { add("authorization_code"); add("refresh_token") })
        put("response_types", buildJsonArray { add("code") })
        put("token_endpoint_auth_method", "none")
        scopes?.let { put("scope", it) }
    }.toString()

    /** Dynamic Client Registration (RFC 7591); fills clientId in place. */
    suspend fun registerClient(client: OkHttpClient, ctx: McpOAuthContext): McpOAuthContext =
        withContext(Dispatchers.IO) {
            val endpoint = ctx.registrationEndpoint ?: return@withContext ctx
            if (!validateContext(ctx, ctx.resource)) {
                throw McpOAuthException(
                    "The provider's OAuth endpoints failed validation; registration was not sent.",
                )
            }
            val body = registrationBody(ctx.scopes)
            val request = Request.Builder()
                .url(endpoint)
                .post(body.toRequestBody("application/json".toMediaTypeOrNull()))
                .build()
            try {
                oauthClient(client, 15).newCall(request).execute().use { resp ->
                    if (resp.code in 300..399) {
                        throw McpOAuthException(
                            "The provider redirected app registration (HTTP ${resp.code}); " +
                                "redirects are not followed for OAuth endpoints.",
                        )
                    }
                    if (!resp.isSuccessful) {
                        val text = com.androidharness.app.tools.SecretRedactor.redact(
                            readBodyCapped(resp, 64 * 1024).take(200)
                                .filter { !it.isISOControl() },
                        )
                        throw McpOAuthException(
                            "The provider refused app registration (HTTP ${resp.code}). " +
                                text.ifBlank { "Try again, or ask the provider for a client id." },
                        )
                    }
                    requireJsonContentType(resp)
                    val registered = json.parseToJsonElement(
                        readBodyCapped(resp, 64 * 1024),
                    ).jsonObject
                    // The AS must echo exactly our redirect URI; anything
                    // else means the registration is not the one we asked for.
                    (registered["redirect_uris"]
                        as? kotlinx.serialization.json.JsonArray)?.let { uris ->
                        val echoed = uris.mapNotNull {
                            runCatching { it.jsonPrimitive.contentOrNull }.getOrNull()
                        }
                        if (echoed != listOf(REDIRECT_URI)) {
                            throw McpOAuthException(
                                "The provider registered a different redirect URI; " +
                                    "authentication was not started.",
                            )
                        }
                    }
                    val authMethod = registered.string("token_endpoint_auth_method")
                    if (authMethod != null && authMethod != "none") {
                        throw McpOAuthException(
                            "The provider requires confidential-client authentication, " +
                                "which this app does not use for MCP sign-in.",
                        )
                    }
                    val clientId = registered.string("client_id")
                        ?: throw McpOAuthException(
                            "The provider returned no client id during registration.",
                        )
                    // We register as a public client (auth method "none"), so
                    // a client_secret the AS invents is never stored or sent.
                    ctx.copy(clientId = clientId, clientSecret = null)
                }
            } catch (e: McpOAuthException) {
                throw e
            } catch (e: Exception) {
                throw McpOAuthException(
                    "Could not register this app with the provider: ${e.message ?: "connection failed"}",
                )
            }
        }

    // --- browser round-trip ------------------------------------------------------

    fun createVerifier(): String {
        val bytes = ByteArray(48)
        SecureRandom().nextBytes(bytes)
        return base64UrlNoPadding(bytes)
    }

    /** S256 code challenge for a PKCE verifier. */
    fun codeChallenge(verifier: String): String =
        base64UrlNoPadding(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))

    fun createState(): String = createVerifier()

    /** A validated browser redirect: exactly one of [code]/[error] is set. */
    data class Redirect(
        val code: String?,
        val state: String,
        val error: String?,
        /** RFC 9207 issuer identifier, when the AS sends one. */
        val iss: String? = null,
    )

    /**
     * Strictly parses the redirect URI. The custom scheme is claimable by
     * any app, so accept only the exact registered shape
     * (androidharness2://mcp/oauth, no userinfo/port/fragment) carrying a
     * single state plus a single code or error and nothing else; anything
     * unexpected is rejected before state comparison or token exchange.
     * State itself is verified against the pending flow by the caller.
     */
    fun parseRedirect(uri: String): Redirect? {
        val parsed = runCatching { java.net.URI(uri) }.getOrNull() ?: return null
        if (parsed.scheme != "androidharness2" || parsed.host != "mcp" ||
            parsed.path != "/oauth" || parsed.userInfo != null ||
            parsed.port != -1 || parsed.fragment != null
        ) return null
        val params = linkedMapOf<String, String>()
        val query = parsed.rawQuery ?: return null
        for (pair in query.split('&')) {
            if (pair.isEmpty()) return null
            val eq = pair.indexOf('=')
            if (eq <= 0) return null
            val key = runCatching {
                java.net.URLDecoder.decode(pair.substring(0, eq), "UTF-8")
            }.getOrNull() ?: return null
            val value = runCatching {
                java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            }.getOrNull() ?: return null
            if (key !in setOf("code", "state", "error", "iss") || params.put(key, value) != null) {
                return null
            }
        }
        val state = params["state"]?.takeIf { it.isNotBlank() } ?: return null
        val code = params["code"]?.takeIf { it.isNotBlank() }
        val error = params["error"]?.takeIf { it.isNotBlank() }
        if ((code == null) == (error == null)) return null
        val iss = params["iss"]?.takeIf { it.isNotBlank() }
        if (params.containsKey("iss") && iss == null) return null
        return Redirect(code, state, error, iss)
    }

    fun authorizationUrl(ctx: McpOAuthContext, state: String, codeChallenge: String): String {
        if (!validateContext(ctx, ctx.resource) || ctx.clientId.isNullOrBlank()) {
            throw McpOAuthException(
                "The provider's authorization endpoint failed validation; " +
                    "sign-in was not opened.",
            )
        }
        val params = linkedMapOf(
            "response_type" to "code",
            "client_id" to ctx.clientId.orEmpty(),
            "redirect_uri" to REDIRECT_URI,
            "state" to state,
            "code_challenge" to codeChallenge,
            "code_challenge_method" to "S256",
            // RFC 8707 resource indicators: MUST be sent, even when ignored.
            "resource" to ctx.resource,
        )
        ctx.scopes?.let { params["scope"] = it }
        val query = params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val sep = if (ctx.authorizationEndpoint.contains('?')) '&' else '?'
        return ctx.authorizationEndpoint + sep + query
    }

    // --- token endpoints -----------------------------------------------------------

    suspend fun exchangeCode(
        client: OkHttpClient,
        ctx: McpOAuthContext,
        code: String,
        verifier: String,
    ): McpOAuthTokens = tokenRequest(
        client, ctx,
        FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", REDIRECT_URI)
            .add("client_id", ctx.clientId.orEmpty())
            .add("code_verifier", verifier)
            .add("resource", ctx.resource)
            .build(),
    )

    suspend fun refreshTokens(
        client: OkHttpClient,
        ctx: McpOAuthContext,
        refreshToken: String,
    ): McpOAuthTokens = tokenRequest(
        client, ctx,
        FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .add("client_id", ctx.clientId.orEmpty())
            .add("resource", ctx.resource)
            .build(),
    )

    private suspend fun tokenRequest(
        client: OkHttpClient,
        ctx: McpOAuthContext,
        form: FormBody,
    ): McpOAuthTokens = withContext(Dispatchers.IO) {
        if (!validateContext(ctx, ctx.resource) || ctx.clientId.isNullOrBlank()) {
            throw McpOAuthException(
                "The provider's token endpoint failed validation; no credentials were sent.",
            )
        }
        val request = Request.Builder().url(ctx.tokenEndpoint).post(form).build()
        try {
            oauthClient(client, 30).newCall(request).execute().use { resp ->
                if (resp.code in 300..399) {
                    throw McpOAuthException(
                        "The token endpoint redirected the request (HTTP ${resp.code}); " +
                            "redirects are not followed with credentials. " +
                            "Try authenticating again.",
                    )
                }
                val body = readBodyCapped(resp, 64 * 1024)
                if (!resp.isSuccessful) {
                    val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                    val detail = (obj?.string("error_description") ?: obj?.string("error"))
                        ?.filter { !it.isISOControl() }?.take(200)
                        ?.let { com.androidharness.app.tools.SecretRedactor.redact(it) }
                    throw McpOAuthException(
                        "Token exchange failed (HTTP ${resp.code})" +
                            (detail?.let { ": $it" } ?: "") + ". Try authenticating again.",
                    )
                }
                requireJsonContentType(resp)
                val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                    ?: throw McpOAuthException("Token endpoint returned an unreadable response.")
                val tokenType = obj.string("token_type")
                if (tokenType != null && !tokenType.equals("Bearer", ignoreCase = true)) {
                    throw McpOAuthException(
                        "Token endpoint returned an unsupported token type.",
                    )
                }
                val access = obj.string("access_token")
                    ?: throw McpOAuthException("Token endpoint returned no access token.")
                val refresh = obj.string("refresh_token")
                if (access.length > 16_384 || (refresh?.length ?: 0) > 16_384 ||
                    access.any { it.isISOControl() } ||
                    refresh?.any { it.isISOControl() } == true
                ) {
                    throw McpOAuthException("Token endpoint returned an invalid token.")
                }
                McpOAuthTokens(
                    accessToken = access,
                    refreshToken = refresh,
                    // Clamp instead of overflowing on absurd expires_in.
                    expiresAtMs = obj["expires_in"]?.jsonPrimitive?.longOrNull
                        ?.takeIf { it > 0 }
                        ?.let { System.currentTimeMillis() + it.coerceAtMost(30L * 24 * 3600) * 1000 },
                )
            }
        } catch (e: McpOAuthException) {
            throw e
        } catch (e: Exception) {
            throw McpOAuthException(
                "Could not reach the token endpoint: ${e.message ?: "connection failed"}",
            )
        }
    }

    // --- helpers ---------------------------------------------------------------------

    private fun base64UrlNoPadding(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun fetchJson(
        client: OkHttpClient,
        url: String,
        serverUrl: String,
    ): JsonObject? {
        if (!validateOAuthUrl(url, serverUrl)) return null
        return runCatching {
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get()
                .build()
            oauthClient(client, 15).newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                requireJsonContentType(resp)
                json.parseToJsonElement(readBodyCapped(resp, 256 * 1024)).jsonObject
            }
        }.getOrNull()
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.ifBlank { null }
}

/** OAuth steps failed after discovery, surfaced verbatim to the user. */
class McpOAuthException(message: String) : Exception(message)
