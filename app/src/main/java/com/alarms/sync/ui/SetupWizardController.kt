package com.alarms.sync.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewStub
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.alarms.sync.R
import com.alarms.sync.core.model.*
import com.alarms.sync.core.security.BiometricHelper
import com.alarms.sync.core.security.PinManager
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.databinding.ViewSetupWizardBinding
import com.alarms.sync.engine.capture.OemSurvivalHelper
import com.alarms.sync.engine.capture.SurvivalScheduler

class SetupWizardController(
    private val activity: Activity,
    private val stub: ViewStub,
    private val modal: ModalSheetController,
    private val onRequestPermissions: (Array<String>) -> Unit,
    private val onSetupFinished: () -> Unit
) {
    private var binding: ViewSetupWizardBinding? = null
    private var currentStep = 1
    private val step1Digits = StringBuilder(8)
    private var step1FirstPin: CharArray? = null
    private var step1ConfirmMode = false
    private val inlineChannelFeedback = HashMap<ChannelType, Pair<Boolean, String>>()

    fun isVisible(): Boolean = binding?.setupRoot?.visibility == View.VISIBLE

    fun show(startStep: Int = 1) {
        currentStep = startStep.coerceIn(1, 3)
        val b = ensureInflated()
        b.setupRoot.visibility = View.VISIBLE
        b.setupRoot.bringToFront()
        renderStep()
    }

    fun hide() {
        binding?.setupRoot?.visibility = View.GONE
    }

    fun refreshIfVisible() {
        if (isVisible()) renderStep()
    }

    private fun ensureInflated(): ViewSetupWizardBinding {
        binding?.let { return it }
        val view = stub.inflate()
        val b = ViewSetupWizardBinding.bind(view)
        binding = b
        return b
    }

    private fun renderStep() {
        val b = binding ?: return
        val cfg = AlarmsDatabase.peekConfigSafe(activity)
        val palette = UiHelpers.resolvePalette(activity, cfg.themeMode)

        b.setupRoot.setBackgroundColor(palette.canvas)
        b.tvSetupStep.setTextColor(palette.accentBlueText)
        b.tvSetupStep.typeface = UiHelpers.fontUi(activity, 700)
        b.tvSetupTitle.setTextColor(palette.textPrimary)
        b.tvSetupTitle.typeface = UiHelpers.fontUi(activity, 700)
        b.setupBottomBar.setBackgroundColor(palette.surface)
        b.setupBottomDivider.setBackgroundColor(palette.border)

        val segs = listOf(b.segStep1, b.segStep2, b.segStep3)
        for ((idx, seg) in segs.withIndex()) {
            val active = idx < currentStep
            seg.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(if (active) palette.accentBlue else palette.borderStrong)
                cornerRadius = UiHelpers.dp(activity, 999).toFloat()
            }
        }

        UiHelpers.styleActionButton(activity, palette, b.btnSetupSecondary, primary = false)
        UiHelpers.styleActionButton(activity, palette, b.btnSetupPrimary, primary = true)
        b.btnSetupPrimary.alpha = 1f
        b.setupBodyContainer.removeAllViews()

        when (currentStep) {
            1 -> renderStep1Pin(b, palette, cfg)
            2 -> renderStep2Permissions(b, palette)
            3 -> renderStep3Channels(b, palette, cfg)
        }
        UiHelpers.animateFadeSlideIn(b.setupBodyContainer, distanceDp = 12, durationMs = 200L)
    }

    private fun renderStep1Pin(b: ViewSetupWizardBinding, palette: ThemePalette, cfg: ConfigSnapshot) {
        b.tvSetupStep.text = "STEP 1 OF 3  •  LOCAL PRIVACY"
        b.tvSetupTitle.text = if (step1ConfirmMode) "Confirm Security PIN" else "Set Offline Security PIN"

        val info = UiHelpers.makeCard(activity, palette)
        val infoRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        infoRow.addView(
            UiHelpers.makeIconTile(
                activity, R.drawable.ic_shield_lock, palette.accentBlueText, palette.accentBlueDim,
                sizeDp = 40, iconSizeDp = 20, radiusDp = 11, borderColor = palette.accentBlueBorder
            )
        )
        infoRow.addView(TextView(activity).apply {
            text = "Runs 100% offline with zero cloud accounts. Your 4–8 digit PIN locks only this console while SMS forwarding continues uninterrupted."
            setTextColor(palette.textSecondary)
            typeface = UiHelpers.fontUi(activity, 400)
            setLineSpacing(0f, 1.3f)
            textSize = 12.5f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = UiHelpers.dp(activity, 12)
            }
        })
        info.addView(infoRow)
        b.setupBodyContainer.addView(info)

        val statusLabel = TextView(activity).apply {
            text = if (step1ConfirmMode) "Re-enter your PIN to confirm" else "Enter 4–8 digit PIN"
            setTextColor(palette.textSecondary)
            typeface = UiHelpers.fontUi(activity, 500)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, UiHelpers.dp(activity, 14), 0, UiHelpers.dp(activity, 8))
        }
        b.setupBodyContainer.addView(statusLabel)

        val dotsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                UiHelpers.dp(activity, 32)
            )
        }
        b.setupBodyContainer.addView(dotsRow)

        val tvErr = TextView(activity).apply {
            textSize = 12f
            typeface = UiHelpers.fontUi(activity, 500)
            gravity = Gravity.CENTER
            setTextColor(palette.accentCrimsonText)
            minHeight = UiHelpers.dp(activity, 22)
            setPadding(0, UiHelpers.dp(activity, 4), 0, 0)
        }
        b.setupBodyContainer.addView(tvErr)

        val stroke2 = UiHelpers.dp(activity, 2)
        val dotSize = UiHelpers.dp(activity, 13)
        val dotMargin = UiHelpers.dp(activity, 7)
        val filledDrawable = UiHelpers.makeCircleDrawable(palette.accentBlue, palette.accentBlueBorder, stroke2)
        val emptyDrawable = UiHelpers.makeCircleDrawable(0, palette.borderStrong, stroke2)
        val dotViews = List(8) {
            View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply {
                    setMargins(dotMargin, 0, dotMargin, 0)
                }
                visibility = View.GONE
            }.also { dotsRow.addView(it) }
        }
        var lastDotCount = -1

        fun updateDots() {
            val len = step1Digits.length
            val displayCount = if (len == 0) 4 else len
            for (i in dotViews.indices) {
                val dot = dotViews[i]
                if (i < displayCount) {
                    val filled = i < len
                    val targetBg = if (filled) filledDrawable else emptyDrawable
                    if (dot.background !== targetBg) dot.background = targetBg
                    if (dot.visibility != View.VISIBLE) dot.visibility = View.VISIBLE
                    if (filled && i == len - 1 && len > lastDotCount && lastDotCount >= 0) {
                        UiHelpers.animateTapPop(dot)
                    }
                } else if (dot.visibility != View.GONE) {
                    dot.visibility = View.GONE
                }
            }
            lastDotCount = len
            val valid = len in 4..8
            if (b.btnSetupPrimary.isEnabled != valid) {
                b.btnSetupPrimary.isEnabled = valid
                b.btnSetupPrimary.alpha = if (valid) 1f else 0.45f
            }
        }

        val keypadRows = listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            listOf("CLR", "0", "⌫")
        )
        val keyPad = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, UiHelpers.dp(activity, 10), 0, UiHelpers.dp(activity, 8))
        }
        val keySize = UiHelpers.dp(activity, 68)
        val keyMargin = UiHelpers.dp(activity, 7)
        for (rowKeys in keypadRows) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            for (label in rowKeys) {
                val btn = Button(activity, null, 0, android.R.style.Widget_DeviceDefault_Button_Borderless).apply {
                    text = label
                    textSize = if (label.length == 1 && label[0].isDigit()) 24f else if (label == "⌫") 20f else 12f
                    fontFeatureSettings = "tnum"
                    typeface = if (label == "CLR") UiHelpers.fontUi(activity, 700) else UiHelpers.fontMono(activity, 500)
                    background = UiHelpers.makeKeypadKeyDrawable(activity, palette)
                    setTextColor(
                        when (label) {
                            "CLR" -> palette.accentBlueText
                            "⌫" -> palette.textSecondary
                            else -> palette.textPrimary
                        }
                    )
                    layoutParams = LinearLayout.LayoutParams(keySize, keySize).apply {
                        setMargins(keyMargin, keyMargin, keyMargin, keyMargin)
                    }
                    contentDescription = when (label) {
                        "CLR" -> "Clear PIN"
                        "⌫" -> "Delete digit"
                        else -> label
                    }
                    @SuppressLint("ClickableViewAccessibility")
                    fun bindKey() {
                        var feedbackPlayed = false
                        setOnTouchListener { v, event ->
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
                        setOnClickListener { v ->
                            if (feedbackPlayed) {
                                feedbackPlayed = false
                            } else {
                                UiHelpers.performKeypadTick(v)
                                UiHelpers.animateTapPop(v)
                            }
                            tvErr.text = ""
                            when (label) {
                                "CLR" -> {
                                    step1Digits.setLength(0)
                                    updateDots()
                                }
                                "⌫" -> {
                                    if (step1Digits.isNotEmpty()) {
                                        step1Digits.deleteCharAt(step1Digits.length - 1)
                                        updateDots()
                                    }
                                }
                                else -> {
                                    if (step1Digits.length < 8) {
                                        step1Digits.append(label[0])
                                        updateDots()
                                    }
                                }
                            }
                        }
                    }
                    bindKey()
                }
                row.addView(btn)
            }
            keyPad.addView(row)
        }
        b.setupBodyContainer.addView(keyPad)

        var cbBio: CheckBox? = null
        if (BiometricHelper.isBiometricAvailable(activity)) {
            cbBio = UiHelpers.makeCheckBox(activity, palette, "Allow Fingerprint / Face Biometric Unlock", cfg.biometricEnabled)
            b.setupBodyContainer.addView(cbBio)
        }

        if (step1ConfirmMode) {
            b.btnSetupSecondary.visibility = View.VISIBLE
            b.btnSetupSecondary.text = "Re-enter"
            b.btnSetupSecondary.setOnClickListener {
                step1FirstPin?.fill('\u0000')
                step1FirstPin = null
                step1ConfirmMode = false
                step1Digits.setLength(0)
                renderStep()
            }
        } else {
            b.btnSetupSecondary.visibility = View.GONE
        }

        b.btnSetupPrimary.text = if (step1ConfirmMode) "Confirm & Save PIN" else "Continue"
        updateDots()

        b.btnSetupPrimary.setOnClickListener {
            if (step1Digits.length !in 4..8) {
                tvErr.text = "PIN must be 4–8 digits"
                UiHelpers.performPinOutcomeHaptic(b.setupRoot, false)
                UiHelpers.animateShake(dotsRow)
                return@setOnClickListener
            }
            if (!step1ConfirmMode) {
                step1FirstPin = CharArray(step1Digits.length) { step1Digits[it] }
                step1Digits.setLength(0)
                step1ConfirmMode = true
                renderStep()
                return@setOnClickListener
            }
            val first = step1FirstPin
            val confirm = CharArray(step1Digits.length) { step1Digits[it] }
            if (first == null || !first.contentEquals(confirm)) {
                confirm.fill('\u0000')
                step1Digits.setLength(0)
                tvErr.text = "PIN confirmation does not match — try again"
                UiHelpers.performPinOutcomeHaptic(b.setupRoot, false)
                UiHelpers.animateShake(dotsRow)
                updateDots()
                return@setOnClickListener
            }
            first.fill('\u0000')
            step1FirstPin = null
            step1Digits.setLength(0)
            b.btnSetupPrimary.isEnabled = false
            val bioEnabled = cbBio?.isChecked ?: false
            ThreadRegistry.dbWriter.execute {
                val ok = PinManager.setPin(activity, confirm)
                AlarmsDatabase.getInstance(activity).setConfigValue(ConfigKey.BIOMETRIC_ENABLED, bioEnabled.toString())
                activity.runOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                    b.btnSetupPrimary.isEnabled = true
                    if (ok) {
                        UiHelpers.performPinOutcomeHaptic(b.setupRoot, true)
                        step1ConfirmMode = false
                        currentStep = 2
                        renderStep()
                    } else {
                        step1ConfirmMode = false
                        tvErr.text = "Failed to save PIN"
                        renderStep()
                    }
                }
            }
        }
    }

    private fun renderStep2Permissions(b: ViewSetupWizardBinding, palette: ThemePalette) {
        b.tvSetupStep.text = "STEP 2 OF 3  •  PERMISSIONS & SURVIVAL"
        b.tvSetupTitle.text = "Grant Radio & Survival Access"

        val hasRx = activity.checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
        val hasRead = activity.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
        val hasSend = activity.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
        val hasPhone = activity.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        val smsOk = hasRx && hasRead && hasSend && hasPhone

        val batOk = OemSurvivalHelper.isBatteryOptimizationIgnored(activity)
        val alarmOk = OemSurvivalHelper.canScheduleExactAlarms(activity)
        val notifOk = OemSurvivalHelper.areAnchorNotificationsHealthy(activity)

        fun addStatusRow(parent: LinearLayout, iconRes: Int, title: String, ok: Boolean, okLabel: String, pendingLabel: String, warn: Boolean = false) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, UiHelpers.dp(activity, 5), 0, UiHelpers.dp(activity, 5))
            }
            val iconTint = if (ok) palette.accentEmeraldText else if (warn) palette.accentAmberText else palette.accentCrimsonText
            val iconBg = if (ok) palette.accentEmeraldDim else if (warn) palette.accentAmberDim else palette.accentCrimsonDim
            row.addView(UiHelpers.makeIconTile(activity, iconRes, iconTint, iconBg, sizeDp = 34, iconSizeDp = 17, radiusDp = 9))
            row.addView(TextView(activity).apply {
                text = title
                setTextColor(palette.textPrimary)
                typeface = UiHelpers.fontUi(activity, 600)
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = UiHelpers.dp(activity, 10)
                }
            })
            row.addView(
                UiHelpers.makePillBadge(
                    activity,
                    if (ok) okLabel else pendingLabel,
                    iconTint,
                    iconBg,
                    if (ok) palette.accentEmeraldBorder else if (warn) palette.accentAmberBorder else palette.accentCrimsonBorder
                )
            )
            parent.addView(row)
        }

        val smsCard = UiHelpers.makeCard(activity, palette)
        addStatusRow(smsCard, R.drawable.ic_sms_bridge, "SMS & Dual-SIM Access", smsOk, "GRANTED", "REQUIRED")
        if (!smsOk) {
            smsCard.addView(UiHelpers.makeActionButton(activity, palette, "Grant SMS & SIM Permissions", primary = true) {
                val perms = ArrayList<String>(6).apply {
                    add(Manifest.permission.RECEIVE_SMS)
                    add(Manifest.permission.READ_SMS)
                    add(Manifest.permission.SEND_SMS)
                    add(Manifest.permission.READ_PHONE_STATE)
                    add(Manifest.permission.READ_PHONE_NUMBERS)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
                onRequestPermissions(perms.toTypedArray())
            })
        }
        b.setupBodyContainer.addView(smsCard)

        val survCard = UiHelpers.makeCard(activity, palette)
        addStatusRow(survCard, R.drawable.ic_battery, "Unrestricted Battery", batOk, "OK", "RECOMMENDED", warn = true)
        addStatusRow(survCard, R.drawable.ic_clock_anchor, "Exact Alarms (API 31+)", alarmOk, "OK", "RECOMMENDED", warn = true)
        addStatusRow(survCard, R.drawable.ic_radio, "Silent Anchor Channel", notifOk, "OK", "BLOCKED")
        if (!batOk) {
            survCard.addView(UiHelpers.makeActionButton(activity, palette, "Allow Unrestricted Battery", primary = false) {
                try { activity.startActivity(OemSurvivalHelper.buildBatteryOptimizationIntent(activity)) } catch (_: Throwable) {}
            })
        }
        if (!alarmOk) {
            survCard.addView(UiHelpers.makeActionButton(activity, palette, "Allow Exact Alarms (Android 12+)", primary = false) {
                try { activity.startActivity(OemSurvivalHelper.buildExactAlarmSettingsIntent(activity)) } catch (_: Throwable) {}
            })
        }
        if (!notifOk) {
            survCard.addView(UiHelpers.makeActionButton(activity, palette, "Enable Anchor Notification", primary = false) {
                try { activity.startActivity(OemSurvivalHelper.buildNotificationSettingsIntent(activity)) } catch (_: Throwable) {}
            })
        }
        survCard.addView(UiHelpers.makeActionButton(activity, palette, "Open OEM Autostart Settings", primary = false) {
            OemSurvivalHelper.openOemAutostartSettings(activity)
        })
        survCard.addView(TextView(activity).apply {
            text = OemSurvivalHelper.getOemRecentsLockHint()
            setTextColor(palette.textSecondary)
            typeface = UiHelpers.fontUi(activity, 400)
            setLineSpacing(0f, 1.3f)
            textSize = 11.5f
            setPadding(0, UiHelpers.dp(activity, 10), 0, 0)
        })
        b.setupBodyContainer.addView(survCard)

        b.btnSetupSecondary.visibility = View.VISIBLE
        b.btnSetupSecondary.text = "Back"
        b.btnSetupSecondary.setOnClickListener {
            currentStep = 1
            renderStep()
        }

        b.btnSetupPrimary.text = "Next: Channels"
        b.btnSetupPrimary.setOnClickListener {
            currentStep = 3
            renderStep()
        }
    }

    private fun renderStep3Channels(b: ViewSetupWizardBinding, palette: ThemePalette, cfg: ConfigSnapshot) {
        b.tvSetupStep.text = "STEP 3 OF 3  •  CHOOSE A CHANNEL"
        b.tvSetupTitle.text = "Configure Forwarding Channel"

        val hintCard = UiHelpers.makeCard(activity, palette)
        hintCard.addView(TextView(activity).apply {
            text = "All 4 delivery channels work natively headless. Configure and test any one now — you can add or combine more anytime in Routing."
            setTextColor(palette.textSecondary)
            typeface = UiHelpers.fontUi(activity, 400)
            setLineSpacing(0f, 1.3f)
            textSize = 12.5f
        })
        b.setupBodyContainer.addView(hintCard)

        val channelDefs = listOf(
            Triple(ChannelType.WEBHOOK, "Webhook / REST API", "JSON / Micro-JSON over HTTPS or LAN + HMAC-SHA256") to cfg.webhookEnabled,
            Triple(ChannelType.TELEGRAM, "Telegram Bot API", "HTML + OTP Copy buttons + optional remote commands") to cfg.tgEnabled,
            Triple(ChannelType.SMS, "SMS-to-SMS Bridge", "0 B cellular forwarding with Dual-SIM quota protection") to cfg.smsFwdEnabled,
            Triple(ChannelType.SMTP, "Universal SMTP", "TLS 465 / STARTTLS 587 with Gmail, Zoho & custom relays") to cfg.smtpEnabled
        )

        for ((meta, enabled) in channelDefs) {
            val (type, title, desc) = meta
            val verified = when (type) {
                ChannelType.WEBHOOK -> cfg.webhookVerified
                ChannelType.TELEGRAM -> cfg.tgVerified
                ChannelType.SMS -> cfg.smsFwdVerified
                ChannelType.SMTP -> cfg.smtpVerified
            }
            val (chColor, chDim) = UiHelpers.channelColorPair(palette, type)
            val card = UiHelpers.makeCard(activity, palette)

            val topRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(UiHelpers.makeIconTile(activity, UiHelpers.channelIconRes(type), chColor, chDim, sizeDp = 40, iconSizeDp = 20, radiusDp = 11))
            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = UiHelpers.dp(activity, 12)
                    marginEnd = UiHelpers.dp(activity, 8)
                }
            }
            textCol.addView(TextView(activity).apply {
                text = title
                setTextColor(palette.textPrimary)
                typeface = UiHelpers.fontUi(activity, 700)
                textSize = 14.5f
            })
            textCol.addView(TextView(activity).apply {
                text = desc
                setTextColor(palette.textSecondary)
                typeface = UiHelpers.fontUi(activity, 400)
                textSize = 11.5f
            })
            topRow.addView(textCol)
            topRow.addView(
                when {
                    verified -> UiHelpers.makePillBadge(activity, "VERIFIED", palette.accentEmeraldText, palette.accentEmeraldDim, palette.accentEmeraldBorder)
                    enabled -> UiHelpers.makePillBadge(activity, "ON", palette.accentBlueText, palette.accentBlueDim, palette.accentBlueBorder)
                    else -> UiHelpers.makePillBadge(activity, "OFF", palette.textMuted, palette.sheet, palette.border)
                }
            )
            card.addView(topRow)

            val inlineResult = inlineChannelFeedback[type]
            val tvFeedback = TextView(activity).apply {
                textSize = 11f
                typeface = UiHelpers.fontMono(activity, 600)
                if (inlineResult != null) {
                    visibility = View.VISIBLE
                    text = inlineResult.second
                    setTextColor(if (inlineResult.first) palette.accentEmeraldText else palette.accentCrimsonText)
                    setPadding(0, UiHelpers.dp(activity, 8), 0, 0)
                } else {
                    visibility = View.GONE
                }
            }
            card.addView(tvFeedback)

            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, UiHelpers.dp(activity, 6), 0, 0)
            }
            val cfgBtn = UiHelpers.makeActionButton(activity, palette, "Configure", primary = false) {
                ChannelModals.openChannelEditor(activity, modal, type) {
                    renderStep()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, UiHelpers.dp(activity, 48), 1f).apply {
                    marginEnd = UiHelpers.dp(activity, 8)
                }
            }
            val testBtn = UiHelpers.makeActionButton(activity, palette, "Verify & Test", primary = enabled) {
                tvFeedback.visibility = View.VISIBLE
                tvFeedback.setTextColor(palette.accentBlueText)
                tvFeedback.text = "… TESTING"
                ChannelModals.runInlineChannelTest(activity, type) { res ->
                    val bytes = res.bytesL3L4.coerceAtLeast(res.bytesL7)
                    val msg = if (res.success) "● OK  •  ${res.latencyMs}ms  •  ${bytes}B"
                    else "● ERR  •  ${res.message}"
                    inlineChannelFeedback[type] = res.success to msg
                    renderStep()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, UiHelpers.dp(activity, 48), 1f)
            }
            btnRow.addView(cfgBtn)
            btnRow.addView(testBtn)
            card.addView(btnRow)
            b.setupBodyContainer.addView(card)
        }

        b.btnSetupSecondary.visibility = View.VISIBLE
        b.btnSetupSecondary.text = "Back"
        b.btnSetupSecondary.setOnClickListener {
            currentStep = 2
            renderStep()
        }

        b.btnSetupPrimary.text = "Finish & Activate"
        b.btnSetupPrimary.setOnClickListener {
            ThreadRegistry.dbWriter.execute {
                val db = AlarmsDatabase.getInstance(activity)
                db.updateConfig(
                    mapOf(
                        ConfigKey.SETUP_COMPLETED to "true",
                        ConfigKey.ENGINE_ENABLED to "true"
                    )
                )
                val updated = db.getConfigSnapshot()
                OemSurvivalHelper.ensureAnchorNotificationChannel(activity)
                if (updated.powerMode == PowerMode.ANCHOR) {
                    SurvivalScheduler.startAnchorServiceSafe(activity)
                }
                SurvivalScheduler.ensureAllJobsArmed(activity, updated)
                activity.runOnUiThread {
                    hide()
                    onSetupFinished()
                    Toast.makeText(activity, "Alarms Anchor Activated", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}
