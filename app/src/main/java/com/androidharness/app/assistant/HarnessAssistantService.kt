package com.androidharness.app.assistant

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import java.security.MessageDigest

/** Bound by Android while AndroidHarness is the chosen digital assistant app. */
class HarnessAssistantService : VoiceInteractionService()

/** Hands Android one floating panel per assistant call. */
class HarnessAssistantSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = HarnessAssistantSession(this)
}

/**
 * Picks the phone's real speech recognizer. Choosing AndroidHarness as the assistant can make
 * Android route recognition to [HarnessRecognitionService], which only declines, so the app's
 * own voice input asks another installed recognizer instead (Google's first).
 *
 * A phone with no recognizer at all (GrapheneOS and other AOSP builds ship none) resolves to
 * null instead of falling back to the placeholder, so callers can say what is missing rather
 * than bind to a service that answers every request with an error.
 */
internal object SpeechRecognizers {
    /**
     * A recognition service as the manifest declares it, kept free of Android types for tests.
     * [signerDigests] are SHA-256 hex digests of the package's signing certificates (empty when
     * they could not be read); [systemApp] means the package lives on a system partition
     * (FLAG_SYSTEM or FLAG_UPDATED_SYSTEM_APP), which an ordinary install cannot claim.
     */
    data class Service(
        val packageName: String,
        val className: String,
        val systemApp: Boolean = false,
        val signerDigests: Set<String> = emptySet(),
    )

    /** The service to bind to, or null when this phone has no recognizer besides our placeholder. */
    fun resolve(context: Context): ComponentName? {
        val installed = runCatching {
            context.packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
                .mapNotNull { it.serviceInfo }
                .map {
                    val flags = it.applicationInfo.flags
                    Service(
                        it.packageName,
                        it.name,
                        flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0,
                        signerDigests(context.packageManager, it.packageName),
                    )
                }
        }.getOrDefault(emptyList())
        val configured = runCatching {
            android.provider.Settings.Secure.getString(context.contentResolver, "voice_recognition_service")
        }.getOrNull()?.let(ComponentName::unflattenFromString)
        return choose(installed, configured?.let { Service(it.packageName, it.className) }, context.packageName)
            ?.let { ComponentName(it.packageName, it.className) }
    }

    /**
     * SHA-256 digests of a package's signing certificates, empty when unreadable. API 28+
     * reads SigningInfo (rotation history for a single signer, every current signer for
     * multi-signer packages, per the SigningInfo reference); API 26-27 falls back to the
     * deprecated GET_SIGNATURES list.
     */
    @Suppress("DEPRECATION")
    private fun signerDigests(pm: PackageManager, packageName: String): Set<String> = runCatching {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
                ?: return emptySet()
            if (info.hasMultipleSigners()) info.apkContentsSigners else info.signingCertificateHistory
        } else {
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures
        }
        signatures.orEmpty().map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }.getOrDefault(emptySet())

    /** True when the phone has a recognizer of its own, so voice input can work at all. */
    fun isAvailable(context: Context): Boolean = resolve(context) != null

    /** A recognizer bound to the phone's own service, or null when there is none. */
    fun create(context: Context): SpeechRecognizer? =
        resolve(context)?.let { SpeechRecognizer.createSpeechRecognizer(context, it) }

    /**
     * Package prefixes a recognizer may only claim with system-partition provenance. Any
     * ordinary install can declare e.g. com.google.evil and a RecognitionService; without a
     * system partition (or the user's explicit saved choice) that claim is a spoof shape and
     * is never auto-trusted with microphone audio, however readable its certificate is.
     */
    private val BRAND_PREFIXES = listOf("com.google.", "com.android.", "com.samsung.", "com.sec.")

    private fun Service.claimsBrand() = BRAND_PREFIXES.any { packageName.startsWith(it) }

    /**
     * The phone's saved choice when it is installed and is not our placeholder — that setting
     * is an explicit user/system decision, so it wins even for a third-party recognizer.
     * Otherwise, in trust order: a system recognizer with a readable signing certificate
     * (Google's first, then any OEM's), a third-party recognizer with a readable certificate
     * that does not claim a brand prefix, then a system recognizer whose certificate could
     * not be read (partition provenance alone; an ordinary install cannot get there, and
     * refusing it would break voice on a transient PackageManager failure). A non-system
     * brand claim or a recognizer with no readable certificate is never auto-picked: when
     * only those exist the result is null and callers say voice is unavailable, rather than
     * silently handing audio to an unverified service. Trade: a legitimate non-system
     * brand recognizer (or a third-party one whose certificate read fails) must be set as
     * the phone's saved recognition service to be used.
     */
    fun choose(installed: List<Service>, configured: Service?, ownPackage: String): Service? {
        val usable = installed.filter { it.packageName != ownPackage }
        if (usable.isEmpty()) return null
        // Match the saved choice by component only: it carries no systemApp/signer facts, so
        // data-class equality against an installed system recognizer never matched.
        return usable.firstOrNull {
            configured != null && it.packageName == configured.packageName && it.className == configured.className
        }
            ?: usable.firstOrNull {
                it.systemApp && it.signerDigests.isNotEmpty() && it.packageName.startsWith("com.google.")
            }
            ?: usable.firstOrNull { it.systemApp && it.signerDigests.isNotEmpty() }
            ?: usable.firstOrNull { !it.systemApp && it.signerDigests.isNotEmpty() && !it.claimsBrand() }
            ?: usable.firstOrNull { it.systemApp }
    }
}

/**
 * Android only accepts an assistant that also names a speech recognizer. The panel is
 * text first, so this one turns every request down instead of pretending to listen.
 */
class HarnessRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        runCatching { listener?.error(SpeechRecognizer.ERROR_CLIENT) }
    }
    override fun onCancel(listener: Callback?) = Unit
    override fun onStopListening(listener: Callback?) = Unit
}
