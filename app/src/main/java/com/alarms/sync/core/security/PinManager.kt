package com.alarms.sync.core.security

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Offline PIN manager (4-8 digits) protecting only UI access.
 * - Off-thread PBKDF2WithHmacSHA256 (100,000 iterations + 16B CSPRNG salt)
 * - CharArray & derived ByteArray zeroed in finally
 * - Cold process-death initializes isUnlocked = false
 * - Reboot-safe lockout persisted via BOOT_COUNT + elapsedRealtime()
 */
object PinManager {
    private const val PREFS_PIN = "alarms_pin_gate"
    private const val KEY_HASH = "pin_hash"
    private const val KEY_SALT = "pin_salt"
    private const val KEY_FAIL_COUNT = "pin_fail_count"
    private const val KEY_SAVED_BOOT = "pin_saved_boot"
    private const val KEY_LOCKOUT_REM_MS = "pin_lockout_rem_ms"
    private const val KEY_LAST_CHECK_MONO = "pin_last_check_mono"
    private const val ITERATIONS = 100_000
    private const val KEY_BITS = 256

    @Volatile
    var isUnlocked: Boolean = false
        private set

    @Volatile
    var lastBackgroundMonoMs: Long = 0L

    @Volatile
    var suppressNextLockOnce: Boolean = false

    fun hasPin(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_PIN, Context.MODE_PRIVATE)
        return !prefs.getString(KEY_HASH, null).isNullOrEmpty() &&
            !prefs.getString(KEY_SALT, null).isNullOrEmpty()
    }

    fun setPin(context: Context, pinChars: CharArray): Boolean {
        if (pinChars.size !in 4..8 || pinChars.any { it !in '0'..'9' }) {
            pinChars.fill('\u0000')
            return false
        }
        val salt = ByteArray(16)
        SecureRandom().nextBytes(salt)
        val derived = derivePbkdf2(pinChars, salt)
        return try {
            val prefs = context.getSharedPreferences(PREFS_PIN, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(KEY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString(KEY_HASH, Base64.encodeToString(derived, Base64.NO_WRAP))
                .putInt(KEY_FAIL_COUNT, 0)
                .putLong(KEY_LOCKOUT_REM_MS, 0L)
                .apply()
            isUnlocked = true
            true
        } finally {
            pinChars.fill('\u0000')
            derived.fill(0)
        }
    }

    data class VerifyResult(
        val success: Boolean,
        val lockoutRemainingMs: Long,
        val failCount: Int
    )

    fun verifyPin(context: Context, pinChars: CharArray, unlockUi: Boolean = true): VerifyResult {
        return try {
            val rem = getLockoutRemainingMs(context)
            if (rem > 0L) {
                val fails = context.getSharedPreferences(PREFS_PIN, Context.MODE_PRIVATE).getInt(KEY_FAIL_COUNT, 0)
                return VerifyResult(false, rem, fails)
            }
            val prefs = context.getSharedPreferences(PREFS_PIN, Context.MODE_PRIVATE)
            val saltB64 = prefs.getString(KEY_SALT, null)
            val hashB64 = prefs.getString(KEY_HASH, null)
            if (saltB64.isNullOrEmpty() || hashB64.isNullOrEmpty()) {
                return VerifyResult(false, 0L, 0)
            }
            val salt = Base64.decode(saltB64, Base64.NO_WRAP)
            val expected = Base64.decode(hashB64, Base64.NO_WRAP)
            val derived = derivePbkdf2(pinChars, salt)
            try {
                if (MessageDigest.isEqual(expected, derived)) {
                    prefs.edit()
                        .putInt(KEY_FAIL_COUNT, 0)
                        .putLong(KEY_LOCKOUT_REM_MS, 0L)
                        .apply()
                    if (unlockUi) {
                        isUnlocked = true
                    }
                    VerifyResult(true, 0L, 0)
                } else {
                    val newFails = prefs.getInt(KEY_FAIL_COUNT, 0) + 1
                    val lockoutMs = computeLockoutMs(newFails)
                    val boot = readBootCount(context)
                    val nowMono = SystemClock.elapsedRealtime()
                    prefs.edit()
                        .putInt(KEY_FAIL_COUNT, newFails)
                        .putInt(KEY_SAVED_BOOT, boot)
                        .putLong(KEY_LOCKOUT_REM_MS, lockoutMs)
                        .putLong(KEY_LAST_CHECK_MONO, nowMono)
                        .commit()
                    VerifyResult(false, lockoutMs, newFails)
                }
            } finally {
                derived.fill(0)
            }
        } finally {
            pinChars.fill('\u0000')
        }
    }

    /**
     * Reboot-safe lockout timer using BOOT_COUNT + monotonic elapsedRealtime().
     * Across reboots, lockoutRemainingMs is preserved without subtracting pre-reboot time.
     */
    fun getLockoutRemainingMs(context: Context): Long {
        val prefs = context.getSharedPreferences(PREFS_PIN, Context.MODE_PRIVATE)
        val savedRem = prefs.getLong(KEY_LOCKOUT_REM_MS, 0L)
        if (savedRem <= 0L) return 0L
        val savedBoot = prefs.getInt(KEY_SAVED_BOOT, -1)
        val lastCheckMono = prefs.getLong(KEY_LAST_CHECK_MONO, 0L)
        val curBoot = readBootCount(context)
        val nowMono = SystemClock.elapsedRealtime()

        val updatedRem = computeUpdatedLockoutRemaining(
            savedBootCount = savedBoot,
            currentBootCount = curBoot,
            savedRemainingMs = savedRem,
            lastCheckMonoMs = lastCheckMono,
            nowMonoMs = nowMono
        )
        prefs.edit()
            .putInt(KEY_SAVED_BOOT, curBoot)
            .putLong(KEY_LOCKOUT_REM_MS, updatedRem)
            .putLong(KEY_LAST_CHECK_MONO, nowMono)
            .apply()
        return updatedRem
    }

    fun computeLockoutMs(failCount: Int): Long {
        return when {
            failCount >= 8 -> 300_000L // 5 minutes
            failCount >= 5 -> 30_000L  // 30 seconds
            else -> 0L
        }
    }

    fun computeUpdatedLockoutRemaining(
        savedBootCount: Int,
        currentBootCount: Int,
        savedRemainingMs: Long,
        lastCheckMonoMs: Long,
        nowMonoMs: Long
    ): Long {
        if (savedRemainingMs <= 0L) return 0L
        return if (savedBootCount == currentBootCount && nowMonoMs >= lastCheckMonoMs) {
            (savedRemainingMs - (nowMonoMs - lastCheckMonoMs)).coerceAtLeast(0L)
        } else {
            // Device rebooted (or clock reset): countdown resumes from remaining penalty
            (savedRemainingMs - nowMonoMs.coerceAtLeast(0L)).coerceAtLeast(0L)
        }
    }

    fun unlockFromBiometric() {
        isUnlocked = true
    }

    fun lockNow() {
        isUnlocked = false
    }

    fun onAppBackgrounded() {
        lastBackgroundMonoMs = SystemClock.elapsedRealtime()
    }

    fun evaluateAutoLockOnResume(autoLockTimeoutSec: Long) {
        if (!isUnlocked) return
        if (suppressNextLockOnce) {
            suppressNextLockOnce = false
            return
        }
        if (lastBackgroundMonoMs <= 0L) return
        val elapsedSec = (SystemClock.elapsedRealtime() - lastBackgroundMonoMs) / 1000L
        if (autoLockTimeoutSec == 0L || elapsedSec >= autoLockTimeoutSec) {
            isUnlocked = false
        }
    }

    fun verifyPinForTelegramAuth(context: Context, rawPin: String): VerifyResult {
        val chars = rawPin.trim().toCharArray()
        return verifyPin(context, chars, unlockUi = false)
    }

    private fun readBootCount(context: Context): Int {
        return try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
        } catch (_: Throwable) {
            0
        }
    }

    private fun derivePbkdf2(pinChars: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pinChars, salt, ITERATIONS, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
