package com.alarms.sync.channels

import android.app.Service
import android.content.Intent
import android.os.IBinder

/**
 * ROLE_SMS Component 4: Required RESPOND_VIA_MESSAGE headless service.
 */
class HeadlessSmsSendService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stopSelf(startId)
        return START_NOT_STICKY
    }
}
