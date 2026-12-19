package com.alarms.sync.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewStub
import android.widget.Button
import android.widget.LinearLayout
import com.alarms.sync.core.model.ThreadRegistry
import com.alarms.sync.core.security.BiometricHelper
import com.alarms.sync.core.security.PinManager
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.databinding.ViewPinOverlayBinding

class PinGateController(
    private val activity: Activity,
    private val stub: ViewStub,
    private val mainContentContainer: View
) {
    private var binding: ViewPinOverlayBinding? = null
    private val enteredDigits = StringBuilder(8)
    private val handler = Handler(Looper.getMainLooper())
    private var isChangeMode = false
    private var verifying = false
    private var onUnlockedCallback: (() -> Unit)? = null
    private var onPinChangedCallback: (() -> Unit)? = null
    private var bioAttemptedThisLock = false
    private var activePalette: ThemePalette? = null
    private var dotViews: List<View> = emptyList()
    private var dotFilledDrawable: Drawable? = null
    private var dotEmptyDrawable: Drawable? = null
    private var lastRenderedDotCount: Int = -1

    fun isOverlayVisible(): Boolean = binding?.pinOverlayRoot?.visibility == View.VISIBLE

    fun showUnlock(onUnlocked: () -> Unit) {
        onUnlockedCallback = onUnlocked
        isChangeMode = false
        bioAttemptedThisLock = false
        enteredDigits.setLength(0)

        val b = ensureInflated()
        val cfg = AlarmsDatabase.peekConfigSafe(activity)
        val palette = UiHelpers.resolvePalette(activity, cfg.themeMode)
        applyShellPalette(b, palette)
        b.tvPinTitle.text = "ALARMS LOCKED"
        b.tvPinSubtitle.text = "Enter 4–8 digit offline PIN"
        b.btnPinUnlock.text = "UNLOCK"
        b.tvPinError.text = ""
        lastRenderedDotCount = 0

        val remMs = PinManager.getLockoutRemainingMs(activity)
        val lockoutActive = remMs > 0L
        val canBio = cfg.biometricEnabled && BiometricHelper.isBiometricAvailable(activity)
        setBioOrClearLabel(b, if (canBio && !lockoutActive) "BIO" else "CLR")

        mainContentContainer.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        b.pinOverlayRoot.visibility = View.VISIBLE
        b.pinOverlayRoot.bringToFront()
        updatePillsAndLockout(b, precomputedRemMs = remMs, precomputedCanBio = canBio)

        if (canBio && !lockoutActive && !bioAttemptedThisLock) {
            bioAttemptedThisLock = true
            triggerBiometric()
        }
    }

    fun showChangePin(onDone: () -> Unit) {
        onPinChangedCallback = onDone
        isChangeMode = true
        enteredDigits.setLength(0)

        val b = ensureInflated()
        val cfg = AlarmsDatabase.peekConfigSafe(activity)
        val palette = UiHelpers.resolvePalette(activity, cfg.themeMode)
        applyShellPalette(b, palette)
        b.tvPinTitle.text = "CHANGE OFFLINE PIN"
        b.tvPinSubtitle.text = "Enter new 4–8 digit PIN"
        b.btnPinUnlock.text = "SAVE NEW PIN"
        setBioOrClearLabel(b, "CLR")
        b.tvPinError.text = ""
        lastRenderedDotCount = 0

        mainContentContainer.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        b.pinOverlayRoot.visibility = View.VISIBLE
        b.pinOverlayRoot.bringToFront()
        updatePillsAndLockout(b)
    }

    fun hide() {
        BiometricHelper.cancelActive()
        handler.removeCallbacksAndMessages(null)
        enteredDigits.setLength(0)
        lastRenderedDotCount = -1
        binding?.pinOverlayRoot?.visibility = View.GONE
        mainContentContainer.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    }

    private fun setBioOrClearLabel(b: ViewPinOverlayBinding, desired: String) {
        if (b.keyBioOrClear.text.toString() != desired) {
            b.keyBioOrClear.text = desired
        }
    }

    private fun applyShellPalette(b: ViewPinOverlayBinding, palette: ThemePalette) {
        if (activePalette === palette) return
        activePalette = palette

        val stroke2 = UiHelpers.dp(activity, 2)
        dotFilledDrawable = UiHelpers.makeCircleDrawable(palette.accentBlue, palette.accentBlueBorder, stroke2)
        dotEmptyDrawable = UiHelpers.makeCircleDrawable(0, palette.borderStrong, stroke2)
        lastRenderedDotCount = -1

        b.pinOverlayRoot.setBackgroundColor(palette.canvas)
        b.flPinEmblem.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(palette.accentBlueDim)
            setStroke(UiHelpers.dp(activity, 1), palette.accentBlueBorder)
            cornerRadius = UiHelpers.dp(activity, 18).toFloat()
        }
        b.ivPinEmblem.imageTintList = UiHelpers.cachedColorStateList(palette.accentBlueText)
        b.tvPinTitle.setTextColor(palette.textPrimary)
        b.tvPinTitle.typeface = UiHelpers.fontUi(activity, 700)
        b.tvPinSubtitle.setTextColor(palette.textSecondary)
        b.tvPinSubtitle.typeface = UiHelpers.fontUi(activity, 400)
        b.tvPinError.setTextColor(palette.accentCrimsonText)
        b.tvPinError.typeface = UiHelpers.fontUi(activity, 500)
        UiHelpers.styleActionButton(activity, palette, b.btnPinUnlock, primary = true)

        val digits = listOf(b.key0, b.key1, b.key2, b.key3, b.key4, b.key5, b.key6, b.key7, b.key8, b.key9)
        for (btn in digits) {
            btn.background = UiHelpers.makeKeypadKeyDrawable(activity, palette)
            btn.setTextColor(palette.textPrimary)
            btn.typeface = UiHelpers.fontMono(activity, 500)
        }
        b.keyBioOrClear.background = UiHelpers.makeKeypadKeyDrawable(activity, palette)
        b.keyBioOrClear.setTextColor(palette.accentBlueText)
        b.keyBioOrClear.typeface = UiHelpers.fontUi(activity, 700)
        b.keyDel.background = UiHelpers.makeKeypadKeyDrawable(activity, palette)
        b.keyDel.setTextColor(palette.textSecondary)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindKeypadButton(btn: Button, onActivate: () -> Unit) {
        var feedbackPlayed = false
        btn.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    feedbackPlayed = true
                    UiHelpers.performKeypadTick(v)
                    UiHelpers.animateTapPop(v)
                }
                MotionEvent.ACTION_CANCEL -> feedbackPlayed = false
            }
            false
        }
        btn.setOnClickListener { v ->
            if (feedbackPlayed) {
                feedbackPlayed = false
            } else {
                UiHelpers.performKeypadTick(v)
                UiHelpers.animateTapPop(v)
            }
            onActivate()
        }
    }

    private fun ensureInflated(): ViewPinOverlayBinding {
        binding?.let { return it }
        val view = stub.inflate()
        val b = ViewPinOverlayBinding.bind(view)
        binding = b

        val dotSize = UiHelpers.dp(activity, 13)
        val dotMargin = UiHelpers.dp(activity, 7)
        b.llPinDots.removeAllViews()
        dotViews = List(8) {
            View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply {
                    setMargins(dotMargin, 0, dotMargin, 0)
                }
                visibility = View.GONE
            }.also { b.llPinDots.addView(it) }
        }

        val digitButtons: List<Pair<Button, Char>> = listOf(
            b.key0 to '0', b.key1 to '1', b.key2 to '2', b.key3 to '3',
            b.key4 to '4', b.key5 to '5', b.key6 to '6', b.key7 to '7',
            b.key8 to '8', b.key9 to '9'
        )
        for ((btn, ch) in digitButtons) {
            bindKeypadButton(btn) { appendDigit(ch) }
        }

        bindKeypadButton(b.keyDel) {
            if (enteredDigits.isNotEmpty()) {
                enteredDigits.deleteCharAt(enteredDigits.length - 1)
                updatePillsAndLockout(b)
            }
        }

        b.keyBioOrClear.setOnClickListener {
            UiHelpers.performKeypadTick(it)
            UiHelpers.animateTapPop(it)
            if (!isChangeMode && b.keyBioOrClear.text == "BIO") {
                if (PinManager.getLockoutRemainingMs(activity) > 0L) {
                    updatePillsAndLockout(b)
                } else {
                    triggerBiometric()
                }
            } else {
                enteredDigits.setLength(0)
                b.tvPinError.text = ""
                updatePillsAndLockout(b)
            }
        }

        b.btnPinUnlock.setOnClickListener {
            if (isChangeMode) {
                submitChangePin(b)
            } else {
                submitVerifyPin(b)
            }
        }
        return b
    }

    private fun appendDigit(ch: Char) {
        if (verifying) return
        val b = binding ?: return
        if (!isChangeMode && PinManager.getLockoutRemainingMs(activity) > 0L) {
            updatePillsAndLockout(b)
            return
        }
        if (enteredDigits.length < 8) {
            enteredDigits.append(ch)
            b.tvPinError.text = ""
            updatePillsAndLockout(b)
        }
    }

    private fun renderDots(b: ViewPinOverlayBinding, count: Int) {
        val filledBg = dotFilledDrawable
        val emptyBg = dotEmptyDrawable
        val displayCount = if (count == 0) 4 else count
        val prevCount = lastRenderedDotCount
        for (i in dotViews.indices) {
            val dot = dotViews[i]
            if (i < displayCount) {
                val filled = i < count
                val targetBg = if (filled) filledBg else emptyBg
                if (dot.background !== targetBg) dot.background = targetBg
                if (dot.visibility != View.VISIBLE) dot.visibility = View.VISIBLE
                if (filled && i == count - 1 && count > prevCount) {
                    UiHelpers.animateTapPop(dot)
                }
            } else if (dot.visibility != View.GONE) {
                dot.visibility = View.GONE
            }
        }
        lastRenderedDotCount = count
    }

    private fun updatePillsAndLockout(
        b: ViewPinOverlayBinding,
        precomputedRemMs: Long = -1L,
        precomputedCanBio: Boolean? = null
    ) {
        val len = enteredDigits.length
        renderDots(b, len)

        if (!isChangeMode) {
            val remMs = if (precomputedRemMs >= 0L) precomputedRemMs else PinManager.getLockoutRemainingMs(activity)
            if (remMs > 0L) {
                val sec = (remMs / 1000L).coerceAtLeast(1L)
                b.tvPinError.text = "Locked out. Try again in ${sec}s"
                b.btnPinUnlock.isEnabled = false
                b.btnPinUnlock.alpha = 0.45f
                setBioOrClearLabel(b, "CLR")
                handler.removeCallbacksAndMessages(null)
                handler.postDelayed({
                    if (!activity.isFinishing && !activity.isDestroyed && isOverlayVisible()) {
                        updatePillsAndLockout(b)
                    }
                }, 1000L)
            } else {
                val canBio = precomputedCanBio ?: run {
                    val cfg = AlarmsDatabase.peekConfigSafe(activity)
                    cfg.biometricEnabled && BiometricHelper.isBiometricAvailable(activity)
                }
                setBioOrClearLabel(b, if (canBio) "BIO" else "CLR")
                val enabled = len >= 4 && !verifying
                b.btnPinUnlock.isEnabled = enabled
                b.btnPinUnlock.alpha = if (enabled) 1f else 0.45f
            }
        } else {
            val enabled = len >= 4 && !verifying
            b.btnPinUnlock.isEnabled = enabled
            b.btnPinUnlock.alpha = if (enabled) 1f else 0.45f
        }
    }

    private fun submitVerifyPin(b: ViewPinOverlayBinding) {
        if (verifying) return
        if (enteredDigits.length !in 4..8) {
            b.tvPinError.text = "PIN must be 4–8 digits"
            UiHelpers.performPinOutcomeHaptic(b.pinOverlayRoot, false)
            UiHelpers.animateShake(b.llPinDots)
            return
        }
        verifying = true
        b.btnPinUnlock.isEnabled = false
        b.btnPinUnlock.alpha = 0.5f
        b.tvPinError.text = "Verifying…"
        val chars = CharArray(enteredDigits.length) { enteredDigits[it] }
        enteredDigits.setLength(0)

        ThreadRegistry.dbWriter.execute {
            val res = PinManager.verifyPin(activity, chars)
            activity.runOnUiThread {
                verifying = false
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (res.success) {
                    UiHelpers.performPinOutcomeHaptic(b.pinOverlayRoot, true)
                    hide()
                    onUnlockedCallback?.invoke()
                } else {
                    UiHelpers.performPinOutcomeHaptic(b.pinOverlayRoot, false)
                    UiHelpers.animateShake(b.llPinDots)
                    b.tvPinError.text = if (res.lockoutRemainingMs > 0L) {
                        "Too many attempts. Locked for ${(res.lockoutRemainingMs / 1000L).coerceAtLeast(1L)}s"
                    } else {
                        "Incorrect PIN (attempt ${res.failCount})"
                    }
                    updatePillsAndLockout(b)
                }
            }
        }
    }

    private fun submitChangePin(b: ViewPinOverlayBinding) {
        if (verifying) return
        if (enteredDigits.length !in 4..8) {
            b.tvPinError.text = "PIN must be 4–8 digits"
            UiHelpers.performPinOutcomeHaptic(b.pinOverlayRoot, false)
            UiHelpers.animateShake(b.llPinDots)
            return
        }
        verifying = true
        val chars = CharArray(enteredDigits.length) { enteredDigits[it] }
        enteredDigits.setLength(0)

        ThreadRegistry.dbWriter.execute {
            val ok = PinManager.setPin(activity, chars)
            activity.runOnUiThread {
                verifying = false
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                if (ok) {
                    UiHelpers.performPinOutcomeHaptic(b.pinOverlayRoot, true)
                    hide()
                    onPinChangedCallback?.invoke()
                } else {
                    UiHelpers.performPinOutcomeHaptic(b.pinOverlayRoot, false)
                    UiHelpers.animateShake(b.llPinDots)
                    b.tvPinError.text = "Invalid PIN format"
                    updatePillsAndLockout(b)
                }
            }
        }
    }

    private fun triggerBiometric() {
        if (PinManager.getLockoutRemainingMs(activity) > 0L) {
            binding?.let { updatePillsAndLockout(it) }
            return
        }
        BiometricHelper.authenticate(
            activity = activity,
            onSuccess = {
                if (activity.isFinishing || activity.isDestroyed) return@authenticate
                binding?.let { UiHelpers.performPinOutcomeHaptic(it.pinOverlayRoot, true) }
                hide()
                onUnlockedCallback?.invoke()
            },
            onFallbackToPin = {
                if (activity.isFinishing || activity.isDestroyed) return@authenticate
                binding?.let { updatePillsAndLockout(it) }
            }
        )
    }
}
