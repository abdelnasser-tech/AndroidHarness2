package com.androidharness.app.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM value encryption with an AndroidKeyStore-held key.
 *
 * Replacement for androidx.security EncryptedSharedPreferences/MasterKey,
 * which Android Developers now deprecates. Values are stored as
 * "v2:" + base64(12-byte random IV || ciphertext||tag) in a plain
 * SharedPreferences file; key names stay readable (they reveal only slot
 * names like provider ids, never secret material). The file is excluded
 * from backup/transfer rules like its predecessor.
 */
internal object CredentialCipher {
    private const val PREFIX = "v2:"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private val random = SecureRandom()

    fun encrypt(key: SecretKey, plaintext: String): String {
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        val body = iv + cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.getEncoder().encodeToString(body)
    }

    fun decrypt(key: SecretKey, encoded: String): String {
        require(encoded.startsWith(PREFIX)) { "not a v2 credential value" }
        val body = Base64.getDecoder().decode(encoded.removePrefix(PREFIX))
        require(body.size > IV_BYTES) { "truncated credential value" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE, key,
            GCMParameterSpec(TAG_BITS, body.copyOfRange(0, IV_BYTES)),
        )
        return String(cipher.doFinal(body.copyOfRange(IV_BYTES, body.size)), Charsets.UTF_8)
    }

    fun isEncrypted(value: String?): Boolean = value?.startsWith(PREFIX) == true
}

/**
 * SharedPreferences facade encrypting every string value with
 * [CredentialCipher]. Only string values are used for credentials; other
 * types delegate plainly so the interface stays honest.
 */
internal class KeystoreEncryptedPreferences(
    context: Context,
    name: String,
    keyAlias: String = KEY_ALIAS,
) : SharedPreferences {

    private val backing = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val key: SecretKey = loadOrCreateKey(keyAlias)

    fun isMigrated(): Boolean = backing.getBoolean(MARKER_KEY, false)

    fun markMigrated(): Boolean =
        backing.edit().putBoolean(MARKER_KEY, true).commit()

    override fun getAll(): Map<String, *> =
        backing.all.filterKeys { it != MARKER_KEY }
            .mapValues { (_, v) -> if (v is String) CredentialCipher.decrypt(key, v) else v }

    override fun getString(keyName: String, defValue: String?): String? {
        val raw = backing.getString(keyName, null) ?: return defValue
        return CredentialCipher.decrypt(key, raw)
    }

    override fun getStringSet(keyName: String, defValues: MutableSet<String>?): MutableSet<String>? =
        backing.getStringSet(keyName, defValues)

    override fun getInt(keyName: String, defValue: Int): Int = backing.getInt(keyName, defValue)
    override fun getLong(keyName: String, defValue: Long): Long = backing.getLong(keyName, defValue)
    override fun getFloat(keyName: String, defValue: Float): Float = backing.getFloat(keyName, defValue)
    override fun getBoolean(keyName: String, defValue: Boolean): Boolean =
        backing.getBoolean(keyName, defValue)

    override fun contains(keyName: String): Boolean =
        keyName != MARKER_KEY && backing.contains(keyName)

    override fun edit(): SharedPreferences.Editor = Editor(backing.edit())

    override fun registerOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = backing.registerOnSharedPreferenceChangeListener(listener)

    override fun unregisterOnSharedPreferenceChangeListener(
        listener: SharedPreferences.OnSharedPreferenceChangeListener?,
    ) = backing.unregisterOnSharedPreferenceChangeListener(listener)

    private inner class Editor(
        private val delegate: SharedPreferences.Editor,
    ) : SharedPreferences.Editor {
        override fun putString(keyName: String, value: String?): SharedPreferences.Editor {
            if (value == null) delegate.remove(keyName)
            else delegate.putString(keyName, CredentialCipher.encrypt(key, value))
            return this
        }

        override fun putStringSet(
            keyName: String, values: MutableSet<String>?,
        ): SharedPreferences.Editor = apply { delegate.putStringSet(keyName, values) }

        override fun putInt(keyName: String, value: Int): SharedPreferences.Editor =
            apply { delegate.putInt(keyName, value) }

        override fun putLong(keyName: String, value: Long): SharedPreferences.Editor =
            apply { delegate.putLong(keyName, value) }

        override fun putFloat(keyName: String, value: Float): SharedPreferences.Editor =
            apply { delegate.putFloat(keyName, value) }

        override fun putBoolean(keyName: String, value: Boolean): SharedPreferences.Editor =
            apply { delegate.putBoolean(keyName, value) }

        override fun remove(keyName: String): SharedPreferences.Editor =
            apply { delegate.remove(keyName) }

        override fun clear(): SharedPreferences.Editor = apply {
            delegate.clear()
            // Keep the migration marker: clearing credentials must not
            // resurrect the legacy file on next launch.
            if (isMigrated()) delegate.putBoolean(MARKER_KEY, true)
        }

        override fun commit(): Boolean = delegate.commit()
        override fun apply() = delegate.apply()
    }

    private companion object {
        const val KEY_ALIAS = "ah2_credentials_v2"
        const val MARKER_KEY = "__ah2_migrated_v2"

        fun loadOrCreateKey(alias: String): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(alias, null) as? SecretKey)?.let { return it }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            return generator.generateKey()
        }
    }
}
