package com.androidharness.app.tools

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.androidharness.app.workspace.FileFs
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real-PackageManager smoke for intent_handlers, in the nightly
 * emulator set (.github/workflows/device-smoke.yml). Unit tests fake
 * the query lambda, so only a device run proves the manifest
 * <queries> signatures actually make other packages' handlers
 * visible on Android 11+ — the exact uncertainty left when the tool
 * replaced dumpsys scraping (exit 141 on device).
 *
 * Assertions stick to handlers every google_apis image ships
 * (DocumentsUI for GET_CONTENT) and to this app's own SEND alias, so
 * the test needs no network, model, Shizuku, or credentials and does
 * not depend on optional preinstalled apps like a browser or player.
 */
@RunWith(AndroidJUnit4::class)
class IntentHandlersDeviceTest {
    private val context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun query(args: Map<String, String>) = runBlocking {
        IntentHandlersTool(context).execute(
            buildJsonObject { args.forEach { (key, value) -> put(key, value) } },
            ToolContext(FileFs(context.cacheDir)),
        )
    }

    @Test
    fun getContentHandlersAreVisibleThroughQueries() {
        // DocumentsUI ships on every emulator image and is only
        // visible to this app through the <queries> GET_CONTENT
        // signature; "No visible installed app" here means package
        // visibility broke, not that the image lacks a picker.
        val result = query(mapOf("action" to "GET_CONTENT", "mime_type" to "*/*"))
        assertTrue(result.output, result.ok)
        assertTrue(result.output, result.output.contains("handler(s) for GET_CONTENT"))
        assertTrue(result.output, !result.output.startsWith("No visible"))
    }

    @Test
    fun ownShareAliasIsFoundByPackageFilter() {
        // The ShareToChat alias declares SEND + */*; a text/plain
        // query narrowed to this package must list it, proving the
        // MIME-variant queries and the package filter on a real
        // PackageManager.
        val result = query(
            mapOf(
                "action" to "SEND",
                "mime_type" to "text/plain",
                "package_name" to context.packageName,
            ),
        )
        assertTrue(result.output, result.ok)
        assertTrue(result.output, result.output.contains("ShareToChat"))
    }

    @Test
    fun mkvQueryAnswersWithoutShellScraping() {
        // The device case that motivated the tool. A bare emulator
        // may have no Matroska player, so either answer is correct;
        // what must hold is a clean ok result naming the resolved
        // MIME type instead of a dumpsys dump or an error.
        val result = query(mapOf("action" to "VIEW", "extension" to "mkv"))
        assertTrue(result.output, result.ok)
        assertTrue(result.output, result.output.contains("video/x-matroska"))
        assertTrue(result.output, !result.output.contains("exit code"))
    }
}
