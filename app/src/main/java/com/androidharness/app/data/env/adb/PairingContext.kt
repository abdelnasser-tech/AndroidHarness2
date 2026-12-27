package com.androidharness.app.data.env.adb

/**
 * Native SPAKE2 exchange for Android's wireless debugging pairing.
 * Adapted from Shizuku (Apache 2.0); the native side is adb_pairing.cpp.
 *
 * All native calls are synchronized on this instance and guarded by
 * [destroyed]: use after destroy throws instead of handing a freed
 * native pointer to JNI, and destroy is idempotent so a double close
 * cannot double-free.
 */
internal class PairingContext private constructor(private val nativePtr: Long) {

    private var destroyed = false

    val msg: ByteArray = nativeMsg(nativePtr)

    @Synchronized
    fun initCipher(theirMsg: ByteArray): Boolean {
        checkAlive()
        return nativeInitCipher(nativePtr, theirMsg)
    }

    @Synchronized
    fun encrypt(input: ByteArray): ByteArray? {
        checkAlive()
        return nativeEncrypt(nativePtr, input)
    }

    @Synchronized
    fun decrypt(input: ByteArray): ByteArray? {
        checkAlive()
        return nativeDecrypt(nativePtr, input)
    }

    @Synchronized
    fun destroy() {
        if (destroyed) return
        destroyed = true
        nativeDestroy(nativePtr)
    }

    private fun checkAlive() {
        check(!destroyed) { "PairingContext used after destroy" }
    }

    private external fun nativeMsg(nativePtr: Long): ByteArray
    private external fun nativeInitCipher(nativePtr: Long, theirMsg: ByteArray): Boolean
    private external fun nativeEncrypt(nativePtr: Long, input: ByteArray): ByteArray?
    private external fun nativeDecrypt(nativePtr: Long, input: ByteArray): ByteArray?
    private external fun nativeDestroy(nativePtr: Long)

    companion object {
        fun create(password: ByteArray): PairingContext? {
            val pointer = nativeConstructor(true, password)
            return if (pointer != 0L) PairingContext(pointer) else null
        }

        @JvmStatic
        private external fun nativeConstructor(isClient: Boolean, password: ByteArray): Long
    }
}
