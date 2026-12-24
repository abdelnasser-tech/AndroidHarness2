package com.androidharness.app.ui.common

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent

/**
 * Opens the OAuth authorize URL in a Custom Tab so the user stays inside the
 * app's visual context instead of handing the URL (client_id, PKCE challenge,
 * state) to whatever app claims the default browser role. Browsers without
 * Custom Tabs support just receive the ACTION_VIEW fallback, and when no
 * browser resolves at all the caller's runCatching shows the error inline.
 */
fun openOAuthBrowser(context: Context, url: Uri) {
    // Defense in depth: the authorization endpoint is server-controlled.
    // Only https (or http to loopback for local dev servers) may be opened;
    // intent://, file://, and other apps' deep links are refused here even
    // if a caller forgets to validate.
    val scheme = url.scheme?.lowercase()
    val host = url.host?.lowercase()
    val loopback = host == "localhost" || host?.endsWith(".localhost") == true ||
        host?.startsWith("127.") == true || host == "::1"
    require(scheme == "https" || (scheme == "http" && loopback)) {
        "Refusing to open a non-https OAuth authorization URL."
    }
    require(url.userInfo == null && url.fragment == null) {
        "Refusing to open an OAuth authorization URL with userinfo or a fragment."
    }
    try {
        CustomTabsIntent.Builder().build().launchUrl(context, url)
    } catch (_: ActivityNotFoundException) {
        context.startActivity(Intent(Intent.ACTION_VIEW, url))
    }
}
