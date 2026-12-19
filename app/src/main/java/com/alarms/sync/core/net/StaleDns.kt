package com.alarms.sync.core.net

import android.content.Context
import android.os.SystemClock
import com.alarms.sync.core.storage.AlarmsDatabase
import okhttp3.Dns
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

/**
 * Network-fingerprinted, Captive-Portal-safe & NAT64-aware StaleDns:
 * - Keyed by (hostname, networkFingerprint)
 * - Tracks lastWorkingFamily ("v6" vs "v4") per network
 * - 15s NXDOMAIN negative cache
 * - Persists to SQLite dns_cache ONLY when NET_CAPABILITY_VALIDATED == true
 * - Rejects RFC 1918 / loopback / link-local / CGNAT for public hostnames (unless explicit LAN webhook)
 * - Explicitly permits RFC 6052 well-known NAT64 addresses (64:ff9b::/96)
 */
class StaleDns(
    private val context: Context,
    private val networkMonitor: NetworkMonitor,
    private val resolver: (String) -> List<InetAddress> = { host -> InetAddress.getAllByName(host).toList() }
) : Dns {

    private data class MemEntry(
        val addresses: List<InetAddress>,
        val lastFamily: String,
        val expiresMonoMs: Long,
        val negative: Boolean
    )

    private val memCache = ConcurrentHashMap<String, MemEntry>()
    @Volatile
    var allowPrivateLanHosts: Boolean = false

    private val lanHosts = ConcurrentHashMap.newKeySet<String>()

    fun registerExplicitLanHost(host: String) {
        if (host.isNotBlank()) lanHosts.add(host.lowercase())
    }

    fun reportWorkingAddress(host: String, addr: InetAddress) {
        val fp = networkMonitor.currentNetworkFingerprint()
        val fam = if (addr is Inet6Address) "v6" else "v4"
        val key = "${host.lowercase()}|$fp"
        val cur = memCache[key]
        if (cur != null && cur.lastFamily != fam) {
            memCache[key] = cur.copy(lastFamily = fam)
            if (networkMonitor.isValidated()) {
                try {
                    val ips = cur.addresses.joinToString(",") { it.hostAddress ?: "" }
                    AlarmsDatabase.getInstance(context).putDnsCache(
                        host.lowercase(),
                        fp,
                        ips,
                        fam,
                        cur.expiresMonoMs,
                        false
                    )
                } catch (_: Throwable) {
                }
            }
        }
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val host = hostname.trim().lowercase()
        if (host.isEmpty()) throw UnknownHostException("Empty host")

        // Literal IP fast-path
        if (isIpLiteral(host)) {
            val addr = InetAddress.getByName(host)
            val allowLan = allowPrivateLanHosts || lanHosts.contains(host)
            if (!isPublicOrNat64Address(addr, allowLan)) {
                throw UnknownHostException("Blocked non-public literal IP for $host")
            }
            return listOf(addr)
        }

        val fp = networkMonitor.currentNetworkFingerprint()
        val key = "$host|$fp"
        val nowMono = SystemClock.elapsedRealtime()
        val allowLan = allowPrivateLanHosts || lanHosts.contains(host)

        // 1. Check in-RAM cache
        val mem = memCache[key]
        if (mem != null && mem.expiresMonoMs > nowMono) {
            if (mem.negative) throw UnknownHostException("Cached NXDOMAIN for $host")
            val addrs = mem.addresses
            if (addrs.size == 1 && isPublicOrNat64Address(addrs[0], allowLan)) {
                return addrs
            }
            val filtered = addrs.filter { isPublicOrNat64Address(it, allowLan) }
            val sorted = sortAddressesByFamily(filtered, mem.lastFamily)
            if (sorted.isNotEmpty()) return sorted
        }

        // 2. Check SQLite dns_cache if validated or stale fallback needed
        var dbRecord: AlarmsDatabase.DnsCacheRecord? = null
        try {
            dbRecord = AlarmsDatabase.getInstance(context).getDnsCache(host, fp)
            if (dbRecord != null && dbRecord.expiresMonoMs > nowMono) {
                if (dbRecord.negative) throw UnknownHostException("DB cached NXDOMAIN for $host")
                val parsed = parseIpsCsv(dbRecord.ipsCsv, allowLan)
                if (parsed.isNotEmpty()) {
                    memCache[key] = MemEntry(parsed, dbRecord.lastFamily, dbRecord.expiresMonoMs, false)
                    return sortAddressesByFamily(parsed, dbRecord.lastFamily)
                }
            }
        } catch (uhe: UnknownHostException) {
            throw uhe
        } catch (_: Throwable) {
        }

        // 3. System DNS resolution
        return try {
            val raw = resolver(host)
            val filtered = raw.filter { isPublicOrNat64Address(it, allowLan) }
            if (filtered.isEmpty()) {
                // Likely captive portal hijack or private-only DNS response
                throw UnknownHostException("Captive-portal/private IP rejected for $host")
            }
            val prefFamily = mem?.lastFamily ?: dbRecord?.lastFamily ?: detectPreferredFamily(filtered)
            val sorted = sortAddressesByFamily(filtered, prefFamily)
            val expires = nowMono + TTL_POSITIVE_MS
            putMemEntry(key, MemEntry(sorted, prefFamily, expires, false), nowMono)
            if (networkMonitor.isValidated()) {
                try {
                    val csv = sorted.joinToString(",") { it.hostAddress ?: "" }
                    AlarmsDatabase.getInstance(context).putDnsCache(host, fp, csv, prefFamily, expires, false)
                } catch (_: Throwable) {
                }
            }
            sorted
        } catch (e: UnknownHostException) {
            // Serve stale validated cache if available (offline/flaky DNS rescue)
            if (mem != null && !mem.negative && mem.addresses.isNotEmpty()) {
                return sortAddressesByFamily(mem.addresses, mem.lastFamily)
            }
            if (dbRecord != null && !dbRecord.negative) {
                val stale = parseIpsCsv(dbRecord.ipsCsv, allowLan)
                if (stale.isNotEmpty()) {
                    return sortAddressesByFamily(stale, dbRecord.lastFamily)
                }
            }
            // Cache NXDOMAIN for 15s
            val negExp = nowMono + TTL_NEGATIVE_MS
            putMemEntry(key, MemEntry(emptyList(), "v4", negExp, true), nowMono)
            if (networkMonitor.isValidated()) {
                try {
                    AlarmsDatabase.getInstance(context).putDnsCache(host, fp, "", "v4", negExp, true)
                } catch (_: Throwable) {
                }
            }
            throw e
        }
    }

    private fun detectPreferredFamily(list: List<InetAddress>): String {
        val hasV6 = list.any { it is Inet6Address }
        val hasV4 = list.any { it is Inet4Address }
        return if (hasV6 && !hasV4) "v6" else "v4"
    }

    private fun parseIpsCsv(csv: String, allowLan: Boolean): List<InetAddress> {
        if (csv.isBlank()) return emptyList()
        val out = ArrayList<InetAddress>()
        for (part in csv.split(',')) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            try {
                val addr = InetAddress.getByName(trimmed)
                if (isPublicOrNat64Address(addr, allowLan)) out.add(addr)
            } catch (_: Throwable) {
            }
        }
        return out
    }

    private fun putMemEntry(key: String, entry: MemEntry, nowMono: Long) {
        if (memCache.size >= MAX_MEM_ENTRIES) {
            val it = memCache.entries.iterator()
            while (it.hasNext()) {
                if (it.next().value.expiresMonoMs <= nowMono) it.remove()
            }
            if (memCache.size >= MAX_MEM_ENTRIES) {
                memCache.clear()
            }
        }
        memCache[key] = entry
    }

    companion object {
        const val TTL_POSITIVE_MS = 5 * 60_000L
        const val TTL_NEGATIVE_MS = 15_000L
        private const val MAX_MEM_ENTRIES = 64

        fun isIpLiteral(host: String): Boolean {
            if (host.isEmpty()) return false
            if (host.indexOf(':') >= 0) return true
            var dots = 0
            var num = 0
            var digits = 0
            for (i in 0 until host.length) {
                val ch = host[i]
                if (ch == '.') {
                    if (digits == 0 || dots == 3) return false
                    dots++
                    num = 0
                    digits = 0
                } else if (ch in '0'..'9') {
                    num = num * 10 + (ch - '0')
                    if (num > 255) return false
                    digits++
                    if (digits > 3) return false
                } else {
                    return false
                }
            }
            return dots == 3 && digits > 0
        }

        /**
         * Explicitly allows RFC 6052 well-known NAT64 (64:ff9b::/96).
         * Rejects RFC 1918, loopback, link-local (fe80::/10, 169.254/16), and CGNAT (100.64/10)
         * unless allowLan == true.
         */
        fun isPublicOrNat64Address(addr: InetAddress, allowLan: Boolean): Boolean {
            if (isNat64WellKnown(addr)) {
                val embeddedV4 = InetAddress.getByAddress(addr.address.copyOfRange(12, 16))
                return isPublicOrNat64Address(embeddedV4, allowLan)
            }
            if (addr.isAnyLocalAddress || addr.isMulticastAddress) return false
            if (addr.isLoopbackAddress || addr.isLinkLocalAddress) return allowLan

            val bytes = addr.address
            if (bytes.size == 4) {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                // RFC 1918: 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16
                val isRfc1918 = (b0 == 10) ||
                    (b0 == 172 && b1 in 16..31) ||
                    (b0 == 192 && b1 == 168)
                // CGNAT: 100.64.0.0/10
                val isCgnat = (b0 == 100 && b1 in 64..127)
                // Link-local 169.254.0.0/16
                val isLinkLocal4 = (b0 == 169 && b1 == 254)
                if (isRfc1918 || isCgnat || isLinkLocal4) return allowLan
                return b0 != 0
            } else if (bytes.size == 16) {
                // ULA fc00::/7
                val b0 = bytes[0].toInt() and 0xFF
                val isUla = (b0 and 0xFE) == 0xFC
                if (isUla) return allowLan
                return true
            }
            return false
        }

        fun isNat64WellKnown(addr: InetAddress): Boolean {
            if (addr !is Inet6Address) return false
            val b = addr.address
            if (b.size != 16) return false
            // 64:ff9b::/96 -> bytes 0..11 == 00 64 ff 9b 00 00 00 00 00 00 00 00
            return b[0] == 0x00.toByte() &&
                b[1] == 0x64.toByte() &&
                b[2] == 0xFF.toByte() &&
                b[3] == 0x9B.toByte() &&
                b[4] == 0x00.toByte() &&
                b[5] == 0x00.toByte() &&
                b[6] == 0x00.toByte() &&
                b[7] == 0x00.toByte() &&
                b[8] == 0x00.toByte() &&
                b[9] == 0x00.toByte() &&
                b[10] == 0x00.toByte() &&
                b[11] == 0x00.toByte()
        }

        fun sortAddressesByFamily(list: List<InetAddress>, preferredFamily: String): List<InetAddress> {
            if (list.size <= 1) return list
            val preferV6 = preferredFamily == "v6"
            return list.sortedBy { addr ->
                val isV6 = addr is Inet6Address
                if (preferV6) {
                    if (isV6) 0 else 1
                } else {
                    if (!isV6) 0 else 1
                }
            }
        }
    }
}
