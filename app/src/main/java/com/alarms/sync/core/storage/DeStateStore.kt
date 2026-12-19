package com.alarms.sync.core.storage

import android.content.Context
import android.content.SharedPreferences
import android.os.UserManager
import com.alarms.sync.core.model.AppThemeMode
import com.alarms.sync.core.model.PowerMode
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Direct-Encrypted (DE) storage safe before user unlock (BFU).
 * Mirrors is_full_shutdown, power_mode, theme_mode, and buffers BFU SMS spools
 * without touching CE DB or Android Keystore until UserManager.isUserUnlocked() is true.
 */
object DeStateStore {
    private const val DE_PREFS = "de_state"
    private const val KEY_FULL_SHUTDOWN = "is_full_shutdown"
    private const val KEY_POWER_MODE = "power_mode"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_BFU_RELAY_MODE = "bfu_relay_mode"
    private const val KEY_LAST_SYSTEM_SMS_ID = "last_system_sms_id"
    private const val KEY_SAFE_RAW_MODE = "safe_raw_mode"
    private const val KEY_CRASH_COUNT = "crash_count"
    private const val KEY_POISON_REF_ID = "poison_ref_id"
    private const val SPOOL_DIR = "de_spool"

    private val flushing = AtomicBoolean(false)

    data class SpooledSms(
        val fileName: String,
        val sender: String,
        val body: String,
        val simSlot: Int,
        val subId: Int,
        val smscTs: Long,
        val recvTs: Long,
        val systemSmsId: Long
    )

    private fun deContext(context: Context): Context =
        context.createDeviceProtectedStorageContext()

    private fun prefs(context: Context): SharedPreferences =
        deContext(context).getSharedPreferences(DE_PREFS, Context.MODE_PRIVATE)

    fun isFullShutdown(context: Context): Boolean =
        prefs(context).getBoolean(KEY_FULL_SHUTDOWN, false)

    fun setFullShutdown(context: Context, shutdown: Boolean) {
        prefs(context).edit().putBoolean(KEY_FULL_SHUTDOWN, shutdown).apply()
    }

    fun getPowerMode(context: Context): PowerMode {
        val id = prefs(context).getString(KEY_POWER_MODE, PowerMode.ANCHOR.id)
        return PowerMode.values().firstOrNull { it.id == id } ?: PowerMode.ANCHOR
    }

    fun setPowerMode(context: Context, mode: PowerMode) {
        prefs(context).edit().putString(KEY_POWER_MODE, mode.id).apply()
    }

    fun getThemeMode(context: Context): AppThemeMode {
        val id = prefs(context).getString(KEY_THEME_MODE, AppThemeMode.OBSIDIAN.id)
        return AppThemeMode.values().firstOrNull { it.id == id } ?: AppThemeMode.OBSIDIAN
    }

    fun setThemeMode(context: Context, mode: AppThemeMode) {
        prefs(context).edit().putString(KEY_THEME_MODE, mode.id).apply()
    }

    fun isBfuRelayMode(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BFU_RELAY_MODE, false)

    fun setBfuRelayMode(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_BFU_RELAY_MODE, enabled).apply()
    }

    fun getLastSystemSmsId(context: Context): Long =
        prefs(context).getLong(KEY_LAST_SYSTEM_SMS_ID, 0L)

    fun setLastSystemSmsId(context: Context, id: Long) {
        if (id > getLastSystemSmsId(context)) {
            prefs(context).edit().putLong(KEY_LAST_SYSTEM_SMS_ID, id).apply()
        }
    }

    /**
     * Unconditionally sets the last_system_sms_id high-water mark (used by reset_all).
     */
    fun resetLastSystemSmsId(context: Context, id: Long) {
        prefs(context).edit().putLong(KEY_LAST_SYSTEM_SMS_ID, id.coerceAtLeast(0L)).apply()
    }

    fun isSafeRawMode(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SAFE_RAW_MODE, false)

    fun setSafeRawMode(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SAFE_RAW_MODE, enabled).apply()
    }

    fun recordCrashAndCheckQuarantine(context: Context, refId: Long): Boolean {
        val p = prefs(context)
        val lastRef = p.getLong(KEY_POISON_REF_ID, -1L)
        val nextCount = if (refId > 0L && refId == lastRef) {
            p.getInt(KEY_CRASH_COUNT, 0) + 1
        } else {
            1
        }
        val safeRaw = nextCount >= 2
        p.edit()
            .putLong(KEY_POISON_REF_ID, refId)
            .putInt(KEY_CRASH_COUNT, nextCount)
            .putBoolean(KEY_SAFE_RAW_MODE, safeRaw)
            .apply()
        return safeRaw
    }

    fun clearCrashCounter(context: Context) {
        prefs(context).edit()
            .putInt(KEY_CRASH_COUNT, 0)
            .putLong(KEY_POISON_REF_ID, -1L)
            .apply()
    }

    fun spoolSmsBfu(
        context: Context,
        sender: String,
        body: String,
        simSlot: Int,
        subId: Int,
        smscTs: Long,
        recvTs: Long,
        systemSmsId: Long
    ) {
        val dir = File(deContext(context).filesDir, SPOOL_DIR)
        if (!dir.exists()) dir.mkdirs()
        val json = JSONObject().apply {
            put("sender", sender)
            put("body", body)
            put("simSlot", simSlot)
            put("subId", subId)
            put("smscTs", smscTs)
            put("recvTs", recvTs)
            put("systemSmsId", systemSmsId)
        }
        val file = File(dir, "sms_${recvTs}_${System.nanoTime()}.json")
        file.writeText(json.toString(), StandardCharsets.UTF_8)
    }

    fun countSpooledSms(context: Context): Int {
        val dir = File(deContext(context).filesDir, SPOOL_DIR)
        if (!dir.exists()) return 0
        return dir.listFiles()?.size ?: 0
    }

    fun isUserUnlocked(context: Context): Boolean {
        val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
        return um == null || um.isUserUnlocked
    }

    /**
     * Must be called asynchronously on ThreadRegistry.dbWriter after user unlock.
     */
    fun flushDeSpoolToCe(
        context: Context,
        onCommitSms: (SpooledSms) -> Unit
    ): Int {
        if (!isUserUnlocked(context)) return 0
        if (!flushing.compareAndSet(false, true)) return 0
        var flushed = 0
        try {
            val dir = File(deContext(context).filesDir, SPOOL_DIR)
            if (!dir.exists()) return 0
            val files = dir.listFiles()?.sortedBy { it.name } ?: return 0
            for (f in files) {
                try {
                    val obj = JSONObject(f.readText(StandardCharsets.UTF_8))
                    val item = SpooledSms(
                        fileName = f.name,
                        sender = obj.optString("sender", ""),
                        body = obj.optString("body", ""),
                        simSlot = obj.optInt("simSlot", 1),
                        subId = obj.optInt("subId", -1),
                        smscTs = obj.optLong("smscTs", 0L),
                        recvTs = obj.optLong("recvTs", System.currentTimeMillis()),
                        systemSmsId = obj.optLong("systemSmsId", 0L)
                    )
                    onCommitSms(item)
                    f.delete()
                    flushed++
                } catch (_: Throwable) {
                    // Rename corrupt spool so it doesn't block the queue
                    f.delete()
                }
            }
        } finally {
            flushing.set(false)
        }
        return flushed
    }
}
