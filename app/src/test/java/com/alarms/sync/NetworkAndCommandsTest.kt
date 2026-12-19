package com.alarms.sync

import com.alarms.sync.core.net.StaleDns
import com.alarms.sync.core.net.TelegramRateLimiter
import com.alarms.sync.remote.telegram.CmdHolders
import org.junit.Assert.*
import org.junit.Test
import java.net.Inet6Address
import java.net.InetAddress

class NetworkAndCommandsTest {

    @Test
    fun staleDns_nat64PermittedAndPrivateBlockedUnlessLan() {
        val nat64 = InetAddress.getByName("64:ff9b::102:304")
        assertTrue(StaleDns.isNat64WellKnown(nat64))
        assertTrue(StaleDns.isPublicOrNat64Address(nat64, allowLan = false))

        val rfc1918 = InetAddress.getByName("192.168.1.50")
        assertFalse(StaleDns.isPublicOrNat64Address(rfc1918, allowLan = false))
        assertTrue(StaleDns.isPublicOrNat64Address(rfc1918, allowLan = true))

        val cgnat = InetAddress.getByName("100.64.0.12")
        assertFalse(StaleDns.isPublicOrNat64Address(cgnat, allowLan = false))

        val publicV4 = InetAddress.getByName("1.1.1.1")
        assertTrue(StaleDns.isPublicOrNat64Address(publicV4, allowLan = false))

        val sortedV6First = StaleDns.sortAddressesByFamily(listOf(publicV4, nat64), "v6")
        assertTrue(sortedV6First.first() is Inet6Address)
    }

    @Test
    fun cmdHolders_botTargetingDurationAndCsvInjection() {
        val mine = CmdHolders.parseCommand("/status@alarms_relay_bot extra", "alarms_relay_bot")
        assertNotNull(mine)
        assertEquals("status", mine!!.command)
        assertEquals("extra", mine.argsRaw)

        val other = CmdHolders.parseCommand("/status@other_bot", "alarms_relay_bot")
        assertNull(other)

        assertEquals(600_000L, CmdHolders.parseDurationMs("10m"))
        assertEquals(7_200_000L, CmdHolders.parseDurationMs("2h"))
        assertNull(CmdHolders.parseDurationMs("abc"))

        assertEquals("\"'=cmd|' /C calc'!A0\"", CmdHolders.escapeCsvCell("=cmd|' /C calc'!A0"))
        assertEquals("\"'@SUM(1+1)\"", CmdHolders.escapeCsvCell("@SUM(1+1)"))
        assertEquals("\"Hello \"\"World\"\"\"", CmdHolders.escapeCsvCell("Hello \"World\""))
    }

    @Test
    fun telegramChunking_splitsAlongNewlinesUnderLimit() {
        val lines = (1..120).joinToString("\n") { "Line $it: " + "x".repeat(40) }
        val chunks = TelegramRateLimiter.chunkByNewlines(lines, 1_000)
        assertTrue(chunks.size >= 5)
        for (c in chunks) {
            assertTrue(c.length <= 1_000)
        }
        assertEquals(lines, chunks.joinToString(""))
    }
}
