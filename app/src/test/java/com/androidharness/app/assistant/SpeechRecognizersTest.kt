package com.androidharness.app.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * GrapheneOS and bare AOSP builds ship no speech recognizer, so the only service that answers
 * the intent is this app's own placeholder. Picking it would look like the microphone works
 * while every request fails, so these cases must resolve to the real service or to nothing.
 */
class SpeechRecognizersTest {
    private val own = SpeechRecognizers.Service(
        "com.androidharness.app",
        "com.androidharness.app.assistant.HarnessRecognitionService",
    )
    private val google = SpeechRecognizers.Service(
        "com.google.android.googlequicksearchbox",
        "com.google.android.voicesearch.serviceapi.GoogleRecognitionService",
        systemApp = true,
        signerDigests = setOf("aa".repeat(32)),
    )
    private val other = SpeechRecognizers.Service(
        "com.example.stt", "com.example.stt.RecognizerService",
        signerDigests = setOf("bb".repeat(32)),
    )

    @Test
    fun `the placeholder alone is not a recognizer`() {
        assertNull(SpeechRecognizers.choose(listOf(own), null, own.packageName))
    }

    @Test
    fun `an installed recognizer is used`() {
        assertEquals(other, SpeechRecognizers.choose(listOf(other), null, own.packageName))
    }

    @Test
    fun `the saved choice wins over the others`() {
        assertEquals(other, SpeechRecognizers.choose(listOf(google, other), other, own.packageName))
    }

    @Test
    fun `a saved choice that is the placeholder is skipped`() {
        assertEquals(google, SpeechRecognizers.choose(listOf(own, google), own, own.packageName))
    }

    @Test
    fun `google is preferred when nothing is saved`() {
        assertEquals(google, SpeechRecognizers.choose(listOf(other, google), null, own.packageName))
    }

    @Test
    @Test
    fun `a saved system choice matches by component despite carrying no facts`() {
        // The saved setting unflattens to package+class only; equality against the installed
        // system service (systemApp, signer digests) never matched, so a saved OEM recognizer
        // used to lose to Google's preference.
        val oem = SpeechRecognizers.Service(
            "com.samsung.android.bixby.agent", "com.samsung.android.bixby.agent.RecognizerService",
            systemApp = true, signerDigests = setOf("dd".repeat(32)),
        )
        val saved = SpeechRecognizers.Service(oem.packageName, oem.className)
        assertEquals(oem, SpeechRecognizers.choose(listOf(google, oem), saved, own.packageName))
    }

    @Test
    fun `a saved choice that is gone falls back to an installed one`() {
        val gone = SpeechRecognizers.Service("com.example.gone", "com.example.gone.Service")
        assertEquals(other, SpeechRecognizers.choose(listOf(other), gone, own.packageName))
    }

    @Test
    fun `a non-system com google prefix spoof does not win over a system recognizer`() {
        val spoof = SpeechRecognizers.Service("com.google.evil", "com.google.evil.RecognizerService")
        val system = SpeechRecognizers.Service(
            "com.example.stt", "com.example.stt.RecognizerService",
            systemApp = true, signerDigests = setOf("cc".repeat(32)),
        )
        assertEquals(system, SpeechRecognizers.choose(listOf(spoof, system), null, own.packageName))
    }

    @Test
    fun `a lone non-system brand spoof is not trusted with audio`() {
        val spoof = SpeechRecognizers.Service(
            "com.google.evil", "com.google.evil.RecognizerService",
            signerDigests = setOf("ee".repeat(32)),
        )
        assertNull(SpeechRecognizers.choose(listOf(spoof), null, own.packageName))
    }

    @Test
    fun `a verified third-party recognizer beats a brand spoof`() {
        val spoof = SpeechRecognizers.Service(
            "com.samsung.evil", "com.samsung.evil.RecognizerService",
            signerDigests = setOf("ee".repeat(32)),
        )
        assertEquals(other, SpeechRecognizers.choose(listOf(spoof, other), null, own.packageName))
    }

    @Test
    fun `a recognizer with no readable certificate is not auto-picked`() {
        val unverified = SpeechRecognizers.Service("com.example.stt", "com.example.stt.RecognizerService")
        assertNull(SpeechRecognizers.choose(listOf(unverified), null, own.packageName))
    }

    @Test
    fun `a verified third-party recognizer beats a system one with unreadable certificate`() {
        val systemNoCert = SpeechRecognizers.Service(
            "com.example.oem", "com.example.oem.RecognizerService", systemApp = true,
        )
        assertEquals(other, SpeechRecognizers.choose(listOf(systemNoCert, other), null, own.packageName))
    }

    @Test
    fun `a lone system recognizer with unreadable certificate still works`() {
        // Partition provenance alone: an ordinary install cannot land there, and refusing
        // would break voice on a transient PackageManager failure.
        val systemNoCert = SpeechRecognizers.Service(
            "com.example.oem", "com.example.oem.RecognizerService", systemApp = true,
        )
        assertEquals(systemNoCert, SpeechRecognizers.choose(listOf(systemNoCert), null, own.packageName))
    }

    @Test
    fun `an explicitly saved third-party choice wins even without a readable certificate`() {
        val saved = SpeechRecognizers.Service("com.example.stt", "com.example.stt.RecognizerService")
        assertEquals(saved, SpeechRecognizers.choose(listOf(google, saved), saved, own.packageName))
    }
}
