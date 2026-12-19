package com.alarms.sync

import com.alarms.sync.channels.SmtpChannel
import com.alarms.sync.core.model.ChannelType
import com.alarms.sync.core.model.ConfigSnapshot
import com.alarms.sync.core.model.RoutingRule
import com.alarms.sync.core.net.StaleDns
import com.alarms.sync.engine.routing.RoutingEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class Round4AuditFixesTest {

    @Test
    fun routing_unmatchedMessageDoesNotForwardWhenFilterMisses() {
        val cfg = ConfigSnapshot(
            webhookEnabled = true,
            webhookUrl = "https://example.com/hook",
            tgEnabled = true,
            tgChatId = "123456789",
            routingRules = listOf(
                RoutingRule(
                    id = "bank_only",
                    name = "Bank Only",
                    enabled = true,
                    senderFilter = "HDFCBK",
                    keywordFilter = "OTP",
                    simFilter = 0,
                    targetChannels = emptySet(), // catch-all for matched rule
                    priorityOverride = null,
                    quietHoursBypassOtp = true,
                    maskRegex = ""
                )
            )
        )
        val miss = RoutingEngine.simulateDryRun(cfg, "PROMO-SMS", "50% off sale today", 1)
        assertTrue(miss.matchedRules.isEmpty())
        assertTrue(miss.destinations.isEmpty())

        val hit = RoutingEngine.simulateDryRun(cfg, "VM-HDFCBK", "Your OTP is 492817", 1)
        assertEquals(listOf("Bank Only"), hit.matchedRules)
        assertEquals(setOf(ChannelType.WEBHOOK, ChannelType.TELEGRAM), hit.destinations)
    }

    @Test
    fun staleDns_validatesEmbeddedIpv4InsideNat64Prefix() {
        assertTrue(StaleDns.isPublicOrNat64Address(InetAddress.getByName("64:ff9b::102:304"), allowLan = false))
        assertFalse(StaleDns.isPublicOrNat64Address(InetAddress.getByName("64:ff9b::127.0.0.1"), allowLan = false))
        assertFalse(StaleDns.isPublicOrNat64Address(InetAddress.getByName("64:ff9b::169.254.169.254"), allowLan = false))
        assertFalse(StaleDns.isPublicOrNat64Address(InetAddress.getByName("64:ff9b::192.168.1.1"), allowLan = false))
        assertFalse(StaleDns.isPublicOrNat64Address(InetAddress.getByName("64:ff9b::10.0.0.1"), allowLan = false))
        assertTrue(StaleDns.isPublicOrNat64Address(InetAddress.getByName("64:ff9b::192.168.1.1"), allowLan = true))
    }

    @Test
    fun smtp_sanitizesCrLfAndDistinguishesPrivateLanHosts() {
        assertEquals(
            "alerts@example.comBcc: attacker@evil.com",
            SmtpChannel.sanitizeHeaderValue("alerts@example.com\r\nBcc: attacker@evil.com\n")
        )
        assertTrue(SmtpChannel.isPrivateLanHostCheck("localhost"))
        assertTrue(SmtpChannel.isPrivateLanHostCheck("relay.local"))
        assertTrue(SmtpChannel.isPrivateLanHostCheck("192.168.1.50"))
        assertTrue(SmtpChannel.isPrivateLanHostCheck("10.0.0.5"))
        assertTrue(SmtpChannel.isPrivateLanHostCheck("172.16.0.1"))
        assertFalse(SmtpChannel.isPrivateLanHostCheck("172.32.0.1"))
        assertFalse(SmtpChannel.isPrivateLanHostCheck("ntfy.sh"))
        assertFalse(SmtpChannel.isPrivateLanHostCheck("api.telegram.org"))
    }
}
