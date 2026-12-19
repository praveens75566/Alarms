package com.alarms.sync.core.security

import android.content.Context
import android.os.UserManager
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

/**
 * Volatile in-RAM SecretCache avoiding TrustZone TEE Binder IPC (~15-60ms) on every SMS/poll.
 * Credentials are sealed at rest via KeystoreHelper in CE SharedPreferences ("alarms_vault")
 * and decrypted once on unlock/warm-up or config edit into zeroable ByteArrays.
 */
object SecretCache {
    const val KEY_WEBHOOK_TOKEN = "sec_webhook_token"
    const val KEY_WEBHOOK_HMAC = "sec_webhook_hmac"
    const val KEY_TG_BOT_TOKEN = "sec_tg_bot_token"
    private const val VAULT_PREFS = "alarms_vault"

    const val KEY_SMTP_PASSWORD = "sec_smtp_password"

    private val ramCache = ConcurrentHashMap<String, ByteArray>()
    @Volatile
    private var loadedFromDisk = false

    fun ensureLoaded(context: Context): Boolean {
        if (loadedFromDisk) return true
        val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
        if (um != null && !um.isUserUnlocked) return false
        synchronized(this) {
            if (loadedFromDisk) return true
            val prefs = context.getSharedPreferences(VAULT_PREFS, Context.MODE_PRIVATE)
            val allKeys = listOf(KEY_WEBHOOK_TOKEN, KEY_WEBHOOK_HMAC, KEY_TG_BOT_TOKEN, KEY_SMTP_PASSWORD)
            for (k in allKeys) {
                val enc = prefs.getString(k, null)
                if (!enc.isNullOrEmpty()) {
                    try {
                        val blob = Base64.decode(enc, Base64.NO_WRAP)
                        val plain = KeystoreHelper.decrypt(blob)
                        ramCache.put(k, plain)?.fill(0)
                    } catch (_: Throwable) {
                        // KeystoreHelper sets safeCaptureOnlyMode if unavailable
                    }
                }
            }
            loadedFromDisk = !KeystoreHelper.safeCaptureOnlyMode
            return loadedFromDisk
        }
    }

    fun putSecret(context: Context, key: String, chars: CharArray) {
        val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
        if (um != null && !um.isUserUnlocked) {
            chars.fill('\u0000')
            return
        }
        val prefs = context.getSharedPreferences(VAULT_PREFS, Context.MODE_PRIVATE)
        if (chars.isEmpty()) {
            ramCache.remove(key)?.fill(0)
            prefs.edit().remove(key).apply()
            return
        }
        val plainBytes = charsToUtf8(chars)
        try {
            val sealed = KeystoreHelper.encrypt(plainBytes)
            val b64 = Base64.encodeToString(sealed, Base64.NO_WRAP)
            prefs.edit().putString(key, b64).apply()
            val copy = plainBytes.copyOf()
            ramCache.put(key, copy)?.fill(0)
        } finally {
            plainBytes.fill(0)
        }
    }

    fun putSecret(context: Context, key: String, value: String) {
        val chars = value.toCharArray()
        try {
            putSecret(context, key, chars)
        } finally {
            chars.fill('\u0000')
        }
    }

    fun hasSecret(context: Context, key: String): Boolean {
        ensureLoaded(context)
        val b = ramCache[key]
        return b != null && b.isNotEmpty()
    }

    fun getSecretChars(context: Context, key: String): CharArray? {
        ensureLoaded(context)
        val b = ramCache[key] ?: return null
        if (b.isEmpty()) return null
        return String(b, StandardCharsets.UTF_8).toCharArray()
    }

    fun getSecretString(context: Context, key: String): String {
        ensureLoaded(context)
        val b = ramCache[key] ?: return ""
        return String(b, StandardCharsets.UTF_8)
    }

    fun getMaskedSummary(context: Context, key: String): String {
        val s = getSecretString(context, key)
        if (s.isEmpty()) return "Not set"
        return if (s.length <= 6) "••••••" else "${s.take(3)}••••${s.takeLast(3)}"
    }

    fun clearKey(context: Context, key: String) {
        ramCache.remove(key)?.fill(0)
        val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
        if (um == null || um.isUserUnlocked) {
            context.getSharedPreferences(VAULT_PREFS, Context.MODE_PRIVATE).edit().remove(key).apply()
        }
    }

    fun zeroAll() {
        for ((_, arr) in ramCache) {
            arr.fill(0)
        }
        ramCache.clear()
        loadedFromDisk = false
    }

    fun exportAllUnmasked(context: Context): Map<String, String> {
        ensureLoaded(context)
        val out = LinkedHashMap<String, String>()
        for (k in listOf(KEY_WEBHOOK_TOKEN, KEY_WEBHOOK_HMAC, KEY_TG_BOT_TOKEN, KEY_SMTP_PASSWORD)) {
            val v = getSecretString(context, k)
            if (v.isNotEmpty()) out[k] = v
        }
        return out
    }

    fun importAll(context: Context, secrets: Map<String, String>) {
        for ((k, v) in secrets) {
            if (k == KEY_WEBHOOK_TOKEN || k == KEY_WEBHOOK_HMAC || k == KEY_TG_BOT_TOKEN || k == KEY_SMTP_PASSWORD) {
                putSecret(context, k, v)
            }
        }
    }

    private fun charsToUtf8(chars: CharArray): ByteArray {
        val cb = java.nio.CharBuffer.wrap(chars)
        val bb = StandardCharsets.UTF_8.encode(cb)
        return try {
            ByteArray(bb.remaining()).also { bb.get(it) }
        } finally {
            if (bb.hasArray()) {
                bb.array().fill(0)
            }
        }
    }
}
