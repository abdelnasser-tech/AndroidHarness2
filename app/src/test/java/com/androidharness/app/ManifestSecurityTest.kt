package com.androidharness.app

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * Static manifest/network-config pins from the security review: cleartext
 * only to loopback/.local, legacy-storage flag kept for Android 10, and
 * every exported component either permission-gated or a documented
 * exception (launcher/share target, declining
 * recognition stub).
 */
class ManifestSecurityTest {
    private fun parse(path: String): Element =
        // Namespace-aware: getAttributeNS returns "" otherwise, which made
        // every android:* attribute read as missing.
        DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File(path)).documentElement

    private fun Element.children(tag: String): List<Element> {
        val nodes = getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.android(name: String): String =
        getAttributeNS("http://schemas.android.com/apk/res/android", name)

    @Test
    fun cleartextIsLoopbackAndLocalOnly() {
        val app = parse("src/main/AndroidManifest.xml").children("application").single()
        assertEquals("false", app.android("usesCleartextTraffic"))
        assertEquals("true", app.android("requestLegacyExternalStorage"))

        val nsc = parse("src/main/res/xml/network_security_config.xml")
        val base = nsc.children("base-config").single()
        assertEquals("false", base.getAttribute("cleartextTrafficPermitted"))
        val cleartextDomains = nsc.children("domain-config")
            .filter { it.getAttribute("cleartextTrafficPermitted") == "true" }
            .flatMap { it.children("domain") }
            .map { it.textContent.trim() }
            .toSet()
        assertTrue(
            "cleartext domains: $cleartextDomains",
            cleartextDomains == setOf(
                "localhost", "ip6-localhost", "127.0.0.1", "::1", "10.0.2.2", "local",
            ),
        )
    }

    @Test
    fun exportedComponentsAreGatedOrDocumentedExceptions() {
        val documented = setOf(
            ".MainActivity", ".ShareToChat",
        )
        val manifest = parse("src/main/AndroidManifest.xml")
        val exported = listOf("activity", "activity-alias", "service", "receiver", "provider")
            .flatMap { manifest.children(it) }
            .filter { it.android("exported") == "true" }
        val ungated = exported
            .filter { it.android("permission").isEmpty() }
            .map { it.android("name") }
            .toSet()
        assertTrue("ungated exported: $ungated", ungated == documented)
        val recognition = exported.single { it.android("name") == ".assistant.HarnessRecognitionService" }
        assertEquals(
            "android.permission.BIND_SPEECH_RECOGNITION_SERVICE",
            recognition.android("permission"),
        )
        val shizuku = exported.single { it.android("name") == "rikka.shizuku.ShizukuProvider" }
        assertEquals(
            "android.permission.INTERACT_ACROSS_USERS_FULL",
            shizuku.android("permission"),
        )
    }
}
