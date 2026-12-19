package com.alarms.sync.core.net

import android.content.Context
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import com.alarms.sync.core.model.ChannelType
import com.alarms.sync.core.model.ThreadRegistry
import com.alarms.sync.core.storage.AlarmsDatabase
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import okio.BufferedSink
import okio.GzipSink
import okio.buffer
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * Kernel-aware OkHttp 4.12.0 Engine:
 * - Fixed 2-thread Dispatcher(ThreadRegistry.netExecutor)
 * - Transport-aware ConnectionPools: cellPool(4, 6s) & wifiPool(4, 45s)
 * - Idempotent vs Non-Idempotent split (Connection: close after cellular >5s / wifi >25s idle)
 * - Standard (5/6/8/10s) vs 2G Survival (12/15/18/25s + Semaphore(1) + 4KB SO_SNDBUF + tagSocket)
 * - Single-MTU ByteArray RequestBody framing + User-Agent: A + asymmetric >256B outbound gzip
 * - True L3/L4 TrafficStats UID byte delta + L7 EventListener accounting + HTTP/1.1 <4KB drain hygiene
 */
class NetEngine(
    private val context: Context,
    val networkMonitor: NetworkMonitor
) {
    val staleDns = StaleDns(context, networkMonitor)

    private val sharedDispatcher = Dispatcher(ThreadRegistry.netExecutor).apply {
        maxRequests = 4
        maxRequestsPerHost = 2
    }

    private val cellPool = ConnectionPool(4, 6, TimeUnit.SECONDS)
    private val wifiPool = ConnectionPool(4, 45, TimeUnit.SECONDS)

    private val survivalGate = Semaphore(1, true)

    @Volatile
    private var lastCellUseMonoMs: Long = 0L

    @Volatile
    private var lastWifiUseMonoMs: Long = 0L

    fun <T> withSurvivalGate(useSurvivalGate: Boolean, block: () -> T): T {
        if (useSurvivalGate) {
            survivalGate.acquire()
        }
        return try {
            block()
        } finally {
            if (useSurvivalGate) {
                survivalGate.release()
            }
        }
    }

    private class TaggedSocketFactory(
        private val lowSendBuf: Boolean
    ) : SocketFactory() {
        private val delegate = getDefault()

        private fun configure(s: Socket): Socket {
            try {
                TrafficStats.tagSocket(s)
            } catch (_: Throwable) {
            }
            if (lowSendBuf) {
                try {
                    s.sendBufferSize = 4096 // 4 KB 2G anti-bufferbloat cap
                } catch (_: Throwable) {
                }
            }
            return s
        }

        override fun createSocket(): Socket = configure(delegate.createSocket())
        override fun createSocket(host: String, port: Int): Socket = configure(delegate.createSocket(host, port))
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            configure(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress, port: Int): Socket = configure(delegate.createSocket(host, port))
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            configure(delegate.createSocket(address, port, localAddress, localPort))
    }

    private val standardSocketFactory = TaggedSocketFactory(lowSendBuf = false)
    private val survivalSocketFactory = TaggedSocketFactory(lowSendBuf = true)

    private val userAgentInterceptor = Interceptor { chain ->
        val req = chain.request().newBuilder()
            .header("User-Agent", "A")
            .build()
        chain.proceed(req)
    }

    private val tlsSpecs = listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT)

    private val baseCellClient: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(sharedDispatcher)
        .connectionPool(cellPool)
        .dns(staleDns)
        .connectionSpecs(tlsSpecs)
        .socketFactory(standardSocketFactory)
        .addInterceptor(userAgentInterceptor)
        .build()

    private val baseWifiClient: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(sharedDispatcher)
        .connectionPool(wifiPool)
        .dns(staleDns)
        .connectionSpecs(tlsSpecs)
        .socketFactory(standardSocketFactory)
        .addInterceptor(userAgentInterceptor)
        .build()

    private fun buildVariant(base: OkHttpClient, survival: Boolean, idempotent: Boolean): OkHttpClient =
        base.newBuilder().apply {
            retryOnConnectionFailure(idempotent)
            if (survival) {
                connectTimeout(12, TimeUnit.SECONDS)
                writeTimeout(15, TimeUnit.SECONDS)
                readTimeout(18, TimeUnit.SECONDS)
                callTimeout(25, TimeUnit.SECONDS)
                socketFactory(survivalSocketFactory)
            } else {
                connectTimeout(5, TimeUnit.SECONDS)
                writeTimeout(6, TimeUnit.SECONDS)
                readTimeout(8, TimeUnit.SECONDS)
                callTimeout(10, TimeUnit.SECONDS)
                socketFactory(standardSocketFactory)
            }
        }.build()

    private val cellStdIdemp by lazy { buildVariant(baseCellClient, survival = false, idempotent = true) }
    private val cellStdNonIdemp by lazy { buildVariant(baseCellClient, survival = false, idempotent = false) }
    private val cellSurvIdemp by lazy { buildVariant(baseCellClient, survival = true, idempotent = true) }
    private val cellSurvNonIdemp by lazy { buildVariant(baseCellClient, survival = true, idempotent = false) }
    private val wifiStdIdemp by lazy { buildVariant(baseWifiClient, survival = false, idempotent = true) }
    private val wifiStdNonIdemp by lazy { buildVariant(baseWifiClient, survival = false, idempotent = false) }
    private val wifiSurvIdemp by lazy { buildVariant(baseWifiClient, survival = true, idempotent = true) }
    private val wifiSurvNonIdemp by lazy { buildVariant(baseWifiClient, survival = true, idempotent = false) }

    private val jsonMediaType: MediaType = "application/json; charset=utf-8".toMediaType()
    private val emptyJsonBody: RequestBody = ByteArray(0).toRequestBody(jsonMediaType)

    data class HttpCallResult(
        val code: Int,
        val bodyText: String,
        val bytesL7: Long,
        val bytesL3L4: Long,
        val latencyMs: Long,
        val ioError: String? = null
    ) {
        val is2xx: Boolean get() = code in 200..299
    }

    fun evictAllPools() {
        cellPool.evictAll()
        wifiPool.evictAll()
    }

    fun executeJson(
        channel: ChannelType,
        url: String,
        method: String = "POST",
        jsonPayload: String? = null,
        headers: Map<String, String> = emptyMap(),
        idempotent: Boolean = true,
        isP0ProbeAllowed: Boolean = false,
        readTimeoutSecOverride: Int? = null
    ): HttpCallResult {
        val state = networkMonitor.inspect()
        if (!state.connected) {
            return HttpCallResult(0, "", 0L, 0L, 0L, "Offline (no internet capability)")
        }
        if (!state.validated && !isP0ProbeAllowed) {
            return HttpCallResult(0, "", 0L, 0L, 0L, "Unvalidated link (captive/stall)")
        }

        val survival = state.is2gSurvivalActive
        sharedDispatcher.maxRequestsPerHost = if (survival) 1 else 2

        val isWifi = state.transport == NetworkMonitor.TransportKind.WIFI
        val client = if (readTimeoutSecOverride == null) {
            when {
                isWifi && survival && idempotent -> wifiSurvIdemp
                isWifi && survival -> wifiSurvNonIdemp
                isWifi && idempotent -> wifiStdIdemp
                isWifi -> wifiStdNonIdemp
                survival && idempotent -> cellSurvIdemp
                survival -> cellSurvNonIdemp
                idempotent -> cellStdIdemp
                else -> cellStdNonIdemp
            }
        } else {
            val base = if (isWifi) baseWifiClient else baseCellClient
            base.newBuilder().apply {
                retryOnConnectionFailure(idempotent)
                if (survival) {
                    connectTimeout(12, TimeUnit.SECONDS)
                    writeTimeout(15, TimeUnit.SECONDS)
                    val rSec = maxOf(18, readTimeoutSecOverride)
                    readTimeout(rSec.toLong(), TimeUnit.SECONDS)
                    callTimeout((rSec + 7).toLong(), TimeUnit.SECONDS)
                    socketFactory(survivalSocketFactory)
                } else {
                    connectTimeout(5, TimeUnit.SECONDS)
                    writeTimeout(6, TimeUnit.SECONDS)
                    val rSec = readTimeoutSecOverride.coerceAtLeast(8)
                    readTimeout(rSec.toLong(), TimeUnit.SECONDS)
                    callTimeout((rSec + 6).toLong(), TimeUnit.SECONDS)
                    socketFactory(standardSocketFactory)
                }
            }.build()
        }

        val rawBytes = jsonPayload?.toByteArray(StandardCharsets.UTF_8)
        var shouldGzip = false
        val bodyBytes = if (rawBytes != null) {
            if (rawBytes.size > 256) {
                val gz = gzipBytes(rawBytes)
                if (gz.size < rawBytes.size) {
                    shouldGzip = true
                    gz
                } else {
                    rawBytes
                }
            } else {
                rawBytes
            }
        } else null

        val reqBody = when {
            method == "GET" || method.equals("GET", true) -> null
            bodyBytes != null -> bodyBytes.toRequestBody(jsonMediaType)
            else -> emptyJsonBody
        }

        val rb = try {
            Request.Builder().url(url).apply {
                for ((k, v) in headers) {
                    val cleanKey = k.trim()
                    val cleanVal = v.replace('\r', ' ').replace('\n', ' ')
                    if (cleanKey.isNotEmpty()) header(cleanKey, cleanVal)
                }
            }
        } catch (e: IllegalArgumentException) {
            return HttpCallResult(0, "", 0L, 0L, 0L, "Invalid URL or header: ${e.message ?: "malformed"}")
        }
        if (shouldGzip) rb.header("Content-Encoding", "gzip")

        // Non-idempotent idle safety: separate per-pool idle timers (cellular 5s / wifi 25s)
        val nowMono = SystemClock.elapsedRealtime()
        val lastPoolUse = if (isWifi) lastWifiUseMonoMs else lastCellUseMonoMs
        val idleMs = nowMono - lastPoolUse
        val idleThreshold = if (isWifi) 25_000L else 5_000L
        if (!idempotent && lastPoolUse > 0L && idleMs > idleThreshold) {
            rb.header("Connection", "close")
        }

        when {
            method == "POST" -> rb.post(reqBody ?: emptyJsonBody)
            method == "GET" -> rb.get()
            method == "PUT" -> rb.put(reqBody ?: emptyJsonBody)
            method.equals("GET", true) -> rb.get()
            method.equals("PUT", true) -> rb.put(reqBody ?: emptyJsonBody)
            else -> rb.post(reqBody ?: emptyJsonBody)
        }

        val l7Tx = (bodyBytes?.size ?: 0).toLong() + 180L // approx L7 headers + payload
        return runTaggedCall(channel, client, rb.build(), l7Tx, survival, isWifi)
    }

    /**
     * Paced 1 KB chunked multipart upload for sendDocument so P0 OTPs preempt uploads in < 1s.
     */
    fun executePacedFileUpload(
        channel: ChannelType,
        url: String,
        formFields: Map<String, String>,
        fileFieldName: String,
        fileName: String,
        fileBytes: ByteArray,
        mimeType: String,
        hasPendingP0: () -> Boolean
    ): HttpCallResult {
        val state = networkMonitor.inspect()
        if (!state.connected) {
            return HttpCallResult(0, "", 0L, 0L, 0L, "Offline")
        }
        if (!state.validated) {
            return HttpCallResult(0, "", 0L, 0L, 0L, "Unvalidated link (captive/stall)")
        }
        val survival = state.is2gSurvivalActive
        val base = if (state.transport == NetworkMonitor.TransportKind.WIFI) baseWifiClient else baseCellClient
        val client = base.newBuilder().apply {
            retryOnConnectionFailure(true)
            connectTimeout(12, TimeUnit.SECONDS)
            writeTimeout(30, TimeUnit.SECONDS)
            readTimeout(20, TimeUnit.SECONDS)
            callTimeout(60, TimeUnit.SECONDS)
            socketFactory(if (survival) survivalSocketFactory else standardSocketFactory)
        }.build()

        val pacedFileBody = object : RequestBody() {
            override fun contentType(): MediaType = mimeType.toMediaType()
            override fun contentLength(): Long = fileBytes.size.toLong()
            override fun writeTo(sink: BufferedSink) {
                var offset = 0
                val chunk = 1024 // 1 KB chunks
                while (offset < fileBytes.size) {
                    if (survival && hasPendingP0()) {
                        // Release link immediately on 2G survival so P0 OTP can claim survivalGate
                        throw IOException("Yielded paced upload for pending P0 OTP")
                    }
                    val len = minOf(chunk, fileBytes.size - offset)
                    sink.write(fileBytes, offset, len)
                    sink.flush()
                    offset += len
                    if (survival && offset < fileBytes.size) {
                        SystemClock.sleep(40L)
                    }
                }
            }
        }

        val mp = MultipartBody.Builder().setType(MultipartBody.FORM).apply {
            for ((k, v) in formFields) addFormDataPart(k, v)
            addFormDataPart(fileFieldName, fileName, pacedFileBody)
        }.build()

        val req = try {
            Request.Builder().url(url).post(mp).build()
        } catch (e: IllegalArgumentException) {
            return HttpCallResult(0, "", 0L, 0L, 0L, "Invalid upload URL: ${e.message ?: "malformed"}")
        }
        val isWifi = state.transport == NetworkMonitor.TransportKind.WIFI
        return runTaggedCall(channel, client, req, fileBytes.size.toLong() + 300L, survival, isWifi)
    }

    private fun runTaggedCall(
        channel: ChannelType,
        client: OkHttpClient,
        request: Request,
        l7TxEstimate: Long,
        useSurvivalGate: Boolean,
        isWifiPool: Boolean
    ): HttpCallResult {
        var gateAcquired = false
        if (useSurvivalGate) {
            try {
                survivalGate.acquire()
                gateAcquired = true
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return HttpCallResult(0, "", 0L, 0L, 0L, "Interrupted waiting for 2G survival gate")
            }
        }
        val uid = Process.myUid()
        val tag = when (channel) {
            ChannelType.WEBHOOK -> 0x414C01
            ChannelType.TELEGRAM -> 0x414C02
            ChannelType.SMTP -> 0x414C03
            ChannelType.SMS -> 0x414C04
        }
        TrafficStats.setThreadStatsTag(tag)
        val startTx = safeUidTxBytes(uid)
        val startRx = safeUidRxBytes(uid)
        val t0 = SystemClock.elapsedRealtime()
        return try {
            client.newCall(request).execute().use { resp ->
                val doneMono = SystemClock.elapsedRealtime()
                if (isWifiPool) lastWifiUseMonoMs = doneMono else lastCellUseMonoMs = doneMono
                networkMonitor.updateClockSkewFromHttpsDate(resp.header("Date"))

                val body = resp.body
                val bodyText = if (body != null) {
                    readAndDrainHygiene(body, resp.protocol)
                } else ""

                val endTx = safeUidTxBytes(uid)
                val endRx = safeUidRxBytes(uid)
                val l3l4 = ((endTx - startTx).coerceAtLeast(0L) + (endRx - startRx).coerceAtLeast(0L))
                    .let { if (it > 0L) it else (l7TxEstimate + bodyText.length) }
                val latency = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)

                AlarmsDatabase.getInstance(context).recordTelemetryDelta(
                    sentDelta = 0L,
                    failDelta = 0L,
                    latencyMs = 0L,
                    l3L4Bytes = l3l4,
                    l7Bytes = l7TxEstimate + bodyText.length
                )

                HttpCallResult(
                    code = resp.code,
                    bodyText = bodyText,
                    bytesL7 = l7TxEstimate + bodyText.length,
                    bytesL3L4 = l3l4,
                    latencyMs = latency
                )
            }
        } catch (e: IOException) {
            val latency = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
            val endTx = safeUidTxBytes(uid)
            val endRx = safeUidRxBytes(uid)
            val l3l4 = (endTx - startTx).coerceAtLeast(0L) + (endRx - startRx).coerceAtLeast(0L)
            HttpCallResult(
                code = 0,
                bodyText = "",
                bytesL7 = l7TxEstimate,
                bytesL3L4 = l3l4,
                latencyMs = latency,
                ioError = "${e.javaClass.simpleName}: ${e.message ?: "I/O error"}"
            )
        } catch (e: IllegalArgumentException) {
            val latency = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
            HttpCallResult(
                code = 0,
                bodyText = "",
                bytesL7 = l7TxEstimate,
                bytesL3L4 = 0L,
                latencyMs = latency,
                ioError = "IllegalArgumentException: ${e.message ?: "invalid request"}"
            )
        } finally {
            TrafficStats.clearThreadStatsTag()
            if (gateAcquired) {
                survivalGate.release()
            }
        }
    }

    /**
     * HTTP/1.1 < 4 KB clean drain so sockets return to pool; HTTP/2 closes stream cleanly (RST_STREAM keeps TCP/TLS alive).
     */
    private fun readAndDrainHygiene(body: ResponseBody, protocol: Protocol): String {
        val len = body.contentLength()
        if (protocol == Protocol.HTTP_1_1 && len in 0L..4096L) {
            return try {
                body.string()
            } catch (_: Throwable) {
                ""
            }
        }
        return try {
            val src = body.source()
            val buf = Buffer()
            var total = 0L
            while (total < 16_384L) {
                val read = src.read(buf, 2048L)
                if (read == -1L) break
                total += read
            }
            buf.readUtf8()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun gzipBytes(raw: ByteArray): ByteArray {
        val out = Buffer()
        GzipSink(out).buffer().use { gzip ->
            gzip.write(raw)
        }
        return out.readByteArray()
    }

    private fun safeUidTxBytes(uid: Int): Long {
        val v = TrafficStats.getUidTxBytes(uid)
        return if (v == TrafficStats.UNSUPPORTED.toLong()) 0L else v
    }

    private fun safeUidRxBytes(uid: Int): Long {
        val v = TrafficStats.getUidRxBytes(uid)
        return if (v == TrafficStats.UNSUPPORTED.toLong()) 0L else v
    }
}
