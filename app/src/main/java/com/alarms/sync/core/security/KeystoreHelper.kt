package com.alarms.sync.core.security

import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.KeyStoreException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object KeystoreHelper {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "alarms_vault_master_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_LENGTH = 12
    private const val TAG_BITS = 128

    @Volatile
    var safeCaptureOnlyMode: Boolean = false
        private set

    @Synchronized
    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()

        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        kg.init(spec)
        return kg.generateKey()
    }

    /**
     * 2-step Android 9-10 boot Keystore retry (250ms -> 750ms) before falling back to Safe Capture-Only Mode.
     */
    private inline fun <T> withBootRetry(block: () -> T): T {
        val delays = longArrayOf(250L, 750L)
        var lastErr: Throwable? = null
        for (attempt in 0..delays.size) {
            try {
                val res = block()
                safeCaptureOnlyMode = false
                return res
            } catch (e: Throwable) {
                lastErr = e
                if (attempt < delays.size && isTransientKeystoreError(e)) {
                    SystemClock.sleep(delays[attempt])
                } else {
                    break
                }
            }
        }
        if (lastErr == null || isTransientKeystoreError(lastErr)) {
            safeCaptureOnlyMode = true
        }
        throw (lastErr ?: KeyStoreException("Keystore unavailable"))
    }

    private fun isTransientKeystoreError(t: Throwable): Boolean {
        return t is KeyStoreException ||
            t is IllegalStateException ||
            t is java.security.UnrecoverableKeyException ||
            t is java.security.ProviderException
    }

    /**
     * Seals plaintext bytes using Keystore-randomized 12B IV: [IV(12B) || Ciphertext || Tag(16B)].
     */
    fun encrypt(plaintext: ByteArray): ByteArray {
        return withBootRetry {
            val key = getOrCreateKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            require(iv != null && iv.size == IV_LENGTH) { "Invalid Keystore IV length" }
            val ct = cipher.doFinal(plaintext)
            ByteArray(IV_LENGTH + ct.size).also { out ->
                System.arraycopy(iv, 0, out, 0, IV_LENGTH)
                System.arraycopy(ct, 0, out, IV_LENGTH, ct.size)
            }
        }
    }

    fun decrypt(blob: ByteArray): ByteArray {
        require(blob.size > IV_LENGTH + 16) { "Corrupt Keystore blob" }
        return withBootRetry {
            val key = getOrCreateKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val spec = GCMParameterSpec(TAG_BITS, blob, 0, IV_LENGTH)
            cipher.init(Cipher.DECRYPT_MODE, key, spec)
            cipher.doFinal(blob, IV_LENGTH, blob.size - IV_LENGTH)
        }
    }

    fun runSelfTest(): Boolean {
        return try {
            val probe = byteArrayOf(0x41, 0x4C, 0x4D, 0x53)
            val sealed = encrypt(probe)
            val opened = decrypt(sealed)
            val ok = opened.contentEquals(probe)
            opened.fill(0)
            ok
        } catch (_: Throwable) {
            false
        }
    }
}
