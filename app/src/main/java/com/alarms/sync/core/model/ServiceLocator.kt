package com.alarms.sync.core.model

import android.content.Context
import com.alarms.sync.channels.SmsChannel
import com.alarms.sync.channels.SmtpChannel
import com.alarms.sync.channels.TelegramChannel
import com.alarms.sync.channels.WebhookChannel
import com.alarms.sync.core.net.NetEngine
import com.alarms.sync.core.net.NetworkMonitor
import com.alarms.sync.engine.routing.OutboxDispatcher

/**
 * Zero-reflection process-wide lazy ServiceLocator.
 */
object ServiceLocator {
    @Volatile private var networkMonitor: NetworkMonitor? = null
    @Volatile private var netEngine: NetEngine? = null
    @Volatile private var webhookChannel: WebhookChannel? = null
    @Volatile private var telegramChannel: TelegramChannel? = null
    @Volatile private var smsChannel: SmsChannel? = null
    @Volatile private var smtpChannel: SmtpChannel? = null
    @Volatile private var outboxDispatcher: OutboxDispatcher? = null

    fun networkMonitor(ctx: Context): NetworkMonitor =
        networkMonitor ?: synchronized(this) {
            networkMonitor ?: NetworkMonitor(ctx.applicationContext).also { networkMonitor = it }
        }

    fun netEngine(ctx: Context): NetEngine =
        netEngine ?: synchronized(this) {
            netEngine ?: NetEngine(ctx.applicationContext, networkMonitor(ctx)).also { netEngine = it }
        }

    fun webhookChannel(ctx: Context): WebhookChannel =
        webhookChannel ?: synchronized(this) {
            webhookChannel ?: WebhookChannel(ctx.applicationContext, netEngine(ctx)).also { webhookChannel = it }
        }

    fun telegramChannel(ctx: Context): TelegramChannel =
        telegramChannel ?: synchronized(this) {
            telegramChannel ?: TelegramChannel(ctx.applicationContext, netEngine(ctx)).also { telegramChannel = it }
        }

    fun smsChannel(ctx: Context): SmsChannel =
        smsChannel ?: synchronized(this) {
            smsChannel ?: SmsChannel(ctx.applicationContext).also { smsChannel = it }
        }

    fun smtpChannel(ctx: Context): SmtpChannel =
        smtpChannel ?: synchronized(this) {
            smtpChannel ?: SmtpChannel(ctx.applicationContext, netEngine(ctx)).also { smtpChannel = it }
        }

    fun outboxDispatcher(ctx: Context): OutboxDispatcher =
        outboxDispatcher ?: synchronized(this) {
            outboxDispatcher ?: OutboxDispatcher(ctx.applicationContext).also { outboxDispatcher = it }
        }
}
