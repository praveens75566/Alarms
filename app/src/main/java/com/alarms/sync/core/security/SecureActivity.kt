package com.alarms.sync.core.security

import android.app.Activity
import android.os.Bundle
import android.view.WindowManager
import com.alarms.sync.BuildConfig
import com.alarms.sync.R
import com.alarms.sync.core.model.AppThemeMode
import com.alarms.sync.core.storage.AlarmsDatabase

/**
 * Hardened base Activity enforcing FLAG_SECURE in release builds (debug/emulator previews remain
 * visible instead of blacking out virtual display streams), zero-white-flash theme application,
 * and Auto-Lock lifecycle tracking without losing UI drafts.
 */
abstract class SecureActivity : Activity() {

    protected var appliedThemeMode: AppThemeMode = AppThemeMode.OBSIDIAN
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        val snap = try {
            AlarmsDatabase.peekConfigSafe(this)
        } catch (_: Throwable) {
            null
        }
        appliedThemeMode = snap?.themeMode ?: AppThemeMode.OBSIDIAN
        setTheme(
            when (appliedThemeMode) {
                AppThemeMode.OBSIDIAN -> R.style.Theme_Alarms_Obsidian
                AppThemeMode.AMOLED -> R.style.Theme_Alarms_Amoled
                AppThemeMode.LIGHT -> R.style.Theme_Alarms_Light
            }
        )
        super.onCreate(savedInstanceState)
        if (!BuildConfig.DEBUG) {
            try {
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } catch (_: Throwable) {
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val snap = AlarmsDatabase.peekConfigSafe(this)
        if (PinManager.hasPin(this)) {
            PinManager.evaluateAutoLockOnResume(snap.pinAutoLockSec)
        }
        onLockStateChanged(PinManager.hasPin(this) && !PinManager.isUnlocked)
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            PinManager.onAppBackgrounded()
        }
    }

    protected open fun onLockStateChanged(locked: Boolean) {}
}
