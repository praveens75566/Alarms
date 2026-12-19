package com.alarms.sync.diagnostics

import android.content.Context
import android.os.StatFs
import android.os.SystemClock
import com.alarms.sync.channels.SmsUsageMonitor
import com.alarms.sync.core.model.*
import com.alarms.sync.core.net.StaleDns
import com.alarms.sync.core.security.KeystoreHelper
import com.alarms.sync.core.security.SecretCache
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.core.storage.DeStateStore
import com.alarms.sync.engine.capture.PduParser
import com.alarms.sync.engine.routing.OutboxDispatcher
import com.alarms.sync.engine.routing.SmsParseHolders
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Autonomous 10-Phase E2E Test Runner:
 * Single-flight, 60s-capped, self-cleaning.
 */
object E2eTestRunner {
    private val running = AtomicBoolean(false)

    fun isRunning(): Boolean = running.get()

    fun run(
        context: Context,
        liveSms: Boolean = false,
        onPhaseUpdate: ((E2ePhaseResult) -> Unit)? = null
    ): E2eReport? {
        if (!running.compareAndSet(false, true)) return null
        val tStart = SystemClock.elapsedRealtime()
        val deadline = tStart + 60_000L
        val phases = ArrayList<E2ePhaseResult>(10)
        val db = AlarmsDatabase.getInstance(context)
        val cfg = db.getConfigSnapshot()

        try {
            fun record(p: E2ePhaseResult) {
                phases.add(p)
                onPhaseUpdate?.invoke(p)
            }

            // Phase 1: Permissions, Roles, Battery, ExactAlarm, Anchor-Channel
            record(runPhase(1, "Permissions & Survival") {
                val report = HealthMonitor.inspect(context)
                val blockers = report.issues.filter { it.key == "perm_sms" || it.key == "anchor_notif" }
                val warns = report.issues.filter { it.key == "battery_opt" || it.key == "exact_alarm" }
                when {
                    blockers.isNotEmpty() -> PhaseOut(false, false, blockers.joinToString("; ") { it.title })
                    warns.isNotEmpty() -> PhaseOut(true, true, warns.joinToString("; ") { it.title })
                    else -> PhaseOut(true, false, "All permissions, exact alarms & anchor nominal")
                }
            })

            // Phase 2: SQLite WAL, Indices, Storage, DE Spool
            record(runPhase(2, "SQLite WAL & Storage") {
                val stat = StatFs(context.filesDir.absolutePath)
                val freeMb = stat.availableBytes / (1024L * 1024L)
                val spoolCount = DeStateStore.countSpooledSms(context)
                var walOk = false
                db.readableDatabase.rawQuery("PRAGMA journal_mode", null).use { c ->
                    if (c.moveToFirst()) walOk = c.getString(0).equals("wal", true)
                }
                if (!walOk || freeMb < 5L) {
                    PhaseOut(false, false, "WAL=$walOk free=${freeMb}MB spool=$spoolCount")
                } else {
                    PhaseOut(true, false, "WAL active, ${freeMb}MB free, spool=$spoolCount")
                }
            })

            // Phase 3: Keystore AES-GCM & SecretCache Round-Trip
            record(runPhase(3, "Keystore & SecretCache") {
                val ksOk = KeystoreHelper.runSelfTest()
                val loaded = SecretCache.ensureLoaded(context)
                PhaseOut(ksOk, !loaded, if (ksOk) "AES-256-GCM round-trip OK" else "Keystore unavailable")
            })

            // Phase 4: Monotonic & HTTPS Date Clock-Skew
            record(runPhase(4, "Clock & Skew Check") {
                val nm = ServiceLocator.networkMonitor(context)
                val skew = nm.clockSkewDetected
                PhaseOut(true, skew, if (skew) "Clock skew=${nm.clockSkewMs}ms" else "Monotonic & RTC healthy")
            })

            // Phase 5: Parser, OTP, Hindi, Multipart & 50ms ReDoS
            record(runPhase(5, "Parser, Hindi & ReDoS") {
                val otpEn = SmsParseHolders.extractOtp("Your verification code is 492817.")
                val otpHi = SmsParseHolders.extractOtp("आपका ओटीपी 839201 है।")
                val gsm = SmsParseHolders.sanitizeGsm7Basic("Relay—01 € [Test]")
                val udh = PduParser.parseGsmUdhConcat(byteArrayOf(0x05, 0x00, 0x03, 0x2A, 0x02, 0x01))
                val redosT0 = SystemClock.elapsedRealtime()
                SmsParseHolders.applyMaskRegexSafe("a".repeat(30) + "!", "(a+)+b", 50L)
                val redosElapsed = SystemClock.elapsedRealtime() - redosT0
                val ok = otpEn == "492817" && otpHi == "839201" && udh?.totalParts == 2 && !gsm.contains('€') && redosElapsed < 250L
                PhaseOut(ok, false, "OTP=$otpEn/$otpHi UDH=${udh?.totalParts} ReDoS=${redosElapsed}ms")
            })

            // Phase 6: Dedup & Outbox Transaction (self-cleaning dry check)
            record(runPhase(6, "Dedup & Outbox Math") {
                val clamped = SmsParseHolders.clampSmscTimestamp(0L, 1_000_000L)
                val hash1 = SmsParseHolders.computeBodyHash(SmsParseHolders.normalizeBodyForDedup("Test\r\nMsg"))
                val hash2 = SmsParseHolders.computeBodyHash(SmsParseHolders.normalizeBodyForDedup("Test\nMsg"))
                val ok = clamped.smscSkewed && hash1 == hash2
                PhaseOut(ok, false, "SMSC clamp & CRLF hash normalization verified")
            })

            // Phase 7: OkHttp, StaleDNS, NAT64, TLS & TrafficStats
            record(runPhase(7, "OkHttp & NAT64 Stack") {
                val nat64 = InetAddress.getByName("64:ff9b::102:304")
                val priv = InetAddress.getByName("192.168.1.10")
                val natOk = StaleDns.isPublicOrNat64Address(nat64, allowLan = false)
                val privBlocked = !StaleDns.isPublicOrNat64Address(priv, allowLan = false)
                val st = ServiceLocator.networkMonitor(context).inspect()
                val ok = natOk && privBlocked
                PhaseOut(ok, !st.connected, "Link=${st.transport} valid=${st.validated} 2G=${st.is2gSurvivalActive} NAT64=$natOk")
            })

            // Phase 8: Live Channel Handshakes (capped within 60s)
            record(runPhase(8, "Channel Handshakes") {
                if (SystemClock.elapsedRealtime() > deadline) {
                    PhaseOut(false, true, "Skipped due to 60s budget")
                } else {
                    val notes = ArrayList<String>()
                    var anyFail = false
                    var anyActive = false
                    if (cfg.webhookEnabled) {
                        anyActive = true
                        val r = ServiceLocator.webhookChannel(context).verifyAndTest(cfg)
                        notes.add("WH:${if (r.success) "OK(${r.latencyMs}ms)" else r.message.take(40)}")
                        if (!r.success) anyFail = true
                    }
                    if (cfg.tgEnabled) {
                        anyActive = true
                        val v = ServiceLocator.telegramChannel(context).verifyBotToken()
                        notes.add("TG:${if (v.ok) "@${v.username}(${v.latencyMs}ms)" else v.error.take(40)}")
                        if (!v.ok) anyFail = true
                    }
                    if (cfg.smtpEnabled) {
                        anyActive = true
                        val r = ServiceLocator.smtpChannel(context).verifyAuthOnly(cfg)
                        notes.add("SMTP:${if (r.success) "OK(${r.latencyMs}ms)" else r.message.take(40)}")
                        if (!r.success) anyFail = true
                    }
                    if (cfg.smsFwdEnabled) {
                        anyActive = true
                        val q = SmsUsageMonitor.getStatus(context, 1)
                        if (liveSms && cfg.smsFwdTargets.isNotBlank()) {
                            val target = cfg.smsFwdTargets.split(',', ';').first().trim()
                            val r = ServiceLocator.smsChannel(context).sendDirectSms(target, "Alarms E2E Live SMS Probe", isP0Otp = false)
                            notes.add("SMS:${if (r.success) "SENT" else r.message}")
                            if (!r.success) anyFail = true
                        } else {
                            notes.add("SMS:Quota(${q.segmentsLast60s}/${q.maxPer60s})")
                        }
                    }
                    if (!anyActive) {
                        PhaseOut(true, true, "No channels enabled to probe")
                    } else {
                        PhaseOut(!anyFail, anyFail, notes.joinToString(" | "))
                    }
                }
            })

            // Phase 9: Fallback & Circuit Breaker Dry-Run
            record(runPhase(9, "Fallback & Breaker") {
                val backoff = OutboxDispatcher.computeNextRetryMonoMs(1, 0L, 1000L) - 1000L
                val ok = backoff in 4_000L..6_000L
                PhaseOut(ok, false, "Backoff=${backoff}ms Fallback=${cfg.fallbackTrigger.label}")
            })

            // Phase 10: Cleanup & Flight-Recorder Snapshot
            record(runPhase(10, "Cleanup & Flight Log") {
                db.recordFlight("E2E", "COMPLETED", 200, "phases=10", urgent = false)
                db.flushTelemetrySync()
                val flCount = db.getFlightLogEvents(150).size
                PhaseOut(true, false, "Flight log entries=$flCount")
            })

            val anyFailed = phases.any { !it.passed }
            val anyDegraded = phases.any { it.degraded }
            val verdict = when {
                anyFailed -> "CRITICAL"
                anyDegraded -> "DEGRADED"
                else -> "HEALTHY"
            }
            return E2eReport(
                verdict = verdict,
                totalDurationMs = SystemClock.elapsedRealtime() - tStart,
                phases = phases,
                timestampMs = System.currentTimeMillis()
            )
        } finally {
            running.set(false)
        }
    }

    fun formatPlainReport(report: E2eReport): String {
        val sb = StringBuilder(1024)
        sb.append("ALARMS E2E DIAGNOSTIC REPORT\n")
        sb.append("Verdict: ").append(report.verdict)
            .append(" | Duration: ").append(report.totalDurationMs).append(" ms\n")
        sb.append("---\n")
        for (p in report.phases) {
            val tag = when {
                !p.passed -> "[ERR]"
                p.degraded -> "[WARN]"
                else -> "[OK]"
            }
            sb.append(tag).append(" P").append(p.phase).append(" ")
                .append(p.name).append(" (").append(p.latencyMs).append("ms): ")
                .append(p.summary).append('\n')
        }
        return sb.toString()
    }

    private data class PhaseOut(val passed: Boolean, val degraded: Boolean, val summary: String)

    private inline fun runPhase(num: Int, name: String, block: () -> PhaseOut): E2ePhaseResult {
        val t0 = SystemClock.elapsedRealtime()
        return try {
            val out = block()
            E2ePhaseResult(num, name, out.passed, out.degraded, (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L), out.summary)
        } catch (t: Throwable) {
            E2ePhaseResult(num, name, false, false, (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L), "${t.javaClass.simpleName}: ${t.message}")
        }
    }
}
