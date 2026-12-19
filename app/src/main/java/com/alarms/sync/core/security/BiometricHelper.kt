package com.alarms.sync.core.security

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import com.alarms.sync.R

/**
 * Strictly API-branched native android.hardware.biometrics.BiometricPrompt helper:
 * - API 28: checks FEATURE_FINGERPRINT + setNegativeButton("Use PIN") (never touches BiometricManager)
 * - API 29: BiometricManager.canAuthenticate()
 * - API 30-31+: BiometricManager.canAuthenticate(BIOMETRIC_STRONG or BIOMETRIC_WEAK)
 */
object BiometricHelper {

    @Volatile
    private var activeSignal: CancellationSignal? = null

    fun cancelActive() {
        try {
            activeSignal?.cancel()
        } catch (_: Throwable) {
        } finally {
            activeSignal = null
        }
    }

    fun isBiometricAvailable(context: Context): Boolean {
        return try {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                    val bm = context.getSystemService(BiometricManager::class.java) ?: return false
                    val res = bm.canAuthenticate(
                        BiometricManager.Authenticators.BIOMETRIC_STRONG or
                            BiometricManager.Authenticators.BIOMETRIC_WEAK
                    )
                    res == BiometricManager.BIOMETRIC_SUCCESS
                }
                Build.VERSION.SDK_INT == Build.VERSION_CODES.Q -> {
                    val bm = context.getSystemService(BiometricManager::class.java) ?: return false
                    @Suppress("DEPRECATION")
                    val res = bm.canAuthenticate()
                    res == BiometricManager.BIOMETRIC_SUCCESS
                }
                else -> {
                    context.packageManager.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT)
                }
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun authenticate(
        activity: Activity,
        onSuccess: () -> Unit,
        onFallbackToPin: () -> Unit
    ) {
        if (!isBiometricAvailable(activity)) {
            onFallbackToPin()
            return
        }
        cancelActive()
        val cancellation = CancellationSignal()
        activeSignal = cancellation
        val builder = BiometricPrompt.Builder(activity)
            .setTitle(activity.getString(R.string.pin_biometric_title))
            .setSubtitle(activity.getString(R.string.pin_biometric_subtitle))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.BIOMETRIC_WEAK
            )
            builder.setNegativeButton(
                activity.getString(R.string.pin_use_pin),
                activity.mainExecutor
            ) { _, _ ->
                activeSignal = null
                onFallbackToPin()
            }
        } else {
            builder.setNegativeButton(
                activity.getString(R.string.pin_use_pin),
                activity.mainExecutor
            ) { _, _ ->
                activeSignal = null
                onFallbackToPin()
            }
        }

        val prompt = builder.build()
        try {
            prompt.authenticate(
                cancellation,
                activity.mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                        if (activeSignal === cancellation) activeSignal = null
                        PinManager.unlockFromBiometric()
                        onSuccess()
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        if (activeSignal === cancellation) activeSignal = null
                        onFallbackToPin()
                    }

                    override fun onAuthenticationFailed() {
                        // Prompt stays open for retry
                    }
                }
            )
        } catch (_: Throwable) {
            if (activeSignal === cancellation) activeSignal = null
            onFallbackToPin()
        }
    }
}
