package com.androidharness.app.browser

import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.net.URI

/**
 * Network policy for workspace HTML preview.
 *
 * Workspace pages are untrusted repo content rendered with JavaScript on the
 * synthetic origin https://harness.workspace (see [WorkspacePathHandler]).
 * Before this policy, page JS could fetch/XHR/WebSocket/beacon/img-src to
 * any network host: an exfiltration channel for anything the page could
 * read (its own workspace assets are same-origin readable) plus a tracking
 * beacon on mere preview. A workspace-origin page may now load only
 * workspace-origin assets and inline data:/blob:/about: resources; every
 * other scheme/host is denied in shouldInterceptRequest, page-initiated
 * navigation away is denied in shouldOverrideUrlLoading, blockNetworkLoads
 * is set while a workspace page is shown (covers WebSocket, which
 * interception never sees), and workspace responses carry a CSP that
 * confines connect/img/script/style/font/media/frame/form targets to
 * 'self'/data:/blob: as a second layer.
 *
 * Explicitly opened remote or localhost dev-server pages are NOT workspace
 * pages: the user/agent asked for that site, so its network loads keep
 * working exactly as before. Programmatic loadUrl (agent navigate, preview
 * hub target) never passes through shouldOverrideUrlLoading, so explicit
 * navigation to a remote site from a workspace page still works when the
 * user/agent requests it — only the page itself cannot take you there.
 *
 * Named trade: workspace pages that legitimately pull CDN scripts/fonts/
 * images or call a local dev API from the preview will render without
 * those resources. Serve assets from the workspace, or open the dev-server
 * URL explicitly, which keeps full network access.
 */
object WorkspacePreviewPolicy {

    /** CSP served with every workspace response; 'self' is the workspace origin. */
    const val CONTENT_SECURITY_POLICY: String =
        "default-src 'self' data: blob:; " +
            "script-src 'self' 'unsafe-inline' 'unsafe-eval' data: blob:; " +
            "style-src 'self' 'unsafe-inline' data:; " +
            "img-src 'self' data: blob:; " +
            "media-src 'self' data: blob:; " +
            "font-src 'self' data:; " +
            "connect-src 'self' data: blob:; " +
            "frame-src 'self' data: blob:; " +
            "worker-src 'self' data: blob:; " +
            "form-action 'self'; base-uri 'self'; object-src 'none'"

    /** True only for the exact synthetic workspace origin (https, host, no userinfo, default port). */
    fun isWorkspaceOrigin(url: String?): Boolean {
        val uri = parse(url) ?: return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            uri.host.equals(WorkspacePathHandler.HOST, ignoreCase = true) &&
            uri.userInfo == null &&
            (uri.port == -1 || uri.port == 443)
    }

    /**
     * Whether a resource request from [pageUrl] must be denied. Only
     * workspace-origin pages are confined; any other page (remote site,
     * localhost dev server, about:blank) keeps default loading.
     */
    fun shouldBlockRequest(pageUrl: String?, requestUrl: String?): Boolean {
        if (!isWorkspaceOrigin(pageUrl)) return false
        return !isAllowedFromWorkspace(requestUrl)
    }

    /**
     * Whether a page-initiated navigation from [pageUrl] to [targetUrl]
     * must be denied. Same confinement as requests: a workspace page
     * cannot navigate (link, form GET, location assignment) off-origin,
     * which would otherwise exfiltrate in the target URL. Programmatic
     * loadUrl does not consult this, so explicit user/agent navigation
     * to a remote site remains available.
     */
    fun shouldBlockNavigation(pageUrl: String?, targetUrl: String?): Boolean =
        shouldBlockRequest(pageUrl, targetUrl)

    /** Resources a workspace page may load: workspace assets and inline schemes only. */
    fun isAllowedFromWorkspace(url: String?): Boolean {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return false
        if (raw == "about:blank" || raw == "about:srcdoc") return true
        val uri = parse(raw) ?: return false
        return when (uri.scheme?.lowercase()) {
            "data", "blob" -> true
            "https" -> isWorkspaceOrigin(raw)
            else -> false
        }
    }

    /** Empty 403 handed to denied requests so the page sees a clean failure, not a hang. */
    fun blockedResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "utf-8",
        403,
        "Blocked",
        mapOf("Cache-Control" to "no-store"),
        ByteArrayInputStream(ByteArray(0)),
    )

    private fun parse(url: String?): URI? {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return runCatching { URI(raw) }.getOrNull()
    }
}
