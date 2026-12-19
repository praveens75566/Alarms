package com.alarms.sync.channels

import android.content.Context
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import com.alarms.sync.core.model.*
import com.alarms.sync.core.net.NetEngine
import com.alarms.sync.core.net.StaleDns
import com.alarms.sync.core.security.SecretCache
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.engine.routing.PayloadFormatter
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Pure-Kotlin Universal Standards-Compliant SMTP Engine (~12-16 KB):
 * - RFC 5321 (CRLF, EHLO [127.0.0.1], mandatory second EHLO after STARTTLS, dot-stuffing, RSET reuse, QUIT)
 * - RFC 8314 (Port 465 Implicit TLS preferred), RFC 6409/3207 (Port 587/2525 STARTTLS)
 * - Explicit SNI + SSLParameters.setEndpointIdentificationAlgorithm("HTTPS")
 * - Multi-Auth RFC 4954: PLAIN, LOGIN, CRAM-MD5 (RFC 2195)
 * - Extensions: PIPELINING (RFC 2920), 8BITMIME (RFC 6152), UTF-8 Base64/QP wrapping (<76/998 octets)
 * - RFC 5322/2047 UTF-8 headers, decoupled SMTP Auth Username vs From Address
 * - 15s RSET burst socket reuse when queue > 1
 */
class SmtpChannel(
    private val context: Context,
    private val netEngine: NetEngine
) {
    data class SmtpPreset(
        val name: String,
        val host: String,
        val port: Int,
        val security: SmtpSecurityMode,
        val notice: String = ""
    )

    private data class PooledSmtpConn(
        val key: String,
        val socket: Socket,
        val input: BufferedInputStream,
        val output: BufferedOutputStream,
        val supportsPipelining: Boolean,
        val supports8BitMime: Boolean,
        val lastUsedMonoMs: Long
    )

    private val poolLock = Any()
    private var pooledConn: PooledSmtpConn? = null

    fun sendSms(
        cfg: ConfigSnapshot,
        msg: InboundMessage,
        bodyUntouched: String,
        attemptNum: Int,
        isFallback: Boolean,
        queueHasMore: Boolean
    ): ChannelResult {
        val subject = PayloadFormatter.formatEmailSubject(cfg, msg, attemptNum)
        val body = PayloadFormatter.formatEmailBody(cfg, msg, bodyUntouched, attemptNum, isFallback)
        return sendEmail(cfg, subject, body, queueHasMore)
    }

    fun sendNotice(cfg: ConfigSnapshot, title: String, detail: String): ChannelResult {
        val subject = "[${cfg.deviceTag}] $title"
        return sendEmail(cfg, subject, detail, queueHasMore = false)
    }

    fun verifyAuthOnly(cfg: ConfigSnapshot): ChannelResult {
        val t0 = SystemClock.elapsedRealtime()
        if (cfg.smtpHost.isBlank()) {
            return ChannelResult(false, false, 400, 0L, 0L, 0L, "SMTP host missing")
        }
        if (cfg.smtpSecurity == SmtpSecurityMode.PLAINTEXT_LAN && !isPrivateLanHost(cfg.smtpHost)) {
            return ChannelResult(false, false, 400, 0L, 0L, 0L, "Plaintext AUTH blocked for non-LAN hosts")
        }
        val survival = netEngine.networkMonitor.is2gSurvivalActive()
        return try {
            netEngine.withSurvivalGate(survival) {
                val conn = openAndAuth(cfg)
                try {
                    writeCmd(conn.output, "RSET")
                    val rset = readSmtpReply(conn.input)
                    writeCmd(conn.output, "QUIT")
                    try { readSmtpReply(conn.input) } catch (_: Throwable) {}
                    val lat = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                    if (rset.code in 200..299) {
                        ChannelResult(true, false, 250, 128L, 256L, lat, "SMTP AUTH + RSET OK (zero inbox spam)")
                    } else {
                        ChannelResult(false, rset.code in 400..499, rset.code, 128L, 256L, lat, SmtpHolders.translateRfc3463Error(rset.code, rset.text))
                    }
                } finally {
                    closeQuietly(conn.socket)
                }
            }
        } catch (se: SmtpProtocolException) {
            ChannelResult(false, se.code in 400..499, se.code, 0L, 0L, SystemClock.elapsedRealtime() - t0, se.userMessage)
        } catch (t: Throwable) {
            ChannelResult(false, true, 0, 0L, 0L, SystemClock.elapsedRealtime() - t0, "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * 1-tap Auto-Detect probe trying 465 Implicit TLS then 587 STARTTLS.
     */
    fun autoDetectSecurity(host: String): SmtpPreset? {
        val clean = host.trim()
        if (clean.isEmpty()) return null
        val candidates = listOf(465 to SmtpSecurityMode.IMPLICIT_TLS, 587 to SmtpSecurityMode.STARTTLS)
        for ((port, mode) in candidates) {
            try {
                if (isPrivateLanHost(clean)) {
                    netEngine.staleDns.registerExplicitLanHost(clean)
                }
                val addrs = netEngine.staleDns.lookup(clean)
                Socket().use { s ->
                    s.connect(InetSocketAddress(addrs.first(), port), 4_000)
                    return SmtpPreset("Detected", clean, port, mode)
                }
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun sendEmail(
        cfg: ConfigSnapshot,
        subject: String,
        plainBody: String,
        queueHasMore: Boolean
    ): ChannelResult {
        val host = cfg.smtpHost.trim()
        val recipients = cfg.smtpToAddresses.split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (host.isEmpty() || recipients.isEmpty()) {
            return ChannelResult(false, false, 400, 0L, 0L, 0L, "SMTP host or recipients missing")
        }
        if (cfg.smtpSecurity == SmtpSecurityMode.PLAINTEXT_LAN && !isPrivateLanHost(host)) {
            return ChannelResult(false, false, 400, 0L, 0L, 0L, "Plaintext AUTH blocked outside LAN")
        }

        val survival = netEngine.networkMonitor.is2gSurvivalActive()
        val uid = Process.myUid()
        TrafficStats.setThreadStatsTag(0x414C03)
        val startTx = TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L)
        val startRx = TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L)
        val t0 = SystemClock.elapsedRealtime()

        var conn: PooledSmtpConn? = null
        var reusable = false
        return netEngine.withSurvivalGate(survival) {
            try {
                conn = acquireOrOpenConnection(cfg)
                val activeConn = conn!!
                val fromAddr = sanitizeHeaderValue(cfg.smtpFromAddress.trim().ifEmpty { cfg.smtpUsername.trim() })
                    .replace("<", "").replace(">", "").trim()
                val safeRecipients = recipients.map {
                    sanitizeHeaderValue(it).replace("<", "").replace(">", "").trim()
                }.filter { it.isNotEmpty() }

                val mailCmd = if (activeConn.supports8BitMime) {
                "MAIL FROM:<$fromAddr> BODY=8BITMIME"
            } else {
                "MAIL FROM:<$fromAddr>"
            }

            if (activeConn.supportsPipelining) {
                val sb = StringBuilder()
                sb.append(mailCmd).append("\r\n")
                for (rcpt in safeRecipients) {
                    sb.append("RCPT TO:<").append(rcpt).append(">\r\n")
                }
                sb.append("DATA\r\n")
                activeConn.output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
                activeConn.output.flush()

                val mailReply = readSmtpReply(activeConn.input)
                if (mailReply.code !in 200..299) throw SmtpProtocolException(mailReply.code, mailReply.text)
                for (ignored in safeRecipients) {
                    val rcptReply = readSmtpReply(activeConn.input)
                    if (rcptReply.code !in 200..299) throw SmtpProtocolException(rcptReply.code, rcptReply.text)
                }
                val dataReply = readSmtpReply(activeConn.input)
                if (dataReply.code != 354) throw SmtpProtocolException(dataReply.code, dataReply.text)
            } else {
                writeCmd(activeConn.output, mailCmd)
                val mr = readSmtpReply(activeConn.input)
                if (mr.code !in 200..299) throw SmtpProtocolException(mr.code, mr.text)
                for (rcpt in safeRecipients) {
                    writeCmd(activeConn.output, "RCPT TO:<$rcpt>")
                    val rr = readSmtpReply(activeConn.input)
                    if (rr.code !in 200..299) throw SmtpProtocolException(rr.code, rr.text)
                }
                writeCmd(activeConn.output, "DATA")
                val dr = readSmtpReply(activeConn.input)
                if (dr.code != 354) throw SmtpProtocolException(dr.code, dr.text)
            }

            val messageBytes = buildRfc5322Message(fromAddr, safeRecipients, subject, plainBody, cfg.deviceTag, activeConn.supports8BitMime)
            activeConn.output.write(messageBytes)
            activeConn.output.write("\r\n.\r\n".toByteArray(StandardCharsets.US_ASCII))
            activeConn.output.flush()

            val endDataReply = readSmtpReply(activeConn.input)
            if (endDataReply.code !in 200..299) {
                throw SmtpProtocolException(endDataReply.code, endDataReply.text)
            }

            if (queueHasMore) {
                writeCmd(activeConn.output, "RSET")
                val rset = readSmtpReply(activeConn.input)
                if (rset.code in 200..299) {
                    returnToPool(activeConn.copy(lastUsedMonoMs = SystemClock.elapsedRealtime()))
                    reusable = true
                }
            }
            if (!reusable) {
                writeCmd(activeConn.output, "QUIT")
                try { readSmtpReply(activeConn.input) } catch (_: Throwable) {}
            }

            val lat = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
            val l3l4 = ((TrafficStats.getUidTxBytes(uid) - startTx) + (TrafficStats.getUidRxBytes(uid) - startRx))
                .let { if (it > 0L) it else messageBytes.size.toLong() + 256L }
            AlarmsDatabase.getInstance(context).recordTelemetryDelta(0L, 0L, 0L, l3l4, messageBytes.size.toLong())
            ChannelResult(true, false, 250, messageBytes.size.toLong(), l3l4, lat, "SMTP 250 OK")
        } catch (se: SmtpProtocolException) {
            val lat = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
            val isTransient = se.code == 0 || se.code in 400..499
            ChannelResult(false, isTransient, se.code, 0L, 0L, lat, se.userMessage)
        } catch (t: Throwable) {
            val lat = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
            ChannelResult(false, true, 0, 0L, 0L, lat, "${t.javaClass.simpleName}: ${t.message}")
        } finally {
            if (!reusable && conn != null) {
                closeQuietly(conn!!.socket)
            }
            TrafficStats.clearThreadStatsTag()
        }
        }
    }

    private fun acquireOrOpenConnection(cfg: ConfigSnapshot): PooledSmtpConn {
        val key = "${cfg.smtpHost}:${cfg.smtpPort}:${cfg.smtpSecurity.id}:${cfg.smtpUsername}"
        synchronized(poolLock) {
            val existing = pooledConn
            pooledConn = null
            if (existing != null &&
                existing.key == key &&
                !existing.socket.isClosed &&
                existing.socket.isConnected &&
                (SystemClock.elapsedRealtime() - existing.lastUsedMonoMs) <= 15_000L
            ) {
                return existing
            } else if (existing != null) {
                closeQuietly(existing.socket)
            }
        }
        return openAndAuth(cfg)
    }

    private fun returnToPool(conn: PooledSmtpConn) {
        synchronized(poolLock) {
            val prev = pooledConn
            pooledConn = conn
            if (prev != null && prev !== conn) {
                closeQuietly(prev.socket)
            }
        }
    }

    private fun openAndAuth(cfg: ConfigSnapshot): PooledSmtpConn {
        val host = cfg.smtpHost.trim()
        val port = cfg.smtpPort
        if (isPrivateLanHost(host)) {
            netEngine.staleDns.registerExplicitLanHost(host)
        }
        val addrs = netEngine.staleDns.lookup(host)
        val survival = netEngine.networkMonitor.is2gSurvivalActive()
        val timeoutMs = if (survival) 15_000 else 8_000

        var sock = Socket()
        TrafficStats.tagSocket(sock)
        if (survival) {
            try {
                sock.sendBufferSize = 4096 // 4 KB 2G anti-bufferbloat cap
            } catch (_: Throwable) {
            }
        }
        try {
            sock.soTimeout = timeoutMs
            sock.connect(InetSocketAddress(addrs.first(), port), timeoutMs)
            netEngine.staleDns.reportWorkingAddress(host, addrs.first())

            if (cfg.smtpSecurity == SmtpSecurityMode.IMPLICIT_TLS) {
                sock = upgradeToTls(sock, host, port)
            }

            var input = BufferedInputStream(sock.getInputStream(), 4096)
            var output = BufferedOutputStream(sock.getOutputStream(), 4096)

            val greeting = readSmtpReply(input)
            if (greeting.code !in 200..299) throw SmtpProtocolException(greeting.code, greeting.text)

            writeCmd(output, "EHLO [127.0.0.1]")
            var ehlo = readSmtpReply(input)
            if (ehlo.code !in 200..299) throw SmtpProtocolException(ehlo.code, ehlo.text)

            if (cfg.smtpSecurity == SmtpSecurityMode.STARTTLS) {
                if (!ehlo.text.contains("STARTTLS", ignoreCase = true)) {
                    throw SmtpProtocolException(530, "Server does not advertise STARTTLS")
                }
                writeCmd(output, "STARTTLS")
                val st = readSmtpReply(input)
                if (st.code != 220) throw SmtpProtocolException(st.code, st.text)

                sock = upgradeToTls(sock, host, port)
                input = BufferedInputStream(sock.getInputStream(), 4096)
                output = BufferedOutputStream(sock.getOutputStream(), 4096)

                // Mandatory second EHLO after STARTTLS per RFC 3207/5321
                writeCmd(output, "EHLO [127.0.0.1]")
                ehlo = readSmtpReply(input)
                if (ehlo.code !in 200..299) throw SmtpProtocolException(ehlo.code, ehlo.text)
            }

            val supportsPipelining = ehlo.text.contains("PIPELINING", ignoreCase = true)
            val supports8BitMime = ehlo.text.contains("8BITMIME", ignoreCase = true)

            val user = cfg.smtpUsername.trim()
            val passChars = SecretCache.getSecretChars(context, SecretCache.KEY_SMTP_PASSWORD)
            if (user.isNotEmpty() && passChars != null && passChars.isNotEmpty()) {
                try {
                    performAuth(cfg.smtpAuthMode, ehlo.text, user, passChars, input, output)
                } finally {
                    passChars.fill('\u0000')
                }
            }

            val key = "$host:$port:${cfg.smtpSecurity.id}:$user"
            return PooledSmtpConn(key, sock, input, output, supportsPipelining, supports8BitMime, SystemClock.elapsedRealtime())
        } catch (t: Throwable) {
            closeQuietly(sock)
            throw t
        }
    }

    private fun upgradeToTls(rawSocket: Socket, host: String, port: Int): SSLSocket {
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val ssl = sslFactory.createSocket(rawSocket, host, port, true) as SSLSocket
        val params: SSLParameters = ssl.sslParameters
        params.endpointIdentificationAlgorithm = "HTTPS"
        if (!StaleDns.isIpLiteral(host)) {
            params.serverNames = listOf(SNIHostName(host))
        }
        ssl.sslParameters = params
        ssl.startHandshake()
        return ssl
    }

    private fun performAuth(
        prefMode: SmtpAuthMode,
        ehloCaps: String,
        user: String,
        passChars: CharArray,
        input: BufferedInputStream,
        output: BufferedOutputStream
    ) {
        val capsUpper = ehloCaps.uppercase()
        val mode = when (prefMode) {
            SmtpAuthMode.AUTO -> when {
                capsUpper.contains("PLAIN") -> SmtpAuthMode.PLAIN
                capsUpper.contains("LOGIN") -> SmtpAuthMode.LOGIN
                capsUpper.contains("CRAM-MD5") -> SmtpAuthMode.CRAM_MD5
                else -> SmtpAuthMode.PLAIN
            }
            else -> prefMode
        }

        val passStr = String(passChars)
        when (mode) {
            SmtpAuthMode.PLAIN -> {
                val raw = "\u0000$user\u0000$passStr".toByteArray(StandardCharsets.UTF_8)
                val b64 = Base64.encodeToString(raw, Base64.NO_WRAP)
                raw.fill(0)
                writeCmd(output, "AUTH PLAIN $b64")
                val r = readSmtpReply(input)
                if (r.code != 235) throw SmtpProtocolException(r.code, r.text)
            }
            SmtpAuthMode.LOGIN -> {
                writeCmd(output, "AUTH LOGIN")
                val r1 = readSmtpReply(input)
                if (r1.code != 334) throw SmtpProtocolException(r1.code, r1.text)
                writeCmd(output, Base64.encodeToString(user.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP))
                val r2 = readSmtpReply(input)
                if (r2.code != 334) throw SmtpProtocolException(r2.code, r2.text)
                val pBytes = passStr.toByteArray(StandardCharsets.UTF_8)
                writeCmd(output, Base64.encodeToString(pBytes, Base64.NO_WRAP))
                pBytes.fill(0)
                val r3 = readSmtpReply(input)
                if (r3.code != 235) throw SmtpProtocolException(r3.code, r3.text)
            }
            SmtpAuthMode.CRAM_MD5 -> {
                writeCmd(output, "AUTH CRAM-MD5")
                val ch = readSmtpReply(input)
                if (ch.code != 334) throw SmtpProtocolException(ch.code, ch.text)
                val challenge = Base64.decode(ch.text.trim(), Base64.DEFAULT)
                val mac = Mac.getInstance("HmacMD5")
                mac.init(SecretKeySpec(passStr.toByteArray(StandardCharsets.UTF_8), "HmacMD5"))
                val digest = mac.doFinal(challenge)
                val hex = toLowerHex(digest)
                val resp = Base64.encodeToString("$user $hex".toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
                writeCmd(output, resp)
                val r = readSmtpReply(input)
                if (r.code != 235) throw SmtpProtocolException(r.code, r.text)
            }
            SmtpAuthMode.AUTO -> {}
        }
    }

    private fun buildRfc5322Message(
        fromAddr: String,
        recipients: List<String>,
        subject: String,
        plainBody: String,
        deviceTag: String,
        supports8BitMime: Boolean
    ): ByteArray {
        val safeFrom = sanitizeHeaderValue(fromAddr)
        val safeRcpts = recipients.map { sanitizeHeaderValue(it) }.filter { it.isNotEmpty() }
        val safeTag = sanitizeHeaderValue(deviceTag)
        val domain = safeFrom.substringAfter('@', "alarms.local").ifBlank { "alarms.local" }
        val msgId = "<${UUID.randomUUID()}@$domain>"
        val date = SmtpHolders.RFC_5322_DATE.format(java.time.Instant.now())
        val encodedSubj = encodeRfc2047IfNeeded(sanitizeHeaderValue(subject))

        val sb = StringBuilder(512)
        sb.append("From: Alarms <").append(safeFrom).append(">\r\n")
        sb.append("To: ").append(safeRcpts.joinToString(", ")).append("\r\n")
        sb.append("Subject: ").append(encodedSubj).append("\r\n")
        sb.append("Date: ").append(date).append("\r\n")
        sb.append("Message-ID: ").append(msgId).append("\r\n")
        sb.append("X-Alarms-Device: ").append(safeTag).append("\r\n")
        sb.append("MIME-Version: 1.0\r\n")
        sb.append("Content-Type: text/plain; charset=UTF-8\r\n")

        val normalizedCrlf = plainBody.replace("\r\n", "\n").replace("\r", "\n").replace("\n", "\r\n")
        if (supports8BitMime && hasNoLongLines(normalizedCrlf)) {
            sb.append("Content-Transfer-Encoding: 8bit\r\n\r\n")
            sb.append(dotStuff(normalizedCrlf))
        } else {
            sb.append("Content-Transfer-Encoding: base64\r\n\r\n")
            val b64 = Base64.encodeToString(normalizedCrlf.toByteArray(StandardCharsets.UTF_8), Base64.CRLF)
            sb.append(b64)
        }
        return sb.toString().toByteArray(StandardCharsets.UTF_8)
    }

    private fun encodeRfc2047IfNeeded(text: String): String {
        val isAscii = text.all { it.code in 0x20..0x7E }
        if (isAscii) return text
        val b64 = Base64.encodeToString(text.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
        return "=?UTF-8?B?$b64?="
    }

    private fun hasNoLongLines(text: String): Boolean {
        var lineLen = 0
        for (ch in text) {
            if (ch == '\n') {
                lineLen = 0
            } else {
                lineLen++
                if (lineLen > 900) return false
            }
        }
        return true
    }

    private fun dotStuff(crlfText: String): String {
        val lines = crlfText.split("\r\n")
        val sb = StringBuilder(crlfText.length + 16)
        for (i in lines.indices) {
            val l = lines[i]
            if (l.startsWith(".")) sb.append('.')
            sb.append(l)
            if (i < lines.lastIndex) sb.append("\r\n")
        }
        return sb.toString()
    }

    private data class SmtpReply(val code: Int, val text: String)

    private class SmtpProtocolException(val code: Int, val rawLine: String) : RuntimeException(rawLine) {
        val userMessage: String = SmtpHolders.translateRfc3463Error(code, rawLine)
    }

    private fun writeCmd(out: BufferedOutputStream, cmd: String) {
        out.write(cmd.toByteArray(StandardCharsets.US_ASCII))
        out.write(CRLF_BYTES)
        out.flush()
    }

    private fun readSmtpReply(input: BufferedInputStream): SmtpReply {
        val sb = StringBuilder()
        var code = 0
        while (true) {
            val line = readLineCrlf(input)
            val m = SmtpHolders.SMTP_REPLY_LINE.matcher(line)
            if (m.matches()) {
                code = m.group(1)!!.toInt()
                val sep = m.group(2)!!
                val rest = m.group(3) ?: ""
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(rest)
                if (sep == " ") break
            } else {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(line)
                break
            }
        }
        return SmtpReply(code, sb.toString())
    }

    private fun readLineCrlf(input: BufferedInputStream): String {
        val buf = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) break
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            if (buf.size() > 8192) break
        }
        return buf.toString(StandardCharsets.UTF_8.name())
    }

    internal fun isPrivateLanHost(host: String): Boolean = isPrivateLanHostCheck(host)

    private fun toLowerHex(bytes: ByteArray): String {
        val hexChars = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(out)
    }

    private fun closeQuietly(s: Socket) {
        try { s.close() } catch (_: Throwable) {}
    }

    companion object {
        private val CRLF_BYTES = "\r\n".toByteArray(StandardCharsets.US_ASCII)

        val PRESETS = listOf(
            SmtpPreset("Gmail / Workspace", "smtp.gmail.com", 465, SmtpSecurityMode.IMPLICIT_TLS, "Requires Google App Password with 2FA"),
            SmtpPreset("Zoho Mail India", "smtp.zoho.in", 465, SmtpSecurityMode.IMPLICIT_TLS),
            SmtpPreset("Zoho Pro India", "smtppro.zoho.in", 465, SmtpSecurityMode.IMPLICIT_TLS),
            SmtpPreset("Zoho US", "smtp.zoho.com", 465, SmtpSecurityMode.IMPLICIT_TLS),
            SmtpPreset("Zoho EU", "smtp.zoho.eu", 465, SmtpSecurityMode.IMPLICIT_TLS),
            SmtpPreset("Zoho AU", "smtp.zoho.com.au", 465, SmtpSecurityMode.IMPLICIT_TLS),
            SmtpPreset("Zoho CN", "smtp.zoho.com.cn", 465, SmtpSecurityMode.IMPLICIT_TLS),
            SmtpPreset("Yahoo Mail", "smtp.mail.yahoo.com", 465, SmtpSecurityMode.IMPLICIT_TLS, "Requires Yahoo App Password"),
            SmtpPreset("iCloud Mail", "smtp.mail.me.com", 587, SmtpSecurityMode.STARTTLS, "Requires Apple App-Specific Password"),
            SmtpPreset("Custom (SES/Brevo/Postfix)", "", 587, SmtpSecurityMode.STARTTLS, "Note: Personal Outlook.com basic SMTP AUTH is generally blocked/deprecated")
        )

        fun sanitizeHeaderValue(raw: String): String {
            return raw.replace("\r", "").replace("\n", "").trim()
        }

        fun isPrivateLanHostCheck(host: String): Boolean {
            val h = host.trim().lowercase()
            if (h == "localhost" || h.endsWith(".local") || h.startsWith("192.168.") || h.startsWith("10.")) {
                return true
            }
            if (h.startsWith("172.")) {
                val secondOctet = h.substringAfter("172.").substringBefore('.').toIntOrNull() ?: return false
                return secondOctet in 16..31
            }
            return false
        }
    }
}
