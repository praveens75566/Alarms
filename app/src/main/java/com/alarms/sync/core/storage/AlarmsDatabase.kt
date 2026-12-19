package com.alarms.sync.core.storage

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import com.alarms.sync.core.model.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * Single process-wide SQLite WAL database singleton with:
 * - Strict WAL + NORMAL + 5s busy_timeout + MEMORY temp_store + -1024 cache + 200 autocheckpoint
 * - Fresh-DB INCREMENTAL auto_vacuum
 * - 8 schema tables + 7 covering indices + pre-compiled SQLiteStatements
 * - Single-commit capture transaction (< 2ms burst)
 * - 100-entry audit_logs ring buffer & 150-event redacted flight_log buffer
 * - In-RAM piggybacked telemetry, channel metrics & non-error flight_log flushing
 * - Stateless keyset pagination for exports (WHERE id < ? ORDER BY id DESC LIMIT 100)
 */
class AlarmsDatabase private constructor(
    private val appContext: Context
) : SQLiteOpenHelper(
    appContext,
    DB_NAME,
    null,
    DB_VERSION,
    CorruptionHandler(appContext)
) {

    @Volatile
    private var configSnapshot: ConfigSnapshot = ConfigSnapshot()

    @Volatile
    private var configLoadedFromDb: Boolean = false

    // Cached monotonic ref_id sequence (initialized in onOpen, eliminates MAX(ref_id) query per capture)
    private val nextRefIdSeq = AtomicLong(0L)

    // In-RAM telemetry delta counters flushed piggybacked on DB commits/maintenance/shutdown
    private val pendingLatencySumMs = AtomicLong(0L)
    private val pendingLatencyCount = AtomicLong(0L)
    private val pendingSentCount = AtomicLong(0L)
    private val pendingFailCount = AtomicLong(0L)
    private val pendingL3L4Bytes = AtomicLong(0L)
    private val pendingL7Bytes = AtomicLong(0L)
    private val pendingStatValues = ConcurrentHashMap<String, Long>()
    private val pendingFlightEvents = ConcurrentLinkedQueue<FlightEvent>()

    // Serializes pre-compiled SQLiteStatement usage across dbWriter/netExecutor/receivers
    private val writeLock = Any()

    // Pre-compiled hot statements (initialized once DB is writable)
    private var stmtInsertInbound: SQLiteStatement? = null
    private var stmtInsertJob: SQLiteStatement? = null
    private var stmtInsertAudit: SQLiteStatement? = null
    private var stmtTrimAudit: SQLiteStatement? = null
    private var stmtUpdateJobState: SQLiteStatement? = null
    private var stmtInsertFlight: SQLiteStatement? = null
    private var stmtTrimFlight: SQLiteStatement? = null
    private var stmtUpsertStat: SQLiteStatement? = null
    private var stmtUpsertConfig: SQLiteStatement? = null
    private var stmtUpdateLease: SQLiteStatement? = null

    private class CorruptionHandler(private val ctx: Context) : DatabaseErrorHandler {
        override fun onCorruption(dbObj: SQLiteDatabase) {
            try {
                val path = dbObj.path
                if (path != null) {
                    val f = File(path)
                    if (f.exists()) {
                        f.copyTo(File(ctx.filesDir, "alarms_salvage_${System.currentTimeMillis()}.db"), overwrite = true)
                    }
                }
            } catch (_: Throwable) {
            }
            try {
                SQLiteDatabase.deleteDatabase(File(dbObj.path))
            } catch (_: Throwable) {
            }
        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        try {
            db.enableWriteAheadLogging()
        } catch (_: Throwable) {
        }
        val pragmas = arrayOf(
            "PRAGMA synchronous = NORMAL",
            "PRAGMA busy_timeout = 5000",
            "PRAGMA temp_store = MEMORY",
            "PRAGMA cache_size = -1024",
            "PRAGMA wal_autocheckpoint = 200"
        )
        for (sql in pragmas) {
            try {
                db.rawQuery(sql, null).use { it.moveToFirst() }
            } catch (_: Throwable) {
            }
        }
        if (!db.isReadOnly) {
            try {
                if (db.version == 0) {
                    db.rawQuery("PRAGMA auto_vacuum = INCREMENTAL", null).use { it.moveToFirst() }
                }
            } catch (_: Throwable) {
            }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS inbound_messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ref_id INTEGER NOT NULL,
                sender TEXT NOT NULL,
                normalized_sender TEXT NOT NULL,
                body TEXT NOT NULL,
                sim_slot INTEGER NOT NULL,
                sub_id INTEGER NOT NULL,
                smsc_ts INTEGER NOT NULL,
                recv_ts INTEGER NOT NULL,
                takeover_ts INTEGER NOT NULL,
                dedup_anchor_ts INTEGER NOT NULL,
                smsc_skewed INTEGER NOT NULL DEFAULT 0,
                body_hash TEXT NOT NULL,
                system_sms_id INTEGER NOT NULL DEFAULT 0,
                tg_message_id INTEGER NOT NULL DEFAULT 0,
                is_otp INTEGER NOT NULL DEFAULT 0,
                otp_code TEXT,
                is_deleted INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS delivery_jobs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                message_id INTEGER NOT NULL,
                ref_id INTEGER NOT NULL,
                channel TEXT NOT NULL,
                state TEXT NOT NULL,
                priority INTEGER NOT NULL,
                attempt_count INTEGER NOT NULL DEFAULT 0,
                parts_total INTEGER NOT NULL DEFAULT 1,
                parts_acked_mask INTEGER NOT NULL DEFAULT 0,
                next_attempt_mono_ms INTEGER NOT NULL,
                lease_expires_mono_ms INTEGER NOT NULL DEFAULT 0,
                created_mono_ms INTEGER NOT NULL,
                created_wall_ms INTEGER NOT NULL,
                expires_at_wall_ms INTEGER NOT NULL,
                bytes_sent INTEGER NOT NULL DEFAULT 0,
                latency_ms INTEGER NOT NULL DEFAULT 0,
                last_error TEXT NOT NULL DEFAULT '',
                is_fallback INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS audit_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ref_id INTEGER NOT NULL,
                ts_ms INTEGER NOT NULL,
                sender TEXT NOT NULL,
                preview TEXT NOT NULL,
                sim_slot INTEGER NOT NULL,
                channel TEXT NOT NULL,
                state TEXT NOT NULL,
                is_otp INTEGER NOT NULL DEFAULT 0,
                latency_ms INTEGER NOT NULL DEFAULT 0,
                bytes_sent INTEGER NOT NULL DEFAULT 0,
                attempts INTEGER NOT NULL DEFAULT 0,
                error_summary TEXT NOT NULL DEFAULT '',
                is_command INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS flight_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                mono_ms INTEGER NOT NULL,
                wall_ms INTEGER NOT NULL,
                component TEXT NOT NULL,
                transition TEXT NOT NULL,
                code INTEGER NOT NULL DEFAULT 0,
                detail TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS cmd_queue (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                update_id INTEGER NOT NULL UNIQUE,
                payload TEXT NOT NULL,
                cmd_accepted_at INTEGER NOT NULL,
                crash_count INTEGER NOT NULL DEFAULT 0,
                state TEXT NOT NULL DEFAULT 'QUEUED'
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS config_kv (
                k TEXT PRIMARY KEY,
                v TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS dns_cache (
                host TEXT NOT NULL,
                network_fp TEXT NOT NULL,
                ips_csv TEXT NOT NULL,
                last_family TEXT NOT NULL,
                expires_mono_ms INTEGER NOT NULL,
                negative INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (host, network_fp)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS stats_counters (
                k TEXT PRIMARY KEY,
                v INTEGER NOT NULL DEFAULT 0,
                day_key TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )

        ensureCoveringIndices(db)
    }

    private fun ensureCoveringIndices(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_jobs_dispatch ON delivery_jobs(state, priority, next_attempt_mono_ms)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_jobs_ref_state ON delivery_jobs(ref_id, state)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_audit_ref_cmd ON audit_logs(ref_id, is_command)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_inbound_dedup ON inbound_messages(body_hash, sim_slot, dedup_anchor_ts)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_inbound_ref ON inbound_messages(ref_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_inbound_tg_msg ON inbound_messages(tg_message_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_inbound_del_recv ON inbound_messages(is_deleted, recv_ts)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Forward-safe schema upgrades here
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (!db.isReadOnly) {
            try {
                ensureCoveringIndices(db)
            } catch (_: Throwable) {
            }
            prepareStatements(db)
            normalizeMonotonicTimersAfterRebootLocked(db)
            loadConfigSnapshotLocked(db)
            syncNextRefIdSeqLocked(db)
        }
    }

    private fun syncNextRefIdSeqLocked(db: SQLiteDatabase) {
        try {
            db.rawQuery("SELECT COALESCE(MAX(ref_id), 0) FROM inbound_messages", null).use { c ->
                val maxRef = if (c.moveToFirst()) c.getLong(0).coerceAtLeast(0L) else 0L
                nextRefIdSeq.set(maxRef)
            }
        } catch (_: Throwable) {
        }
    }

    private fun normalizeMonotonicTimersAfterRebootLocked(db: SQLiteDatabase) {
        val nowMono = SystemClock.elapsedRealtime()
        val curBoot = try {
            Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT, -1)
        } catch (_: Throwable) {
            -1
        }
        var savedBoot = Int.MIN_VALUE
        db.rawQuery("SELECT v FROM config_kv WHERE k = '__last_boot_count' LIMIT 1", null).use { c ->
            if (c.moveToFirst()) savedBoot = c.getString(0).toIntOrNull() ?: Int.MIN_VALUE
        }
        val rebootDetected = (curBoot >= 0 && savedBoot != curBoot)
        db.beginTransactionNonExclusive()
        try {
            if (rebootDetected) {
                db.execSQL(
                    "UPDATE delivery_jobs SET state = 'RETRY_WAIT', lease_expires_mono_ms = 0, next_attempt_mono_ms = ? WHERE state = 'IN_FLIGHT'",
                    arrayOf(nowMono.toString())
                )
                db.execSQL(
                    "UPDATE delivery_jobs SET next_attempt_mono_ms = ? WHERE state IN ('QUEUED', 'RETRY_WAIT') AND next_attempt_mono_ms > ?",
                    arrayOf(nowMono.toString(), nowMono.toString())
                )
                db.execSQL(
                    "UPDATE delivery_jobs SET created_mono_ms = ? WHERE created_mono_ms > ?",
                    arrayOf(nowMono.toString(), nowMono.toString())
                )
                db.execSQL("DELETE FROM dns_cache")
                db.execSQL(
                    "INSERT OR REPLACE INTO config_kv(k, v) VALUES ('__last_boot_count', ?)",
                    arrayOf(curBoot.toString())
                )
            } else {
                // Belt-and-suspenders when BOOT_COUNT is unavailable or clock jumps backward
                db.execSQL(
                    "UPDATE delivery_jobs SET state = 'RETRY_WAIT', lease_expires_mono_ms = 0, next_attempt_mono_ms = ? WHERE state = 'IN_FLIGHT' AND lease_expires_mono_ms > ?",
                    arrayOf(nowMono.toString(), (nowMono + 120_000L).toString())
                )
                db.execSQL(
                    "UPDATE delivery_jobs SET next_attempt_mono_ms = ? WHERE state IN ('QUEUED', 'RETRY_WAIT') AND next_attempt_mono_ms > ?",
                    arrayOf(nowMono.toString(), (nowMono + 86_400_000L).toString())
                )
            }
            db.setTransactionSuccessful()
        } catch (_: Throwable) {
        } finally {
            db.endTransaction()
        }
    }

    private fun prepareStatements(db: SQLiteDatabase) {
        synchronized(writeLock) {
            try { stmtInsertInbound?.close() } catch (_: Throwable) {}
            try { stmtInsertJob?.close() } catch (_: Throwable) {}
            try { stmtInsertAudit?.close() } catch (_: Throwable) {}
            try { stmtTrimAudit?.close() } catch (_: Throwable) {}
            try { stmtUpdateJobState?.close() } catch (_: Throwable) {}
            try { stmtInsertFlight?.close() } catch (_: Throwable) {}
            try { stmtTrimFlight?.close() } catch (_: Throwable) {}
            try { stmtUpsertStat?.close() } catch (_: Throwable) {}
            try { stmtUpsertConfig?.close() } catch (_: Throwable) {}
            try { stmtUpdateLease?.close() } catch (_: Throwable) {}

            stmtInsertInbound = db.compileStatement(
                """
                INSERT INTO inbound_messages(
                    ref_id, sender, normalized_sender, body, sim_slot, sub_id,
                    smsc_ts, recv_ts, takeover_ts, dedup_anchor_ts, smsc_skewed,
                    body_hash, system_sms_id, tg_message_id, is_otp, otp_code, is_deleted
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, 0)
                """.trimIndent()
            )
            stmtInsertJob = db.compileStatement(
                """
                INSERT INTO delivery_jobs(
                    message_id, ref_id, channel, state, priority, attempt_count,
                    parts_total, parts_acked_mask, next_attempt_mono_ms, lease_expires_mono_ms,
                    created_mono_ms, created_wall_ms, expires_at_wall_ms, bytes_sent, latency_ms,
                    last_error, is_fallback
                ) VALUES (?, ?, ?, ?, ?, 0, ?, 0, ?, 0, ?, ?, ?, 0, 0, '', ?)
                """.trimIndent()
            )
            stmtInsertAudit = db.compileStatement(
                """
                INSERT INTO audit_logs(
                    ref_id, ts_ms, sender, preview, sim_slot, channel, state,
                    is_otp, latency_ms, bytes_sent, attempts, error_summary, is_command
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            )
            stmtTrimAudit = db.compileStatement(
                "DELETE FROM audit_logs WHERE id NOT IN (SELECT id FROM audit_logs ORDER BY id DESC LIMIT 100)"
            )
            stmtUpdateJobState = db.compileStatement(
                """
                UPDATE delivery_jobs
                SET state = ?, attempt_count = ?, next_attempt_mono_ms = ?, lease_expires_mono_ms = ?,
                    bytes_sent = ?, latency_ms = ?, last_error = ?
                WHERE id = ?
                """.trimIndent()
            )
            stmtInsertFlight = db.compileStatement(
                "INSERT INTO flight_log(mono_ms, wall_ms, component, transition, code, detail) VALUES (?, ?, ?, ?, ?, ?)"
            )
            stmtTrimFlight = db.compileStatement(
                "DELETE FROM flight_log WHERE id NOT IN (SELECT id FROM flight_log ORDER BY id DESC LIMIT 150)"
            )
            stmtUpsertStat = db.compileStatement(
                "INSERT OR REPLACE INTO stats_counters(k, v, day_key) VALUES (?, ?, ?)"
            )
            stmtUpsertConfig = db.compileStatement(
                "INSERT OR REPLACE INTO config_kv(k, v) VALUES (?, ?)"
            )
            stmtUpdateLease = db.compileStatement(
                "UPDATE delivery_jobs SET state = 'IN_FLIGHT', lease_expires_mono_ms = ? WHERE id = ?"
            )
        }
    }

    fun getConfigSnapshot(): ConfigSnapshot = configSnapshot

    fun refreshConfigFromDisk() {
        val db = readableDatabase
        loadConfigSnapshotLocked(db)
    }

    fun updateConfig(updates: Map<ConfigKey, String>) {
        if (updates.isEmpty()) return
        val db = writableDatabase
        synchronized(writeLock) {
            db.beginTransactionNonExclusive()
            try {
                val stmt = stmtUpsertConfig!!
                for ((k, v) in updates) {
                    stmt.clearBindings()
                    stmt.bindString(1, k.key)
                    stmt.bindString(2, v)
                    stmt.executeInsert()
                }
                flushTelemetryLocked(db)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        loadConfigSnapshotLocked(db)
        // Mirror DE-safe flags
        val snap = configSnapshot
        DeStateStore.setFullShutdown(appContext, snap.isFullShutdown)
        DeStateStore.setPowerMode(appContext, snap.powerMode)
        DeStateStore.setThemeMode(appContext, snap.themeMode)
        DeStateStore.setBfuRelayMode(appContext, snap.bfuRelayMode)
    }

    fun setConfigValue(key: ConfigKey, value: String) {
        updateConfig(mapOf(key to value))
    }

    private fun loadConfigSnapshotLocked(db: SQLiteDatabase) {
        val map = HashMap<String, String>(64)
        db.rawQuery("SELECT k, v FROM config_kv", null).use { c ->
            while (c.moveToNext()) {
                map[c.getString(0)] = c.getString(1)
            }
        }
        configSnapshot = buildSnapshotFromMap(map)
        configLoadedFromDb = true
    }

    private fun buildSnapshotFromMap(m: Map<String, String>): ConfigSnapshot {
        fun b(k: ConfigKey, def: Boolean) = m[k.key]?.toBooleanStrictOrNull() ?: def
        fun i(k: ConfigKey, def: Int) = m[k.key]?.toIntOrNull() ?: def
        fun l(k: ConfigKey, def: Long) = m[k.key]?.toLongOrNull() ?: def
        fun s(k: ConfigKey, def: String) = m[k.key] ?: def

        val powerId = s(ConfigKey.POWER_MODE, PowerMode.ANCHOR.id)
        val themeId = s(ConfigKey.THEME_MODE, AppThemeMode.OBSIDIAN.id)
        val netId = s(ConfigKey.NETWORK_PROFILE, NetworkProfileMode.RECOMMENDED.id)
        val fbTrigId = s(ConfigKey.FALLBACK_TRIGGER, FallbackTrigger.NONE.id)
        val fbChanId = m[ConfigKey.FALLBACK_CHANNEL.key]
        val whAuthId = s(ConfigKey.WEBHOOK_AUTH_TYPE, WebhookAuthType.NONE.id)
        val whFmtId = s(ConfigKey.WEBHOOK_FORMAT, WebhookFormat.STANDARD_JSON.id)
        val pollerId = s(ConfigKey.TG_POLLER_MODE, PollerMode.MODE_1_WATCH.id)
        val delDefId = s(ConfigKey.DEL_DEFAULT_MODE, DeleteDefaultMode.ASK.id)
        val simPrefId = s(ConfigKey.SMS_FWD_SIM_PREF, SmsSimSelection.SIM_1.id)
        val smtpSecId = s(ConfigKey.SMTP_SECURITY, SmtpSecurityMode.IMPLICIT_TLS.id)
        val smtpAuthId = s(ConfigKey.SMTP_AUTH_MODE, SmtpAuthMode.AUTO.id)

        return ConfigSnapshot(
            engineEnabled = b(ConfigKey.ENGINE_ENABLED, true),
            setupCompleted = b(ConfigKey.SETUP_COMPLETED, false),
            deviceTag = s(ConfigKey.DEVICE_TAG, "Relay-01"),
            powerMode = POWER_MODE_BY_ID[powerId] ?: PowerMode.ANCHOR,
            themeMode = THEME_MODE_BY_ID[themeId] ?: AppThemeMode.OBSIDIAN,
            hideFromRecents = b(ConfigKey.HIDE_FROM_RECENTS, false),
            ignoreClass0 = b(ConfigKey.IGNORE_CLASS_0, true),
            autoDeleteEnabled = b(ConfigKey.AUTO_DELETE_ENABLED, false),
            lifecycleNoticesEnabled = b(ConfigKey.LIFECYCLE_NOTICES_ENABLED, true),
            smsLifecycleEnabled = b(ConfigKey.SMS_LIFECYCLE_ENABLED, false),
            networkProfile = NET_PROFILE_BY_ID[netId] ?: NetworkProfileMode.RECOMMENDED,
            force2gSurvival = b(ConfigKey.FORCE_2G_SURVIVAL, false),
            maxRetries = i(ConfigKey.MAX_RETRIES, 6).coerceIn(1, 12),
            globalTtlHours = i(ConfigKey.GLOBAL_TTL_HOURS, 24).coerceIn(1, 168),
            otpTtlMinutes = i(ConfigKey.OTP_TTL_MINUTES, 15).coerceIn(2, 60),
            dedupWindowSec = i(ConfigKey.DEDUP_WINDOW_SEC, 15).coerceIn(5, 120),
            quietHoursEnabled = b(ConfigKey.QUIET_HOURS_ENABLED, false),
            quietStartHour = i(ConfigKey.QUIET_START_HOUR, 23).coerceIn(0, 23),
            quietEndHour = i(ConfigKey.QUIET_END_HOUR, 7).coerceIn(0, 23),
            quietOtpBypass = b(ConfigKey.QUIET_OTP_BYPASS, true),
            otpPinningEnabled = b(ConfigKey.OTP_PINNING_ENABLED, true),
            maskRegex = s(ConfigKey.MASK_REGEX, ""),
            sim1Alias = s(ConfigKey.SIM1_ALIAS, "SIM 1"),
            sim2Alias = s(ConfigKey.SIM2_ALIAS, "SIM 2"),
            bfuRelayMode = b(ConfigKey.BFU_RELAY_MODE, false),
            isFullShutdown = b(ConfigKey.IS_FULL_SHUTDOWN, false),
            deadmanHours = i(ConfigKey.DEADMAN_HOURS, 0),
            pinAutoLockSec = l(ConfigKey.PIN_AUTO_LOCK_SEC, 30L),
            biometricEnabled = b(ConfigKey.BIOMETRIC_ENABLED, true),

            fallbackTrigger = FALLBACK_TRIGGER_BY_ID[fbTrigId] ?: FallbackTrigger.NONE,
            fallbackAfterRetries = i(ConfigKey.FALLBACK_AFTER_RETRIES, 3).coerceIn(1, 6),
            fallbackChannel = if (fbChanId != null) CHANNEL_TYPE_BY_ID[fbChanId] else null,

            webhookEnabled = b(ConfigKey.WEBHOOK_ENABLED, false),
            webhookUrl = s(ConfigKey.WEBHOOK_URL, ""),
            webhookMethod = s(ConfigKey.WEBHOOK_METHOD, "POST"),
            webhookAuthType = WH_AUTH_BY_ID[whAuthId] ?: WebhookAuthType.NONE,
            webhookApiKeyHeader = s(ConfigKey.WEBHOOK_API_KEY_HEADER, "X-API-Key"),
            webhookCustomHeaders = s(ConfigKey.WEBHOOK_CUSTOM_HEADERS, ""),
            webhookFormat = WH_FORMAT_BY_ID[whFmtId] ?: WebhookFormat.STANDARD_JSON,
            webhookHmacEnabled = b(ConfigKey.WEBHOOK_HMAC_ENABLED, false),
            webhookVerified = b(ConfigKey.WEBHOOK_VERIFIED, false),

            tgEnabled = b(ConfigKey.TG_ENABLED, false),
            tgChatId = s(ConfigKey.TG_CHAT_ID, ""),
            tgAdminUserId = s(ConfigKey.TG_ADMIN_USER_ID, ""),
            tgTopicId = i(ConfigKey.TG_TOPIC_ID, 0),
            tgSilent = b(ConfigKey.TG_SILENT, false),
            tgBotUsername = s(ConfigKey.TG_BOT_USERNAME, ""),
            tgActionButtons = b(ConfigKey.TG_ACTION_BUTTONS, true),
            tgVerified = b(ConfigKey.TG_VERIFIED, false),
            tgRemoteEnabled = b(ConfigKey.TG_REMOTE_ENABLED, false),
            tgPollerMode = POLLER_MODE_BY_ID[pollerId] ?: PollerMode.MODE_1_WATCH,
            tgMode1IntervalSec = i(ConfigKey.TG_MODE1_INTERVAL_SEC, 5).coerceIn(3, 60),
            tgMode1DurationSec = i(ConfigKey.TG_MODE1_DURATION_SEC, 120).coerceIn(30, 600),
            tgMode2IntervalSec = i(ConfigKey.TG_MODE2_INTERVAL_SEC, 60).coerceIn(5, 3600),
            tgLowBatThrottle = b(ConfigKey.TG_LOW_BAT_THROTTLE, true),
            tgRequireAuthPin = b(ConfigKey.TG_REQUIRE_AUTH_PIN, false),
            tgCapRead = b(ConfigKey.TG_CAP_READ, true),
            tgCapControl = b(ConfigKey.TG_CAP_CONTROL, true),
            tgCapSendSms = b(ConfigKey.TG_CAP_SEND_SMS, true),
            tgCapDeleteSms = b(ConfigKey.TG_CAP_DELETE_SMS, false),
            tgCapLocation = b(ConfigKey.TG_CAP_LOCATION, true),
            tgCapWriteConfig = b(ConfigKey.TG_CAP_WRITE_CONFIG, false),
            delDefaultMode = DEL_DEFAULT_BY_ID[delDefId] ?: DeleteDefaultMode.ASK,

            smsFwdEnabled = b(ConfigKey.SMS_FWD_ENABLED, false),
            smsFwdTargets = s(ConfigKey.SMS_FWD_TARGETS, ""),
            smsFwdSimPref = SIM_SEL_BY_ID[simPrefId] ?: SmsSimSelection.SIM_1,
            smsFwdFailoverAltSim = b(ConfigKey.SMS_FWD_FAILOVER_ALT_SIM, true),
            smsFwdVerified = b(ConfigKey.SMS_FWD_VERIFIED, false),

            smtpEnabled = b(ConfigKey.SMTP_ENABLED, false),
            smtpHost = s(ConfigKey.SMTP_HOST, ""),
            smtpPort = i(ConfigKey.SMTP_PORT, 465),
            smtpSecurity = SMTP_SEC_BY_ID[smtpSecId] ?: SmtpSecurityMode.IMPLICIT_TLS,
            smtpAuthMode = SMTP_AUTH_BY_ID[smtpAuthId] ?: SmtpAuthMode.AUTO,
            smtpUsername = s(ConfigKey.SMTP_USERNAME, ""),
            smtpFromAddress = s(ConfigKey.SMTP_FROM_ADDRESS, ""),
            smtpToAddresses = s(ConfigKey.SMTP_TO_ADDRESSES, ""),
            smtpVerified = b(ConfigKey.SMTP_VERIFIED, false),

            routingRules = parseRules(m[ConfigKey.ROUTING_RULES_JSON.key]),
            pausedUntilWallMs = l(ConfigKey.PAUSED_UNTIL_WALL_MS, 0L)
        )
    }

    fun saveRoutingRules(rules: List<RoutingRule>) {
        val arr = JSONArray()
        for (r in rules) {
            val obj = JSONObject().apply {
                put("id", r.id)
                put("name", r.name)
                put("enabled", r.enabled)
                put("senderFilter", r.senderFilter)
                put("keywordFilter", r.keywordFilter)
                put("simFilter", r.simFilter)
                put("targets", JSONArray(r.targetChannels.map { it.id }))
                if (r.priorityOverride != null) put("priorityOverride", r.priorityOverride)
                put("quietHoursBypassOtp", r.quietHoursBypassOtp)
                put("maskRegex", r.maskRegex)
            }
            arr.put(obj)
        }
        setConfigValue(ConfigKey.ROUTING_RULES_JSON, arr.toString())
    }

    private fun parseRules(raw: String?): List<RoutingRule> {
        if (raw.isNullOrBlank()) return ConfigSnapshot.defaultRules()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<RoutingRule>(arr.length())
            for (idx in 0 until arr.length()) {
                val obj = arr.getJSONObject(idx)
                val tArr = obj.optJSONArray("targets")
                val targets = LinkedHashSet<ChannelType>()
                if (tArr != null) {
                    for (j in 0 until tArr.length()) {
                        val tid = tArr.optString(j)
                        CHANNEL_TYPE_BY_ID[tid]?.let { targets.add(it) }
                    }
                }
                val pOver = if (obj.has("priorityOverride") && !obj.isNull("priorityOverride")) {
                    obj.optInt("priorityOverride")
                } else null
                list.add(
                    RoutingRule(
                        id = obj.optString("id", "rule_$idx"),
                        name = obj.optString("name", "Rule ${idx + 1}"),
                        enabled = obj.optBoolean("enabled", true),
                        senderFilter = obj.optString("senderFilter", "*"),
                        keywordFilter = obj.optString("keywordFilter", ""),
                        simFilter = obj.optInt("simFilter", 0),
                        targetChannels = targets,
                        priorityOverride = pOver,
                        quietHoursBypassOtp = obj.optBoolean("quietHoursBypassOtp", true),
                        maskRegex = obj.optString("maskRegex", "")
                    )
                )
            }
            if (list.isEmpty()) ConfigSnapshot.defaultRules() else list
        } catch (_: Throwable) {
            ConfigSnapshot.defaultRules()
        }
    }

    data class CaptureCommitResult(
        val deduplicated: Boolean,
        val message: InboundMessage?,
        val jobs: List<DeliveryJob>
    )

    /**
     * Single-commit capture: BEGIN IMMEDIATE ... COMMIT wrapping:
     * 1) Rolling +/- dedupWindowSec check on (body_hash, sim_slot, dedup_anchor_ts)
     * 2) inbound_messages insert
     * 3) delivery_jobs fan-out
     * 4) 100-entry audit_logs insert & ring trim
     */
    fun commitCapturedSms(
        sender: String,
        normalizedSender: String,
        body: String,
        simSlot: Int,
        subId: Int,
        smscTs: Long,
        recvTs: Long,
        takeoverTs: Long,
        dedupAnchorTs: Long,
        smscSkewed: Boolean,
        bodyHash: String,
        systemSmsId: Long,
        isOtp: Boolean,
        otpCode: String?,
        channels: Set<ChannelType>,
        priority: Int,
        ttlMs: Long,
        dedupWindowSec: Int
    ): CaptureCommitResult {
        val db = writableDatabase
        return synchronized(writeLock) { runWithDiskFullRecovery(db) {
            db.beginTransactionNonExclusive() // BEGIN IMMEDIATE in WAL mode so readers stay lock-free
            try {
                val windowMs = dedupWindowSec * 1000L
                val minTs = dedupAnchorTs - windowMs
                val maxTs = dedupAnchorTs + windowMs
                db.rawQuery(
                    "SELECT id FROM inbound_messages WHERE body_hash = ? AND sim_slot = ? AND dedup_anchor_ts BETWEEN ? AND ? LIMIT 1",
                    arrayOf(bodyHash, simSlot.toString(), minTs.toString(), maxTs.toString())
                ).use { cur ->
                    if (cur.moveToFirst()) {
                        db.setTransactionSuccessful()
                        return@runWithDiskFullRecovery CaptureCommitResult(true, null, emptyList())
                    }
                }

                val nextRef = nextRefIdSeq.incrementAndGet().coerceAtLeast(1L)
                val nowMono = SystemClock.elapsedRealtime()
                val expiresWall = recvTs + ttlMs

                val insMsg = stmtInsertInbound!!
                insMsg.clearBindings()
                insMsg.bindLong(1, nextRef)
                insMsg.bindString(2, sender)
                insMsg.bindString(3, normalizedSender)
                insMsg.bindString(4, body)
                insMsg.bindLong(5, simSlot.toLong())
                insMsg.bindLong(6, subId.toLong())
                insMsg.bindLong(7, smscTs)
                insMsg.bindLong(8, recvTs)
                insMsg.bindLong(9, takeoverTs)
                insMsg.bindLong(10, dedupAnchorTs)
                insMsg.bindLong(11, if (smscSkewed) 1L else 0L)
                insMsg.bindString(12, bodyHash)
                insMsg.bindLong(13, systemSmsId)
                insMsg.bindLong(14, if (isOtp) 1L else 0L)
                if (otpCode != null) insMsg.bindString(15, otpCode) else insMsg.bindNull(15)
                val messageId = insMsg.executeInsert()

                val createdJobs = ArrayList<DeliveryJob>(channels.size)
                val insJob = stmtInsertJob!!
                for (ch in channels) {
                    insJob.clearBindings()
                    insJob.bindLong(1, messageId)
                    insJob.bindLong(2, nextRef)
                    insJob.bindString(3, ch.id)
                    insJob.bindString(4, JobState.QUEUED.code)
                    insJob.bindLong(5, priority.toLong())
                    insJob.bindLong(6, 1L)
                    insJob.bindLong(7, nowMono)
                    insJob.bindLong(8, nowMono)
                    insJob.bindLong(9, recvTs)
                    insJob.bindLong(10, expiresWall)
                    insJob.bindLong(11, 0L)
                    val jobId = insJob.executeInsert()
                    createdJobs.add(
                        DeliveryJob(
                            id = jobId,
                            messageId = messageId,
                            refId = nextRef,
                            channel = ch,
                            state = JobState.QUEUED,
                            priority = priority,
                            attemptCount = 0,
                            partsTotal = 1,
                            partsAckedMask = 0,
                            nextAttemptMonoMs = nowMono,
                            leaseExpiresMonoMs = 0L,
                            createdMonoMs = nowMono,
                            createdWallMs = recvTs,
                            expiresAtWallMs = expiresWall,
                            bytesSent = 0L,
                            latencyMs = 0L,
                            lastError = "",
                            isFallback = false
                        )
                    )
                }

                // Append audit log & trim to 100 entries inside same commit
                val preview = body.replace('\n', ' ').take(96)
                val channelSummary = if (channels.isEmpty()) "none" else channels.joinToString(",") { it.label }
                val stateCode = if (channels.isEmpty()) JobState.SENT.code else JobState.QUEUED.code
                val insAudit = stmtInsertAudit!!
                insAudit.clearBindings()
                insAudit.bindLong(1, nextRef)
                insAudit.bindLong(2, recvTs)
                insAudit.bindString(3, sender)
                insAudit.bindString(4, preview)
                insAudit.bindLong(5, simSlot.toLong())
                insAudit.bindString(6, channelSummary)
                insAudit.bindString(7, stateCode)
                insAudit.bindLong(8, if (isOtp) 1L else 0L)
                insAudit.bindLong(9, 0L)
                insAudit.bindLong(10, 0L)
                insAudit.bindLong(11, 0L)
                insAudit.bindString(12, "")
                insAudit.bindLong(13, 0L)
                insAudit.executeInsert()
                stmtTrimAudit!!.executeUpdateDelete()

                flushTelemetryLocked(db)
                db.setTransactionSuccessful()

                val inbound = InboundMessage(
                    id = messageId,
                    refId = nextRef,
                    sender = sender,
                    normalizedSender = normalizedSender,
                    body = body,
                    simSlot = simSlot,
                    subId = subId,
                    smscTimestampMs = smscTs,
                    receivedTimestampMs = recvTs,
                    takeoverTimestampMs = takeoverTs,
                    dedupAnchorTs = dedupAnchorTs,
                    smscSkewed = smscSkewed,
                    bodyHash = bodyHash,
                    systemSmsId = systemSmsId,
                    tgMessageId = 0L,
                    isOtp = isOtp,
                    otpCode = otpCode,
                    isDeleted = false
                )
                CaptureCommitResult(false, inbound, createdJobs)
            } finally {
                db.endTransaction()
            }
        } }
    }

    private fun computeNextRefIdLocked(db: SQLiteDatabase): Long {
        db.rawQuery("SELECT COALESCE(MAX(ref_id), 0) + 1 FROM inbound_messages", null).use { c ->
            return if (c.moveToFirst()) c.getLong(0).coerceAtLeast(1L) else 1L
        }
    }

    fun claimDueJobs(limit: Int = 20, freezeTtlExpiration: Boolean = false): List<Pair<DeliveryJob, InboundMessage>> {
        val db = writableDatabase
        val nowMono = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        val out = ArrayList<Pair<DeliveryJob, InboundMessage>>(limit)
        synchronized(writeLock) {
            db.beginTransactionNonExclusive()
            try {
                // Expire past TTL first unless RTC clock skew is currently flagged
                if (!freezeTtlExpiration) {
                    db.execSQL(
                        "UPDATE delivery_jobs SET state = ? WHERE state IN (?, ?) AND expires_at_wall_ms <= ?",
                        arrayOf(JobState.EXPIRED.code, JobState.QUEUED.code, JobState.RETRY_WAIT.code, nowWall.toString())
                    )
                }
                // Select P0 (LIFO created_mono_ms DESC), P1/P2 (FIFO created_mono_ms ASC)
                val sql = """
                    SELECT j.id, j.message_id, j.ref_id, j.channel, j.state, j.priority,
                           j.attempt_count, j.parts_total, j.parts_acked_mask,
                           j.next_attempt_mono_ms, j.lease_expires_mono_ms, j.created_mono_ms,
                           j.created_wall_ms, j.expires_at_wall_ms, j.bytes_sent, j.latency_ms,
                           j.last_error, j.is_fallback,
                           m.sender, m.normalized_sender, m.body, m.sim_slot, m.sub_id,
                           m.smsc_ts, m.recv_ts, m.takeover_ts, m.dedup_anchor_ts, m.smsc_skewed,
                           m.body_hash, m.system_sms_id, m.tg_message_id, m.is_otp, m.otp_code, m.is_deleted
                    FROM delivery_jobs j
                    JOIN inbound_messages m ON m.id = j.message_id
                    WHERE j.state IN ('QUEUED', 'RETRY_WAIT')
                      AND j.next_attempt_mono_ms <= ?
                    ORDER BY j.priority ASC,
                             CASE WHEN j.priority = 0 THEN -j.created_mono_ms ELSE j.created_mono_ms END ASC
                    LIMIT ?
                """.trimIndent()
                val leaseUntil = nowMono + 45_000L
                db.rawQuery(sql, arrayOf(nowMono.toString(), limit.toString())).use { c ->
                    while (c.moveToNext()) {
                        val job = readJob(c, 0)
                        val msg = readInbound(c, 18, job.messageId, job.refId)
                        out.add(job to msg)
                    }
                }
                if (out.isNotEmpty()) {
                    val leaseStmt = stmtUpdateLease!!
                    for ((job, _) in out) {
                        leaseStmt.clearBindings()
                        leaseStmt.bindLong(1, leaseUntil)
                        leaseStmt.bindLong(2, job.id)
                        leaseStmt.executeUpdateDelete()
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return out
    }

    fun releaseClaimedJobsToQueued(jobIds: List<Long>) {
        if (jobIds.isEmpty()) return
        val db = writableDatabase
        val nowMono = SystemClock.elapsedRealtime()
        db.beginTransactionNonExclusive()
        try {
            val stmt = db.compileStatement(
                "UPDATE delivery_jobs SET state = 'QUEUED', lease_expires_mono_ms = 0, next_attempt_mono_ms = ? WHERE id = ? AND state = 'IN_FLIGHT'"
            )
            try {
                for (id in jobIds) {
                    stmt.clearBindings()
                    stmt.bindLong(1, nowMono)
                    stmt.bindLong(2, id)
                    stmt.executeUpdateDelete()
                }
            } finally {
                stmt.close()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun reapExpiredLeases(): Int {
        val db = writableDatabase
        val nowMono = SystemClock.elapsedRealtime()
        var count = 0
        db.beginTransactionNonExclusive()
        try {
            val stmt = db.compileStatement(
                "UPDATE delivery_jobs SET state = 'RETRY_WAIT', lease_expires_mono_ms = 0, next_attempt_mono_ms = ? WHERE state = 'IN_FLIGHT' AND lease_expires_mono_ms > 0 AND (lease_expires_mono_ms <= ? OR lease_expires_mono_ms > ?)"
            )
            try {
                stmt.bindLong(1, nowMono)
                stmt.bindLong(2, nowMono)
                stmt.bindLong(3, nowMono + 120_000L)
                count = stmt.executeUpdateDelete()
            } finally {
                stmt.close()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return count
    }

    fun updateJobAfterAttempt(
        jobId: Long,
        refId: Long,
        channel: ChannelType,
        newState: JobState,
        attemptCount: Int,
        nextAttemptMonoMs: Long,
        bytesSent: Long,
        latencyMs: Long,
        lastError: String,
        externalMsgId: Long = 0L,
        preventDowngradeFromSent: Boolean = false
    ) {
        val db = writableDatabase
        synchronized(writeLock) {
            db.beginTransactionNonExclusive()
            try {
            if (preventDowngradeFromSent && newState != JobState.SENT) {
                db.rawQuery("SELECT state FROM delivery_jobs WHERE id = ?", arrayOf(jobId.toString())).use { c ->
                    if (c.moveToFirst() && c.getString(0) == JobState.SENT.code) {
                        db.setTransactionSuccessful()
                        return
                    }
                }
            }
            val stmt = stmtUpdateJobState!!
            stmt.clearBindings()
            stmt.bindString(1, newState.code)
            stmt.bindLong(2, attemptCount.toLong())
            stmt.bindLong(3, nextAttemptMonoMs)
            stmt.bindLong(4, 0L)
            stmt.bindLong(5, bytesSent)
            stmt.bindLong(6, latencyMs)
            stmt.bindString(7, lastError.take(200))
            stmt.bindLong(8, jobId)
            stmt.executeUpdateDelete()

            if (externalMsgId > 0L && channel == ChannelType.TELEGRAM) {
                db.execSQL(
                    "UPDATE inbound_messages SET tg_message_id = ? WHERE ref_id = ?",
                    arrayOf(externalMsgId.toString(), refId.toString())
                )
            }

            // Update corresponding audit_log using aggregate state across all channels for this refId
            syncAuditAggregateStateLocked(
                db = db,
                refId = refId,
                fallbackState = newState,
                latencyMs = latencyMs,
                bytesSentDelta = bytesSent,
                attempts = attemptCount,
                fallbackError = lastError.take(120)
            )
            flushTelemetryLocked(db)
            db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    /**
     * Marks a single-part SMS job SENT on SMS_SENT OK without clobbering existing
     * attempt_count, latency_ms, or bytes_sent recorded during dispatch.
     */
    fun markSinglePartSmsSent(jobId: Long, refId: Long) {
        val db = writableDatabase
        synchronized(writeLock) {
            db.beginTransactionNonExclusive()
            try {
                db.execSQL(
                    "UPDATE delivery_jobs SET state = 'SENT', lease_expires_mono_ms = 0, last_error = '' WHERE id = ?",
                    arrayOf(jobId.toString())
                )
                if (refId > 0L) {
                    syncAuditAggregateStateLocked(
                        db = db,
                        refId = refId,
                        fallbackState = JobState.SENT,
                        latencyMs = -1L,
                        bytesSentDelta = 0L,
                        attempts = -1,
                        fallbackError = ""
                    )
                }
                flushTelemetryLocked(db)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun syncAuditAggregateStateLocked(
        db: SQLiteDatabase,
        refId: Long,
        fallbackState: JobState,
        latencyMs: Long,
        bytesSentDelta: Long,
        attempts: Int,
        fallbackError: String
    ) {
        var worstRank = -1
        var aggState = fallbackState
        var aggErr = fallbackError
        var totalJobs = 0
        var sentJobs = 0
        db.rawQuery("SELECT state, last_error FROM delivery_jobs WHERE ref_id = ?", arrayOf(refId.toString())).use { c ->
            while (c.moveToNext()) {
                totalJobs++
                val stCode = c.getString(0)
                val err = c.getString(1) ?: ""
                val st = JOB_STATE_BY_CODE[stCode] ?: JobState.QUEUED
                if (st == JobState.SENT) sentJobs++
                val rank = when (st) {
                    JobState.SENT -> 0
                    JobState.IN_FLIGHT -> 1
                    JobState.QUEUED -> 2
                    JobState.RETRY_WAIT -> 3
                    JobState.EXPIRED -> 4
                    JobState.PERMANENT_FAIL -> 5
                }
                if (rank > worstRank) {
                    worstRank = rank
                    aggState = st
                    aggErr = if (st == JobState.SENT) "" else err.take(120)
                } else if (rank == worstRank && aggErr.isEmpty() && err.isNotEmpty() && st != JobState.SENT) {
                    aggErr = err.take(120)
                }
            }
        }
        if (totalJobs > 0 && sentJobs == totalJobs) {
            aggState = JobState.SENT
            aggErr = ""
        }
        if (latencyMs >= 0L && attempts >= 0) {
            db.execSQL(
                "UPDATE audit_logs SET state = ?, latency_ms = ?, bytes_sent = bytes_sent + ?, attempts = ?, error_summary = ? WHERE ref_id = ? AND is_command = 0",
                arrayOf(aggState.code, latencyMs.toString(), bytesSentDelta.toString(), attempts.toString(), aggErr, refId.toString())
            )
        } else {
            db.execSQL(
                "UPDATE audit_logs SET state = ?, error_summary = ? WHERE ref_id = ? AND is_command = 0",
                arrayOf(aggState.code, aggErr, refId.toString())
            )
        }
    }

    /**
     * Records a failed single-part SMS_SENT callback while respecting existing attempt_count
     * and maxRetries so persistent carrier errors eventually reach PERMANENT_FAIL.
     */
    fun recordSinglePartSmsFailure(
        jobId: Long,
        refId: Long,
        errCode: Int,
        nextRetryMonoMs: Long,
        maxRetries: Int
    ): JobState {
        val db = writableDatabase
        var resultingState = JobState.RETRY_WAIT
        synchronized(writeLock) {
            db.beginTransactionNonExclusive()
            try {
            var currentAttempts = 0
            var currentState = ""
            db.rawQuery("SELECT attempt_count, state FROM delivery_jobs WHERE id = ?", arrayOf(jobId.toString())).use { c ->
                if (c.moveToFirst()) {
                    currentAttempts = c.getInt(0)
                    currentState = c.getString(1)
                }
            }
            if (currentState == JobState.SENT.code) {
                db.setTransactionSuccessful()
                return JobState.SENT
            }
            val nextAttempts = (currentAttempts + 1).coerceAtLeast(1)
            val terminal = nextAttempts >= maxRetries
            resultingState = if (terminal) JobState.PERMANENT_FAIL else JobState.RETRY_WAIT
            val errMsg = "SmsManager result=$errCode"
            val stmt = stmtUpdateJobState!!
            stmt.clearBindings()
            stmt.bindString(1, resultingState.code)
            stmt.bindLong(2, nextAttempts.toLong())
            stmt.bindLong(3, if (terminal) 0L else nextRetryMonoMs)
            stmt.bindLong(4, 0L)
            stmt.bindLong(5, 0L)
            stmt.bindLong(6, 0L)
            stmt.bindString(7, errMsg)
            stmt.bindLong(8, jobId)
            stmt.executeUpdateDelete()

            if (refId > 0L) {
                syncAuditAggregateStateLocked(
                    db = db,
                    refId = refId,
                    fallbackState = resultingState,
                    latencyMs = 0L,
                    bytesSentDelta = 0L,
                    attempts = nextAttempts,
                    fallbackError = errMsg
                )
            }
            if (terminal) {
                pendingFailCount.incrementAndGet()
            }
            flushTelemetryLocked(db)
            db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return resultingState
    }

    fun enqueueFallbackJob(
        sourceJob: DeliveryJob,
        fallbackChannel: ChannelType
    ) {
        val db = writableDatabase
        val nowMono = SystemClock.elapsedRealtime()
        synchronized(writeLock) {
            db.beginTransactionNonExclusive()
            try {
                val insJob = stmtInsertJob!!
                insJob.clearBindings()
                insJob.bindLong(1, sourceJob.messageId)
                insJob.bindLong(2, sourceJob.refId)
                insJob.bindString(3, fallbackChannel.id)
                insJob.bindString(4, JobState.QUEUED.code)
                insJob.bindLong(5, sourceJob.priority.toLong())
                insJob.bindLong(6, 1L)
                insJob.bindLong(7, nowMono)
                insJob.bindLong(8, nowMono)
                insJob.bindLong(9, sourceJob.createdWallMs)
                insJob.bindLong(10, sourceJob.expiresAtWallMs)
                insJob.bindLong(11, 1L)
                insJob.executeInsert()
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    fun getJobRefId(jobId: Long): Long {
        val db = readableDatabase
        db.rawQuery("SELECT ref_id FROM delivery_jobs WHERE id = ?", arrayOf(jobId.toString())).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }

    fun updateSmsPartsMask(jobId: Long, partsTotal: Int, partIndex: Int, deliveredSuccess: Boolean): Boolean {
        val db = writableDatabase
        val nowMono = SystemClock.elapsedRealtime()
        var allAcked = false
        synchronized(writeLock) {
            db.beginTransactionNonExclusive()
            try {
                var currentMask = 0
                var refId = 0L
                var currentState = ""
                db.rawQuery("SELECT parts_acked_mask, ref_id, state FROM delivery_jobs WHERE id = ?", arrayOf(jobId.toString())).use { c ->
                    if (c.moveToFirst()) {
                        currentMask = c.getInt(0)
                        refId = c.getLong(1)
                        currentState = c.getString(2)
                    }
                }
                if (currentState == JobState.SENT.code) {
                    db.setTransactionSuccessful()
                    return true
                }
                val bit = 1 shl partIndex.coerceIn(0, 30)
                val nextMask = if (deliveredSuccess) (currentMask or bit) else currentMask
                val expectedFullMask = if (partsTotal >= 31) Int.MAX_VALUE else ((1 shl partsTotal) - 1)
                allAcked = deliveredSuccess && (nextMask and expectedFullMask) == expectedFullMask
                if (allAcked) {
                    db.execSQL(
                        "UPDATE delivery_jobs SET parts_total = ?, parts_acked_mask = ?, state = ? WHERE id = ?",
                        arrayOf(partsTotal.toString(), nextMask.toString(), JobState.SENT.code, jobId.toString())
                    )
                    if (refId > 0L) {
                        syncAuditAggregateStateLocked(
                            db = db,
                            refId = refId,
                            fallbackState = JobState.SENT,
                            latencyMs = -1L,
                            bytesSentDelta = 0L,
                            attempts = -1,
                            fallbackError = ""
                        )
                    }
                } else if (!deliveredSuccess) {
                    db.execSQL(
                        "UPDATE delivery_jobs SET parts_total = ?, parts_acked_mask = ?, state = ?, next_attempt_mono_ms = ? WHERE id = ?",
                        arrayOf(partsTotal.toString(), nextMask.toString(), JobState.RETRY_WAIT.code, (nowMono + 10_000L).toString(), jobId.toString())
                    )
                } else {
                    // Partial ACK succeeded; keep existing state while remaining parts finish
                    db.execSQL(
                        "UPDATE delivery_jobs SET parts_total = ?, parts_acked_mask = ? WHERE id = ?",
                        arrayOf(partsTotal.toString(), nextMask.toString(), jobId.toString())
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return allAcked
    }

    fun areAllJobsTerminalSentForRef(refId: Long): Boolean {
        val db = readableDatabase
        db.rawQuery(
            "SELECT COUNT(*), COALESCE(SUM(CASE WHEN state = 'SENT' THEN 1 ELSE 0 END), 0) FROM delivery_jobs WHERE ref_id = ?",
            arrayOf(refId.toString())
        ).use { c ->
            if (!c.moveToFirst()) return false
            val total = c.getLong(0)
            val sent = c.getLong(1)
            return total > 0L && sent == total
        }
    }

    fun wipeLocalMessageBody(refId: Long) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            db.execSQL("UPDATE inbound_messages SET body = '[deleted]', otp_code = NULL, is_deleted = 1 WHERE ref_id = ?", arrayOf(refId.toString()))
            db.execSQL("UPDATE delivery_jobs SET state = 'EXPIRED', lease_expires_mono_ms = 0, last_error = 'Deleted locally' WHERE ref_id = ? AND state IN ('QUEUED', 'RETRY_WAIT')", arrayOf(refId.toString()))
            db.execSQL("UPDATE audit_logs SET preview = '[auto-deleted]' WHERE ref_id = ?", arrayOf(refId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun appendCommandAudit(refId: Long, label: String, detail: String, success: Boolean) {
        val db = writableDatabase
        synchronized(writeLock) {
            db.beginTransactionNonExclusive()
            try {
                val insAudit = stmtInsertAudit!!
                insAudit.clearBindings()
                insAudit.bindLong(1, refId)
                insAudit.bindLong(2, System.currentTimeMillis())
                insAudit.bindString(3, "Telegram CMD")
                insAudit.bindString(4, "$label: $detail".take(100))
                insAudit.bindLong(5, 0L)
                insAudit.bindString(6, "Remote")
                insAudit.bindString(7, if (success) JobState.SENT.code else JobState.PERMANENT_FAIL.code)
                insAudit.bindLong(8, 0L)
                insAudit.bindLong(9, 0L)
                insAudit.bindLong(10, 0L)
                insAudit.bindLong(11, 1L)
                insAudit.bindString(12, if (success) "" else detail.take(100))
                insAudit.bindLong(13, 1L)
                insAudit.executeInsert()
                stmtTrimAudit!!.executeUpdateDelete()
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    fun enqueueRetryForFailedJobs(): Int {
        val db = writableDatabase
        val nowMono = SystemClock.elapsedRealtime()
        val minTtlWall = System.currentTimeMillis() + 15 * 60_000L
        var count = 0
        db.beginTransactionNonExclusive()
        try {
            val stmt = db.compileStatement(
                "UPDATE delivery_jobs SET state = 'QUEUED', attempt_count = 0, next_attempt_mono_ms = ?, expires_at_wall_ms = CASE WHEN expires_at_wall_ms < ? THEN ? ELSE expires_at_wall_ms END, last_error = '' WHERE state IN ('RETRY_WAIT', 'PERMANENT_FAIL')"
            )
            try {
                stmt.bindLong(1, nowMono)
                stmt.bindLong(2, minTtlWall)
                stmt.bindLong(3, minTtlWall)
                count = stmt.executeUpdateDelete()
            } finally {
                stmt.close()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return count
    }

    fun retrySingleRef(refId: Long): Int {
        val db = writableDatabase
        val nowMono = SystemClock.elapsedRealtime()
        val minTtlWall = System.currentTimeMillis() + 15 * 60_000L
        var count = 0
        db.beginTransactionNonExclusive()
        try {
            val stmt = db.compileStatement(
                "UPDATE delivery_jobs SET state = 'QUEUED', attempt_count = 0, next_attempt_mono_ms = ?, expires_at_wall_ms = CASE WHEN expires_at_wall_ms < ? THEN ? ELSE expires_at_wall_ms END, last_error = '' WHERE ref_id = ? AND state != 'SENT'"
            )
            try {
                stmt.bindLong(1, nowMono)
                stmt.bindLong(2, minTtlWall)
                stmt.bindLong(3, minTtlWall)
                stmt.bindLong(4, refId)
                count = stmt.executeUpdateDelete()
            } finally {
                stmt.close()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return count
    }

    fun purgeFailedJobs(): Int {
        val db = writableDatabase
        var count = 0
        db.beginTransactionNonExclusive()
        try {
            val stmt = db.compileStatement("DELETE FROM delivery_jobs WHERE state IN ('PERMANENT_FAIL', 'EXPIRED')")
            try {
                count = stmt.executeUpdateDelete()
            } finally {
                stmt.close()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return count
    }

    fun countPendingJobs(): Long {
        val db = readableDatabase
        db.rawQuery("SELECT COUNT(*) FROM delivery_jobs WHERE state IN ('QUEUED', 'RETRY_WAIT', 'IN_FLIGHT')", null).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }

    fun hasPendingP0(): Boolean {
        val db = readableDatabase
        db.rawQuery("SELECT 1 FROM delivery_jobs WHERE state IN ('QUEUED', 'RETRY_WAIT') AND priority = 0 LIMIT 1", null).use { c ->
            return c.moveToFirst()
        }
    }

    fun getAuditLogs(limit: Int = 100): List<AuditLogEntry> {
        val db = readableDatabase
        val list = ArrayList<AuditLogEntry>(limit.coerceAtMost(100))
        db.rawQuery(
            "SELECT id, ref_id, ts_ms, sender, preview, sim_slot, channel, state, is_otp, latency_ms, bytes_sent, attempts, error_summary, is_command FROM audit_logs ORDER BY id DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 100).toString())
        ).use { c ->
            while (c.moveToNext()) {
                val stateStr = c.getString(7)
                list.add(
                    AuditLogEntry(
                        id = c.getLong(0),
                        refId = c.getLong(1),
                        timestampMs = c.getLong(2),
                        sender = c.getString(3),
                        preview = c.getString(4),
                        simSlot = c.getInt(5),
                        channel = c.getString(6),
                        state = JOB_STATE_BY_CODE[stateStr] ?: JobState.QUEUED,
                        isOtp = c.getInt(8) == 1,
                        latencyMs = c.getLong(9),
                        bytesSent = c.getLong(10),
                        attempts = c.getInt(11),
                        errorSummary = c.getString(12),
                        isCommand = c.getInt(13) == 1
                    )
                )
            }
        }
        return list
    }

    /**
     * Stateless keyset pagination for streaming large exports without holding a Cursor across network I/O.
     */
    fun getMessagesKeysetBatch(beforeId: Long, limit: Int = 100): List<InboundMessage> {
        val db = readableDatabase
        val list = ArrayList<InboundMessage>(limit)
        val sql = if (beforeId <= 0L) {
            """
            SELECT id, ref_id, sender, normalized_sender, body, sim_slot, sub_id,
                   smsc_ts, recv_ts, takeover_ts, dedup_anchor_ts, smsc_skewed,
                   body_hash, system_sms_id, tg_message_id, is_otp, otp_code, is_deleted
            FROM inbound_messages
            WHERE is_deleted = 0
            ORDER BY id DESC LIMIT ?
            """.trimIndent()
        } else {
            """
            SELECT id, ref_id, sender, normalized_sender, body, sim_slot, sub_id,
                   smsc_ts, recv_ts, takeover_ts, dedup_anchor_ts, smsc_skewed,
                   body_hash, system_sms_id, tg_message_id, is_otp, otp_code, is_deleted
            FROM inbound_messages
            WHERE is_deleted = 0 AND id < ?
            ORDER BY id DESC LIMIT ?
            """.trimIndent()
        }
        val args = if (beforeId <= 0L) arrayOf(limit.toString()) else arrayOf(beforeId.toString(), limit.toString())
        db.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val refId = c.getLong(1)
                list.add(readInbound(c, 2, id, refId))
            }
        }
        return list
    }

    fun getInboundByRefId(refId: Long): InboundMessage? {
        val db = readableDatabase
        db.rawQuery(
            """
            SELECT id, ref_id, sender, normalized_sender, body, sim_slot, sub_id,
                   smsc_ts, recv_ts, takeover_ts, dedup_anchor_ts, smsc_skewed,
                   body_hash, system_sms_id, tg_message_id, is_otp, otp_code, is_deleted
            FROM inbound_messages WHERE ref_id = ? LIMIT 1
            """.trimIndent(),
            arrayOf(refId.toString())
        ).use { c ->
            if (!c.moveToFirst()) return null
            return readInbound(c, 2, c.getLong(0), c.getLong(1))
        }
    }

    fun getInboundByTgMessageId(tgMsgId: Long): InboundMessage? {
        val db = readableDatabase
        db.rawQuery(
            """
            SELECT id, ref_id, sender, normalized_sender, body, sim_slot, sub_id,
                   smsc_ts, recv_ts, takeover_ts, dedup_anchor_ts, smsc_skewed,
                   body_hash, system_sms_id, tg_message_id, is_otp, otp_code, is_deleted
            FROM inbound_messages WHERE tg_message_id = ? LIMIT 1
            """.trimIndent(),
            arrayOf(tgMsgId.toString())
        ).use { c ->
            if (!c.moveToFirst()) return null
            return readInbound(c, 2, c.getLong(0), c.getLong(1))
        }
    }

    fun deleteMessagesByWindow(cutoffMs: Long): List<InboundMessage> {
        val db = writableDatabase
        val removed = ArrayList<InboundMessage>()
        db.beginTransactionNonExclusive()
        try {
            db.rawQuery(
                """
                SELECT id, ref_id, sender, normalized_sender, body, sim_slot, sub_id,
                       smsc_ts, recv_ts, takeover_ts, dedup_anchor_ts, smsc_skewed,
                       body_hash, system_sms_id, tg_message_id, is_otp, otp_code, is_deleted
                FROM inbound_messages WHERE is_deleted = 0 AND recv_ts >= ?
                """.trimIndent(),
                arrayOf(cutoffMs.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    removed.add(readInbound(c, 2, c.getLong(0), c.getLong(1)))
                }
            }
            if (removed.isNotEmpty()) {
                val cutoffStr = cutoffMs.toString()
                db.execSQL(
                    "UPDATE delivery_jobs SET state = 'EXPIRED', lease_expires_mono_ms = 0, last_error = 'Deleted locally' WHERE state IN ('QUEUED', 'RETRY_WAIT') AND ref_id IN (SELECT ref_id FROM inbound_messages WHERE is_deleted = 0 AND recv_ts >= ?)",
                    arrayOf(cutoffStr)
                )
                db.execSQL("UPDATE inbound_messages SET body = '[deleted]', otp_code = NULL, is_deleted = 1 WHERE is_deleted = 0 AND recv_ts >= ?", arrayOf(cutoffStr))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return removed
    }

    fun deleteLatestMessagesCount(count: Int, maxRecvTs: Long): List<InboundMessage> {
        val db = writableDatabase
        val removed = ArrayList<InboundMessage>(count)
        db.beginTransactionNonExclusive()
        try {
            db.rawQuery(
                """
                SELECT id, ref_id, sender, normalized_sender, body, sim_slot, sub_id,
                       smsc_ts, recv_ts, takeover_ts, dedup_anchor_ts, smsc_skewed,
                       body_hash, system_sms_id, tg_message_id, is_otp, otp_code, is_deleted
                FROM inbound_messages WHERE is_deleted = 0 AND recv_ts <= ?
                ORDER BY id DESC LIMIT ?
                """.trimIndent(),
                arrayOf(maxRecvTs.toString(), count.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    removed.add(readInbound(c, 2, c.getLong(0), c.getLong(1)))
                }
            }
            for (m in removed) {
                db.execSQL("UPDATE inbound_messages SET body = '[deleted]', otp_code = NULL, is_deleted = 1 WHERE id = ?", arrayOf(m.id.toString()))
                db.execSQL(
                    "UPDATE delivery_jobs SET state = 'EXPIRED', lease_expires_mono_ms = 0, last_error = 'Deleted locally' WHERE ref_id = ? AND state IN ('QUEUED', 'RETRY_WAIT')",
                    arrayOf(m.refId.toString())
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return removed
    }

    fun deleteSingleMessageByRef(refId: Long): InboundMessage? {
        val m = getInboundByRefId(refId) ?: return null
        wipeLocalMessageBody(refId)
        return m
    }

    fun deleteAllMessagesOnly(): Int {
        val db = writableDatabase
        var affected = 0
        db.beginTransactionNonExclusive()
        try {
            val s = db.compileStatement("UPDATE inbound_messages SET body = '[deleted]', otp_code = NULL, is_deleted = 1 WHERE is_deleted = 0")
            try {
                affected = s.executeUpdateDelete()
            } finally {
                s.close()
            }
            db.execSQL("UPDATE delivery_jobs SET state = 'EXPIRED', lease_expires_mono_ms = 0, last_error = 'Deleted locally' WHERE state IN ('QUEUED', 'RETRY_WAIT')")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return affected
    }

    fun resetAllMessagesAndLogs() {
        val db = writableDatabase
        synchronized(writeLock) {
            db.beginTransactionNonExclusive()
            try {
                db.execSQL("DELETE FROM delivery_jobs")
                db.execSQL("DELETE FROM inbound_messages")
                db.execSQL("DELETE FROM audit_logs")
                nextRefIdSeq.set(0L)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    // Piggybacked RAM Telemetry & Redacted Flight Recorder
    fun recordTelemetryDelta(sentDelta: Long, failDelta: Long, latencyMs: Long, l3L4Bytes: Long, l7Bytes: Long) {
        if (sentDelta > 0) pendingSentCount.addAndGet(sentDelta)
        if (failDelta > 0) pendingFailCount.addAndGet(failDelta)
        if (latencyMs > 0) {
            pendingLatencySumMs.addAndGet(latencyMs)
            pendingLatencyCount.addAndGet(1L)
        }
        if (l3L4Bytes > 0) pendingL3L4Bytes.addAndGet(l3L4Bytes)
        if (l7Bytes > 0) pendingL7Bytes.addAndGet(l7Bytes)
    }

    fun recordFlight(component: String, transition: String, code: Int = 0, detail: String = "", urgent: Boolean = false) {
        val ev = FlightEvent(
            id = 0L,
            monoMs = SystemClock.elapsedRealtime(),
            wallMs = System.currentTimeMillis(),
            component = component.take(24),
            transition = transition.take(36),
            code = code,
            detail = detail.take(120)
        )
        while (pendingFlightEvents.size >= 200) {
            pendingFlightEvents.poll()
        }
        pendingFlightEvents.add(ev)
        if (urgent) {
            flushTelemetryAsync()
        }
    }

    fun recordChannelMetricDelta(channel: ChannelType, latencyMs: Long, bytesL3L4: Long) {
        if (latencyMs > 0L) pendingStatValues["lat_${channel.id}"] = latencyMs
        if (bytesL3L4 > 0L) pendingStatValues["bytes_${channel.id}"] = bytesL3L4
    }

    fun flushTelemetryAsync() {
        ThreadRegistry.dbWriter.execute {
            try {
                val db = writableDatabase
                synchronized(writeLock) {
                    db.beginTransactionNonExclusive()
                    try {
                        flushTelemetryLocked(db)
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun flushTelemetrySync() {
        try {
            val db = writableDatabase
            synchronized(writeLock) {
                db.beginTransactionNonExclusive()
                try {
                    flushTelemetryLocked(db)
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun flushTelemetryLocked(db: SQLiteDatabase) {
        val sent = pendingSentCount.getAndSet(0L)
        val fail = pendingFailCount.getAndSet(0L)
        val latSum = pendingLatencySumMs.getAndSet(0L)
        val latCnt = pendingLatencyCount.getAndSet(0L)
        val l3 = pendingL3L4Bytes.getAndSet(0L)
        val l7 = pendingL7Bytes.getAndSet(0L)
        val hasStatUpdates = sent > 0 || fail > 0 || latSum > 0 || latCnt > 0 || l3 > 0 || l7 > 0 || pendingStatValues.isNotEmpty()
        val hasFlightEvents = !pendingFlightEvents.isEmpty()
        if (!hasStatUpdates && !hasFlightEvents) return

        val dayKey = java.time.LocalDate.now().toString()
        if (sent > 0) addCounterLocked(db, "total_sent", sent, dayKey)
        if (fail > 0) addCounterLocked(db, "total_fail", fail, dayKey)
        if (latSum > 0) addCounterLocked(db, "latency_sum_ms", latSum, dayKey)
        if (latCnt > 0) addCounterLocked(db, "latency_cnt", latCnt, dayKey)
        if (l3 > 0) addDayCounterLocked(db, "today_l3l4_bytes", l3, dayKey)
        if (l7 > 0) addDayCounterLocked(db, "today_l7_bytes", l7, dayKey)

        if (pendingStatValues.isNotEmpty()) {
            val statStmt = stmtUpsertStat!!
            val it = pendingStatValues.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                val k = entry.key
                val v = pendingStatValues.remove(k) ?: continue
                statStmt.clearBindings()
                statStmt.bindString(1, k)
                statStmt.bindLong(2, v)
                statStmt.bindString(3, dayKey)
                statStmt.executeInsert()
            }
        }

        if (hasFlightEvents) {
            var wroteFlight = false
            val stmt = stmtInsertFlight!!
            while (true) {
                val ev = pendingFlightEvents.poll() ?: break
                stmt.clearBindings()
                stmt.bindLong(1, ev.monoMs)
                stmt.bindLong(2, ev.wallMs)
                stmt.bindString(3, ev.component)
                stmt.bindString(4, ev.transition)
                stmt.bindLong(5, ev.code.toLong())
                stmt.bindString(6, ev.detail)
                stmt.executeInsert()
                wroteFlight = true
            }
            if (wroteFlight) {
                stmtTrimFlight!!.executeUpdateDelete()
            }
        }
    }

    private fun addCounterLocked(db: SQLiteDatabase, k: String, delta: Long, dayKey: String) {
        // Two-step upsert compatible with SQLite 3.22 on Android 9 (API 28)
        db.execSQL(
            "INSERT OR IGNORE INTO stats_counters(k, v, day_key) VALUES (?, 0, ?)",
            arrayOf(k, dayKey)
        )
        db.execSQL(
            "UPDATE stats_counters SET v = v + ?, day_key = ? WHERE k = ?",
            arrayOf(delta.toString(), dayKey, k)
        )
    }

    private fun addDayCounterLocked(db: SQLiteDatabase, k: String, delta: Long, dayKey: String) {
        var existingDay = ""
        db.rawQuery("SELECT day_key FROM stats_counters WHERE k = ?", arrayOf(k)).use { c ->
            if (c.moveToFirst()) existingDay = c.getString(0)
        }
        if (existingDay != dayKey) {
            db.execSQL(
                "INSERT OR REPLACE INTO stats_counters(k, v, day_key) VALUES (?, ?, ?)",
                arrayOf(k, delta.toString(), dayKey)
            )
        } else {
            db.execSQL(
                "UPDATE stats_counters SET v = v + ? WHERE k = ?",
                arrayOf(delta.toString(), k)
            )
        }
    }

    fun getStatsSnapshot(): StatsSnapshot {
        val db = readableDatabase
        val dayKey = java.time.LocalDate.now().toString()
        val counters = HashMap<String, Long>()
        db.rawQuery("SELECT k, v, day_key FROM stats_counters", null).use { c ->
            while (c.moveToNext()) {
                val k = c.getString(0)
                val v = c.getLong(1)
                val d = c.getString(2)
                if (k.startsWith("today_") && d != dayKey) {
                    counters[k] = 0L
                } else {
                    counters[k] = v
                }
            }
        }
        var queued = 0L
        var retrying = 0L
        db.rawQuery(
            "SELECT state, COUNT(*) FROM delivery_jobs WHERE state IN ('QUEUED', 'RETRY_WAIT', 'IN_FLIGHT') GROUP BY state",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val st = c.getString(0)
                val cnt = c.getLong(1)
                if (st == JobState.RETRY_WAIT.code) retrying += cnt else queued += cnt
            }
        }
        val latSum = (counters["latency_sum_ms"] ?: 0L) + pendingLatencySumMs.get()
        val latCnt = (counters["latency_cnt"] ?: 0L) + pendingLatencyCount.get()
        val avg = if (latCnt > 0) latSum / latCnt else 0L
        return StatsSnapshot(
            avgLatencyMs = avg,
            todayBytesL3L4 = (counters["today_l3l4_bytes"] ?: 0L) + pendingL3L4Bytes.get(),
            todayBytesL7 = (counters["today_l7_bytes"] ?: 0L) + pendingL7Bytes.get(),
            totalSent = (counters["total_sent"] ?: 0L) + pendingSentCount.get(),
            totalFailed = (counters["total_fail"] ?: 0L) + pendingFailCount.get(),
            queuedCount = queued,
            retryCount = retrying
        )
    }

    fun getFlightLogEvents(limit: Int = 150): List<FlightEvent> {
        val db = readableDatabase
        val list = ArrayList<FlightEvent>(limit)
        db.rawQuery(
            "SELECT id, mono_ms, wall_ms, component, transition, code, detail FROM flight_log ORDER BY id DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 150).toString())
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    FlightEvent(
                        id = c.getLong(0),
                        monoMs = c.getLong(1),
                        wallMs = c.getLong(2),
                        component = c.getString(3),
                        transition = c.getString(4),
                        code = c.getInt(5),
                        detail = c.getString(6)
                    )
                )
            }
        }
        return list
    }

    // Command queue (Telegram update_id deduplication & poison quarantine)
    fun enqueueTelegramUpdate(updateId: Long, payloadJson: String, acceptedAtWallMs: Long): Boolean {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("update_id", updateId)
            put("payload", payloadJson)
            put("cmd_accepted_at", acceptedAtWallMs)
            put("crash_count", 0)
            put("state", "QUEUED")
        }
        return db.insertWithOnConflict("cmd_queue", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L
    }

    data class QueuedCommand(
        val id: Long,
        val updateId: Long,
        val payload: String,
        val acceptedAtWallMs: Long,
        val crashCount: Int
    )

    fun claimPendingCommands(limit: Int = 20): List<QueuedCommand> {
        val db = writableDatabase
        val out = ArrayList<QueuedCommand>()
        db.rawQuery(
            "SELECT id, update_id, payload, cmd_accepted_at, crash_count FROM cmd_queue WHERE state = 'QUEUED' ORDER BY update_id ASC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    QueuedCommand(
                        id = c.getLong(0),
                        updateId = c.getLong(1),
                        payload = c.getString(2),
                        acceptedAtWallMs = c.getLong(3),
                        crashCount = c.getInt(4)
                    )
                )
            }
        }
        return out
    }

    fun markCommandDone(id: Long) {
        writableDatabase.execSQL("DELETE FROM cmd_queue WHERE id = ?", arrayOf(id.toString()))
    }

    fun markCommandCrash(id: Long): Int {
        val db = writableDatabase
        db.execSQL("UPDATE cmd_queue SET crash_count = crash_count + 1 WHERE id = ?", arrayOf(id.toString()))
        var count = 0
        db.rawQuery("SELECT crash_count FROM cmd_queue WHERE id = ?", arrayOf(id.toString())).use { c ->
            if (c.moveToFirst()) count = c.getInt(0)
        }
        if (count >= 2) {
            db.execSQL("UPDATE cmd_queue SET state = 'QUARANTINED' WHERE id = ?", arrayOf(id.toString()))
        }
        return count
    }

    // DNS Cache
    data class DnsCacheRecord(
        val ipsCsv: String,
        val lastFamily: String,
        val expiresMonoMs: Long,
        val negative: Boolean
    )

    fun getDnsCache(host: String, networkFp: String): DnsCacheRecord? {
        val db = readableDatabase
        db.rawQuery(
            "SELECT ips_csv, last_family, expires_mono_ms, negative FROM dns_cache WHERE host = ? AND network_fp = ?",
            arrayOf(host, networkFp)
        ).use { c ->
            if (!c.moveToFirst()) return null
            return DnsCacheRecord(
                ipsCsv = c.getString(0),
                lastFamily = c.getString(1),
                expiresMonoMs = c.getLong(2),
                negative = c.getInt(3) == 1
            )
        }
    }

    fun putDnsCache(host: String, networkFp: String, ipsCsv: String, lastFamily: String, expiresMonoMs: Long, negative: Boolean) {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("host", host)
            put("network_fp", networkFp)
            put("ips_csv", ipsCsv)
            put("last_family", lastFamily)
            put("expires_mono_ms", expiresMonoMs)
            put("negative", if (negative) 1 else 0)
        }
        db.insertWithOnConflict("dns_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    // Maintenance: WAL checkpoint (RESTART) + incremental vacuum(50), never full VACUUM
    fun runMaintenance() {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            flushTelemetryLocked(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        try {
            db.rawQuery("PRAGMA wal_checkpoint(RESTART)", null).use { it.moveToFirst() }
            db.rawQuery("PRAGMA incremental_vacuum(50)", null).use { it.moveToFirst() }
        } catch (_: Throwable) {
        }
        checkLowStorageAndPurgeSent(db)
    }

    fun checkpointOnShutdown() {
        try {
            val db = writableDatabase
            db.beginTransactionNonExclusive()
            try {
                flushTelemetryLocked(db)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            db.rawQuery("PRAGMA wal_checkpoint(RESTART)", null).use { it.moveToFirst() }
        } catch (_: Throwable) {
        }
    }

    private fun checkLowStorageAndPurgeSent(db: SQLiteDatabase) {
        try {
            val stat = StatFs(appContext.filesDir.absolutePath)
            if (stat.availableBytes < 10L * 1024L * 1024L) {
                purgeSentLogsAndVacuum(db)
            }
        } catch (_: Throwable) {
        }
    }

    private inline fun <T> runWithDiskFullRecovery(db: SQLiteDatabase, block: () -> T): T {
        return try {
            block()
        } catch (full: SQLiteFullException) {
            purgeSentLogsAndVacuum(db)
            block()
        }
    }

    private fun purgeSentLogsAndVacuum(db: SQLiteDatabase) {
        try {
            db.execSQL("DELETE FROM delivery_jobs WHERE state = 'SENT'")
            db.execSQL("DELETE FROM inbound_messages WHERE id NOT IN (SELECT message_id FROM delivery_jobs) AND id NOT IN (SELECT id FROM inbound_messages ORDER BY id DESC LIMIT 100)")
            db.rawQuery("PRAGMA incremental_vacuum(100)", null).use { it.moveToFirst() }
        } catch (_: Throwable) {
        }
    }

    fun exportConfigMap(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        readableDatabase.rawQuery("SELECT k, v FROM config_kv", null).use { c ->
            while (c.moveToNext()) {
                val key = c.getString(0)
                if (!key.startsWith("__")) {
                    out[key] = c.getString(1)
                }
            }
        }
        return out
    }

    fun importConfigMap(map: Map<String, String>) {
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val stmt = db.compileStatement("INSERT OR REPLACE INTO config_kv(k, v) VALUES (?, ?)")
            try {
                for ((k, v) in map) {
                    stmt.clearBindings()
                    stmt.bindString(1, k)
                    stmt.bindString(2, v)
                    stmt.executeInsert()
                }
            } finally {
                stmt.close()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        loadConfigSnapshotLocked(db)
        val snap = configSnapshot
        DeStateStore.setFullShutdown(appContext, snap.isFullShutdown)
        DeStateStore.setPowerMode(appContext, snap.powerMode)
        DeStateStore.setThemeMode(appContext, snap.themeMode)
        DeStateStore.setBfuRelayMode(appContext, snap.bfuRelayMode)
    }

    fun getStatValue(key: String): Long {
        pendingStatValues[key]?.let { return it }
        readableDatabase.rawQuery("SELECT v FROM stats_counters WHERE k = ?", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }

    fun setStatValue(key: String, value: Long) {
        val dayKey = java.time.LocalDate.now().toString()
        synchronized(writeLock) {
            val stmt = stmtUpsertStat
            if (stmt != null) {
                stmt.clearBindings()
                stmt.bindString(1, key)
                stmt.bindLong(2, value)
                stmt.bindString(3, dayKey)
                stmt.executeInsert()
            } else {
                writableDatabase.execSQL(
                    "INSERT OR REPLACE INTO stats_counters(k, v, day_key) VALUES (?, ?, ?)",
                    arrayOf(key, value.toString(), dayKey)
                )
            }
        }
    }

    private fun readJob(c: Cursor, offset: Int): DeliveryJob {
        val chStr = c.getString(offset + 3)
        val stStr = c.getString(offset + 4)
        return DeliveryJob(
            id = c.getLong(offset),
            messageId = c.getLong(offset + 1),
            refId = c.getLong(offset + 2),
            channel = CHANNEL_TYPE_BY_ID[chStr] ?: ChannelType.WEBHOOK,
            state = JOB_STATE_BY_CODE[stStr] ?: JobState.QUEUED,
            priority = c.getInt(offset + 5),
            attemptCount = c.getInt(offset + 6),
            partsTotal = c.getInt(offset + 7),
            partsAckedMask = c.getInt(offset + 8),
            nextAttemptMonoMs = c.getLong(offset + 9),
            leaseExpiresMonoMs = c.getLong(offset + 10),
            createdMonoMs = c.getLong(offset + 11),
            createdWallMs = c.getLong(offset + 12),
            expiresAtWallMs = c.getLong(offset + 13),
            bytesSent = c.getLong(offset + 14),
            latencyMs = c.getLong(offset + 15),
            lastError = c.getString(offset + 16),
            isFallback = c.getInt(offset + 17) == 1
        )
    }

    private fun readInbound(c: Cursor, offset: Int, id: Long, refId: Long): InboundMessage {
        return InboundMessage(
            id = id,
            refId = refId,
            sender = c.getString(offset),
            normalizedSender = c.getString(offset + 1),
            body = c.getString(offset + 2),
            simSlot = c.getInt(offset + 3),
            subId = c.getInt(offset + 4),
            smscTimestampMs = c.getLong(offset + 5),
            receivedTimestampMs = c.getLong(offset + 6),
            takeoverTimestampMs = c.getLong(offset + 7),
            dedupAnchorTs = c.getLong(offset + 8),
            smscSkewed = c.getInt(offset + 9) == 1,
            bodyHash = c.getString(offset + 10),
            systemSmsId = c.getLong(offset + 11),
            tgMessageId = c.getLong(offset + 12),
            isOtp = c.getInt(offset + 13) == 1,
            otpCode = if (c.isNull(offset + 14)) null else c.getString(offset + 14),
            isDeleted = c.getInt(offset + 15) == 1
        )
    }

    companion object {
        private const val DB_NAME = "alarms_core.db"
        private const val DB_VERSION = 1

        private val CHANNEL_TYPE_BY_ID = ChannelType.values().associateBy { it.id }
        private val JOB_STATE_BY_CODE = JobState.values().associateBy { it.code }
        private val POWER_MODE_BY_ID = PowerMode.values().associateBy { it.id }
        private val THEME_MODE_BY_ID = AppThemeMode.values().associateBy { it.id }
        private val NET_PROFILE_BY_ID = NetworkProfileMode.values().associateBy { it.id }
        private val FALLBACK_TRIGGER_BY_ID = FallbackTrigger.values().associateBy { it.id }
        private val WH_AUTH_BY_ID = WebhookAuthType.values().associateBy { it.id }
        private val WH_FORMAT_BY_ID = WebhookFormat.values().associateBy { it.id }
        private val POLLER_MODE_BY_ID = PollerMode.values().associateBy { it.id }
        private val DEL_DEFAULT_BY_ID = DeleteDefaultMode.values().associateBy { it.id }
        private val SIM_SEL_BY_ID = SmsSimSelection.values().associateBy { it.id }
        private val SMTP_SEC_BY_ID = SmtpSecurityMode.values().associateBy { it.id }
        private val SMTP_AUTH_BY_ID = SmtpAuthMode.values().associateBy { it.id }

        @Volatile
        private var instance: AlarmsDatabase? = null

        fun getInstance(context: Context): AlarmsDatabase {
            return instance ?: synchronized(this) {
                instance ?: AlarmsDatabase(context.applicationContext).also { instance = it }
            }
        }

        /**
         * Safe config peek for Activity onCreate before/during unlock.
         */
        fun peekConfigSafe(context: Context): ConfigSnapshot {
            val inst = instance
            if (inst != null && inst.configLoadedFromDb) return inst.getConfigSnapshot()
            val theme = DeStateStore.getThemeMode(context)
            val power = DeStateStore.getPowerMode(context)
            val shutdown = DeStateStore.isFullShutdown(context)
            return ConfigSnapshot(
                themeMode = theme,
                powerMode = power,
                isFullShutdown = shutdown
            )
        }
    }
}
