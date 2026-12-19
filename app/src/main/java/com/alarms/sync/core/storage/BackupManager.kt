package com.alarms.sync.core.storage

import android.content.Context
import com.alarms.sync.core.model.ConfigKey
import com.alarms.sync.core.security.SecretCache
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Portable Fleet-Safe .almbak Encrypted Backup:
 * Format: Magic("ALMB1", 5B) + Salt(16B) + IV(12B) + AES-256-GCM(PBKDF2-HMAC-SHA256(pass, salt, 100_000), AAD="ALMB1", deflate(JSON))
 * Zero Android Keystore binding, zero storage permissions (used with SAF).
 */
object BackupManager {
    private val MAGIC = byteArrayOf('A'.code.toByte(), 'L'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte(), '1'.code.toByte())
    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val ITERATIONS = 100_000

    fun exportEncrypted(context: Context, passphrase: CharArray): ByteArray {
        val db = AlarmsDatabase.getInstance(context)
        val configMap = db.exportConfigMap()
        val secretsMap = SecretCache.exportAllUnmasked(context)

        val root = JSONObject().apply {
            put("version", 1)
            put("exportedAt", System.currentTimeMillis())
            put("config", JSONObject(configMap))
            put("secrets", JSONObject(secretsMap))
        }
        val plainBytes = root.toString().toByteArray(StandardCharsets.UTF_8)
        val deflated = deflate(plainBytes)
        plainBytes.fill(0)

        val rng = SecureRandom()
        val salt = ByteArray(SALT_LEN).also { rng.nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { rng.nextBytes(it) }
        val keyBytes = deriveKey(passphrase, salt)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(MAGIC)
            val ct = cipher.doFinal(deflated)
            ByteArray(MAGIC.size + SALT_LEN + IV_LEN + ct.size).apply {
                var pos = 0
                System.arraycopy(MAGIC, 0, this, pos, MAGIC.size); pos += MAGIC.size
                System.arraycopy(salt, 0, this, pos, SALT_LEN); pos += SALT_LEN
                System.arraycopy(iv, 0, this, pos, IV_LEN); pos += IV_LEN
                System.arraycopy(ct, 0, this, pos, ct.size)
            }
        } finally {
            passphrase.fill('\u0000')
            keyBytes.fill(0)
            deflated.fill(0)
        }
    }

    data class ImportResult(
        val importedKeys: Int,
        val importedSecrets: Int,
        val deviceTag: String
    )

    fun importEncrypted(
        context: Context,
        blob: ByteArray,
        passphrase: CharArray,
        cloningToNewDevice: Boolean
    ): ImportResult {
        require(blob.size > MAGIC.size + SALT_LEN + IV_LEN + 16) { "Invalid .almbak file" }
        for (i in MAGIC.indices) {
            require(blob[i] == MAGIC[i]) { "Unsupported backup header" }
        }
        val salt = blob.copyOfRange(MAGIC.size, MAGIC.size + SALT_LEN)
        val iv = blob.copyOfRange(MAGIC.size + SALT_LEN, MAGIC.size + SALT_LEN + IV_LEN)
        val ct = blob.copyOfRange(MAGIC.size + SALT_LEN + IV_LEN, blob.size)
        val keyBytes = deriveKey(passphrase, salt)

        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(MAGIC)
            val deflated = cipher.doFinal(ct)
            val jsonBytes = inflate(deflated)
            deflated.fill(0)
            val jsonStr = String(jsonBytes, StandardCharsets.UTF_8)
            jsonBytes.fill(0)

            val root = JSONObject(jsonStr)
            val cfgObj = root.optJSONObject("config") ?: JSONObject()
            val secObj = root.optJSONObject("secrets") ?: JSONObject()

            val cfgMap = LinkedHashMap<String, String>()
            val cfgKeys = cfgObj.keys()
            while (cfgKeys.hasNext()) {
                val k = cfgKeys.next()
                cfgMap[k] = cfgObj.optString(k, "")
            }

            if (cloningToNewDevice) {
                val curTag = cfgMap[ConfigKey.DEVICE_TAG.key] ?: "Relay-01"
                val suffix = ((System.currentTimeMillis() / 1000L) % 1000L).toString().padStart(3, '0')
                cfgMap[ConfigKey.DEVICE_TAG.key] = "$curTag-clone-$suffix"
                // Fleet safety: force Telegram Remote Control OFF on clone until unique Bot Token confirmed
                cfgMap[ConfigKey.TG_REMOTE_ENABLED.key] = "false"
                cfgMap[ConfigKey.IS_FULL_SHUTDOWN.key] = "false"
            }

            val secMap = LinkedHashMap<String, String>()
            val secKeys = secObj.keys()
            while (secKeys.hasNext()) {
                val k = secKeys.next()
                secMap[k] = secObj.optString(k, "")
            }

            AlarmsDatabase.getInstance(context).importConfigMap(cfgMap)
            SecretCache.importAll(context, secMap)

            ImportResult(
                importedKeys = cfgMap.size,
                importedSecrets = secMap.size,
                deviceTag = cfgMap[ConfigKey.DEVICE_TAG.key] ?: "Relay-01"
            )
        } finally {
            passphrase.fill('\u0000')
            keyBytes.fill(0)
        }
    }

    private fun deriveKey(passphrase: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(passphrase, salt, ITERATIONS, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun deflate(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        return try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(input.size)
            val buf = ByteArray(1024)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun inflate(input: ByteArray): ByteArray {
        val maxOutputBytes = 4 * 1024 * 1024 // 4 MB decompression bomb cap
        val inflater = Inflater()
        inflater.setInput(input)
        val out = ByteArrayOutputStream(minOf(input.size * 2, 65_536))
        val buf = ByteArray(1024)
        try {
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n == 0 && inflater.needsInput()) break
                if (out.size() + n > maxOutputBytes) {
                    throw IllegalStateException("Backup payload exceeds maximum allowed size")
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }
}
