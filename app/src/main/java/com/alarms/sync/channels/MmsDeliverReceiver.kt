package com.alarms.sync.channels

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

import android.provider.Telephony

/**
 * ROLE_SMS Component 2: Required WAP_PUSH_DELIVER receiver.
 * MMS reception is intentionally disabled while Alarms acts as Default SMS App.
 */
class MmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION) return
        // Intentional no-op per specification: MMS reception is not used by Alarms relay
    }
}
