package com.alarms.sync

import com.alarms.sync.channels.SmtpChannel
import com.alarms.sync.core.model.SmsSimSelection
import com.alarms.sync.core.model.SmtpAuthMode
import com.alarms.sync.core.model.SmtpSecurityMode
import com.alarms.sync.core.model.WebhookAuthType
import com.alarms.sync.core.model.WebhookFormat
import com.alarms.sync.remote.telegram.CmdHolders
import com.alarms.sync.ui.ChannelModals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Round2AuditFixesTest {

    @Test
    fun smtpPrivateLanCheckEnforcesRfc1918() {
        assertTrue(SmtpChannel.isPrivateLanHostCheck("localhost"))
        assertTrue(SmtpChannel.isPrivateLanHostCheck("nas.local"))
        assertTrue(SmtpChannel.isPrivateLanHostCheck("192.168.1.25"))
        assertTrue(SmtpChannel.isPrivateLanHostCheck("10.0.4.9"))
        assertTrue(SmtpChannel.isPrivateLanHostCheck("172.16.0.1"))
        assertTrue(SmtpChannel.isPrivateLanHostCheck("172.31.255.254"))

        assertFalse(SmtpChannel.isPrivateLanHostCheck("172.15.255.255"))
        assertFalse(SmtpChannel.isPrivateLanHostCheck("172.32.0.1"))
        assertFalse(SmtpChannel.isPrivateLanHostCheck("172.64.155.1"))
        assertFalse(SmtpChannel.isPrivateLanHostCheck("smtp.gmail.com"))
    }

    @Test
    fun channelChangedHelpersDetectCredentialAndEndpointEdits() {
        assertFalse(
            ChannelModals.webhookChanged(
                "https://a.example/hook", "https://a.example/hook",
                "POST", "POST",
                WebhookAuthType.BEARER, WebhookAuthType.BEARER,
                "X-API-Key", "X-API-Key",
                WebhookFormat.STANDARD_JSON, WebhookFormat.STANDARD_JSON,
                false, false,
                "", "",
                "tok", "tok",
                "", ""
            )
        )
        assertTrue(
            ChannelModals.webhookChanged(
                "https://a.example/hook", "https://b.example/hook",
                "POST", "POST",
                WebhookAuthType.BEARER, WebhookAuthType.BEARER,
                "X-API-Key", "X-API-Key",
                WebhookFormat.STANDARD_JSON, WebhookFormat.STANDARD_JSON,
                false, false,
                "", "",
                "tok", "tok",
                "", ""
            )
        )

        assertFalse(ChannelModals.telegramChanged("t", "t", "1", "1", "2", "2", 0, 0))
        assertTrue(ChannelModals.telegramChanged("t", "t2", "1", "1", "2", "2", 0, 0))

        assertFalse(ChannelModals.smsChanged("+1555", "+1555", SmsSimSelection.MATCH_INCOMING, SmsSimSelection.MATCH_INCOMING))
        assertTrue(ChannelModals.smsChanged("+1555", "+1666", SmsSimSelection.MATCH_INCOMING, SmsSimSelection.MATCH_INCOMING))

        assertFalse(
            ChannelModals.smtpChanged(
                "smtp.example.com", "smtp.example.com",
                465, 465,
                SmtpSecurityMode.IMPLICIT_TLS, SmtpSecurityMode.IMPLICIT_TLS,
                SmtpAuthMode.AUTO, SmtpAuthMode.AUTO,
                "u", "u",
                "f@e.com", "f@e.com",
                "t@e.com", "t@e.com",
                "p", "p"
            )
        )
        assertTrue(
            ChannelModals.smtpChanged(
                "smtp.example.com", "smtp.example.com",
                465, 587,
                SmtpSecurityMode.IMPLICIT_TLS, SmtpSecurityMode.STARTTLS,
                SmtpAuthMode.AUTO, SmtpAuthMode.AUTO,
                "u", "u",
                "f@e.com", "f@e.com",
                "t@e.com", "t@e.com",
                "p", "p"
            )
        )
    }

    @Test
    fun cmdHoldersSplitsMultipleSpacesWithCachedRegex() {
        val parsed = CmdHolders.parseCommand("/del@mybot   last\t10   min", "mybot")
        assertEquals("del", parsed?.command)
        assertEquals(listOf("last", "10", "min"), parsed?.tokens)

        val ignored = CmdHolders.parseCommand("/status@otherbot", "mybot")
        assertNull(ignored)
    }
}
