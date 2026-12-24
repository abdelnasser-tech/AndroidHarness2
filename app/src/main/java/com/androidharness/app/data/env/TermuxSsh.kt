package com.androidharness.app.data.env

import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.UserInfo
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

@Serializable
data class TermuxSshConfig(
    val enabled: Boolean = false,
    val username: String = "",
    val port: Int = 8022,
    val password: String = "",
    val fingerprint: String = "",
) {
    fun validate() {
        require(username.matches(Regex("[a-zA-Z0-9_][a-zA-Z0-9_-]*"))) { "Enter the username shown by whoami in Termux" }
        require(port in 1..65535) { "Port must be between 1 and 65535" }
        require(password.isNotEmpty()) { "Enter the password set with passwd in Termux" }
        require(fingerprint.matches(Regex("SHA256:[A-Za-z0-9+/]{43}"))) { "Enter the SHA256 host fingerprint from Termux" }
    }
}

internal fun termuxSharedPath(path: String): String {
    // The same physical files must be visible to both apps. Never map an app
    // private workspace onto a different repo in Termux's home directory.
    val normalized = java.nio.file.Paths.get(path).normalize().toString()
    val shared = when {
        normalized == "/sdcard" || normalized.startsWith("/sdcard/") ->
            "/storage/emulated/0" + normalized.removePrefix("/sdcard")
        normalized == "/storage/self/primary" || normalized.startsWith("/storage/self/primary/") ->
            "/storage/emulated/0" + normalized.removePrefix("/storage/self/primary")
        else -> normalized
    }
    require(shared == "/storage/emulated/0" || shared.startsWith("/storage/emulated/0/")) {
        "Termux SSH needs a shared device folder, such as /storage/emulated/0/Projects. " +
            "Select that folder as your workspace and run termux-setup-storage in Termux. App-private folders cannot be shared."
    }
    require(!shared.startsWith("/storage/emulated/0/Android/")) { "Choose a shared folder outside Android/data and Android/obb" }
    return shared
}

internal fun termuxCommand(command: String, cwd: String): String {
    fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
    return "cd -- ${quote(termuxSharedPath(cwd))} && exec bash -c ${quote(command)}"
}

internal fun sshFingerprint(key: ByteArray): String =
    "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(key))

internal class FingerprintRepository(private val fingerprint: String) : HostKeyRepository {
    override fun check(host: String?, key: ByteArray): Int =
        if (MessageDigest.isEqual(sshFingerprint(key).toByteArray(), fingerprint.toByteArray())) HostKeyRepository.OK
        else HostKeyRepository.CHANGED
    override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit
    override fun remove(host: String?, type: String?) = Unit
    override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
    override fun getKnownHostsRepositoryID() = "Termux pinned host key"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
}

internal class LimitedSshOutput(private val limit: Int) : OutputStream() {
    private val bytes = ByteArrayOutputStream()
    @Volatile var truncated: Boolean = false
        private set
    @Volatile var lastWriteAtMs: Long = System.currentTimeMillis()
        private set
    @Synchronized override fun write(b: Int) {
        lastWriteAtMs = System.currentTimeMillis()
        if (bytes.size() < limit) bytes.write(b) else truncated = true
    }
    @Synchronized override fun write(b: ByteArray, off: Int, len: Int) {
        if (len > 0) lastWriteAtMs = System.currentTimeMillis()
        val count = minOf(len, (limit - bytes.size()).coerceAtLeast(0))
        bytes.write(b, off, count)
        if (count < len) truncated = true
    }
    @Synchronized fun size(): Int = bytes.size()
    @Synchronized fun text(): String {
        // The byte cap can split a multi-byte UTF-8 sequence;
        // decoding that tail yields U+FFFD, whose re-encoding is
        // not the bytes captured and normalizes differently per
        // wire. Drop an incomplete trailing sequence instead, the
        // byte-level twin of the surrogate-safe char cuts. Genuinely
        // invalid bytes mid-stream still decode with replacement,
        // exactly once, at capture time.
        var raw = bytes.toByteArray()
        if (truncated && raw.isNotEmpty()) {
            // Walk back over trailing continuation bytes to the lead
            // byte; if the sequence it announces extends past the
            // cap, drop the partial sequence. Complete or genuinely
            // invalid tails are left for the decoder as-is.
            var i = raw.size - 1
            var continuations = 0
            while (i >= 0 && continuations < 3 &&
                (raw[i].toInt() and 0xC0) == 0x80
            ) {
                i--
                continuations++
            }
            if (i >= 0) {
                val lead = raw[i].toInt() and 0xFF
                val expected = when {
                    lead >= 0xF0 -> 4
                    lead >= 0xE0 -> 3
                    lead >= 0xC0 -> 2
                    else -> 1
                }
                if (expected > 1 && raw.size - i < expected) {
                    raw = raw.copyOf(i)
                }
            }
        }
        return String(raw, Charsets.UTF_8) +
            if (truncated) "\n[output truncated]" else ""
    }
}

