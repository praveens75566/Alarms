package com.alarms.sync.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.alarms.sync.R
import com.alarms.sync.core.model.*
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.diagnostics.E2eTestRunner
import com.alarms.sync.diagnostics.LifecycleNotifier
import com.alarms.sync.engine.capture.OemSurvivalHelper
import com.alarms.sync.engine.routing.AutoDeleteManager
import com.alarms.sync.engine.routing.RoutingEngine
import com.alarms.sync.remote.telegram.CommandRegistry

object ToolModals {

    fun openRuleEditor(
        activity: Activity,
        modal: ModalSheetController,
        existingRule: RoutingRule?,
        onSaved: () -> Unit
    ) {
        val db = AlarmsDatabase.getInstance(activity)
        val cfg = db.getConfigSnapshot()

        lateinit var etName: EditText
        lateinit var swEnabled: Switch
        lateinit var etSender: EditText
        lateinit var etKeyword: EditText
        lateinit var etMask: EditText
        lateinit var swQuietBypass: Switch
        var simFilter = existingRule?.simFilter ?: 0
        val selectedChannels = LinkedHashSet<ChannelType>(existingRule?.targetChannels ?: emptySet())
        var prioOverride: Int? = existingRule?.priorityOverride

        modal.openSheet(
            title = if (existingRule == null) "New Routing Rule" else "Edit Rule",
            primaryLabel = "Save Rule",
            secondaryLabel = "Cancel",
            onPrimary = {
                val rule = RoutingRule(
                    id = existingRule?.id ?: "rule_${System.currentTimeMillis()}",
                    name = etName.text.toString().trim().ifEmpty { "Custom Rule" },
                    enabled = swEnabled.isChecked,
                    senderFilter = etSender.text.toString().trim().ifEmpty { "*" },
                    keywordFilter = etKeyword.text.toString().trim(),
                    simFilter = simFilter,
                    targetChannels = selectedChannels.toSet(),
                    priorityOverride = prioOverride,
                    quietHoursBypassOtp = swQuietBypass.isChecked,
                    maskRegex = etMask.text.toString().trim()
                )
                val nextList = ArrayList(cfg.routingRules)
                val idx = nextList.indexOfFirst { it.id == rule.id }
                if (idx >= 0) nextList[idx] = rule else nextList.add(rule)
                ThreadRegistry.dbWriter.execute {
                    db.saveRoutingRules(nextList)
                    LifecycleNotifier.notifyConfigChanged(activity, "Routing rule saved: ${rule.name}")
                    activity.runOnUiThread {
                        modal.close()
                        onSaved()
                    }
                }
            }
        ) { container, palette ->
            val matchCard = UiHelpers.makeCard(activity, palette)
            val (enRow, enSw) = UiHelpers.makeSwitchRow(activity, palette, "Rule Enabled", "Disable to pause rule without deleting", existingRule?.enabled ?: true)
            swEnabled = enSw
            matchCard.addView(enRow)
            matchCard.addView(UiHelpers.makeDivider(activity, palette, 4))

            matchCard.addView(UiHelpers.makeLabel(activity, palette, "Rule Name"))
            etName = UiHelpers.makeInput(activity, palette, "Bank OTP Priority", existingRule?.name ?: "")
            matchCard.addView(etName)

            matchCard.addView(UiHelpers.makeLabel(activity, palette, "Sender Filter (* = all, substring or regex)"))
            etSender = UiHelpers.makeInput(activity, palette, "*", existingRule?.senderFilter ?: "*")
            matchCard.addView(etSender)

            matchCard.addView(UiHelpers.makeLabel(activity, palette, "Body Keyword / Regex Filter"))
            etKeyword = UiHelpers.makeInput(activity, palette, "OTP|verification", existingRule?.keywordFilter ?: "")
            matchCard.addView(etKeyword)

            matchCard.addView(UiHelpers.makeLabel(activity, palette, "SIM Slot Filter"))
            val simRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val simOpts = listOf(0 to "Any SIM", 1 to cfg.sim1Alias, 2 to cfg.sim2Alias)
            val simChips = ArrayList<TextView>(simOpts.size)
            for ((slot, lbl) in simOpts) {
                val chip = UiHelpers.makeChip(activity, palette, lbl, simFilter == slot) {
                    simFilter = slot
                    for (i in simOpts.indices) {
                        UiHelpers.styleChip(activity, palette, simChips[i], simOpts[i].first == simFilter)
                    }
                }
                simChips.add(chip)
                simRow.addView(chip)
            }
            matchCard.addView(simRow)
            UiHelpers.expandCompactChipsTouchTargets(simRow, simChips)
            container.addView(matchCard)

            val destCard = UiHelpers.makeCard(activity, palette)
            destCard.addView(UiHelpers.makeCardTitle(activity, palette, "Destinations & Priority"))
            destCard.addView(UiHelpers.makeLabel(activity, palette, "Target Channels (none checked = all active)"))
            for (ch in ChannelType.values()) {
                val cb = UiHelpers.makeCheckBox(activity, palette, ch.label, selectedChannels.contains(ch))
                cb.setOnCheckedChangeListener { _, isChecked ->
                    if (isChecked) selectedChannels.add(ch) else selectedChannels.remove(ch)
                }
                destCard.addView(cb)
            }

            destCard.addView(UiHelpers.makeLabel(activity, palette, "Priority Override"))
            val prioRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val prioOpts = listOf<Pair<Int?, String>>(null to "Auto", 0 to "P0 OTP", 1 to "P1 Std", 2 to "P2 Low")
            val pChips = ArrayList<TextView>(prioOpts.size)
            for ((p, lbl) in prioOpts) {
                val chip = UiHelpers.makeChip(activity, palette, lbl, prioOverride == p) {
                    prioOverride = p
                    for (i in prioOpts.indices) {
                        UiHelpers.styleChip(activity, palette, pChips[i], prioOpts[i].first == prioOverride)
                    }
                }
                pChips.add(chip)
                prioRow.addView(chip)
            }
            destCard.addView(prioRow)
            UiHelpers.expandCompactChipsTouchTargets(prioRow, pChips)
            container.addView(destCard)

            val secCard = UiHelpers.makeCard(activity, palette)
            secCard.addView(UiHelpers.makeCardTitle(activity, palette, "Quiet Hours & Redaction"))
            val (qRow, qSw) = UiHelpers.makeSwitchRow(activity, palette, "Allow OTPs During Quiet Hours", "Recommended for critical auth codes", existingRule?.quietHoursBypassOtp ?: true)
            swQuietBypass = qSw
            secCard.addView(qRow)
            secCard.addView(UiHelpers.makeLabel(activity, palette, "Optional Redaction Regex (ReDoS-guarded 50ms)"))
            etMask = UiHelpers.makeInput(activity, palette, "\\b\\d{12}\\b", existingRule?.maskRegex ?: "")
            secCard.addView(etMask)
            container.addView(secCard)
        }
    }

    fun openDryRunSimulator(activity: Activity, modal: ModalSheetController) {
        val db = AlarmsDatabase.getInstance(activity)
        val cfg = db.getConfigSnapshot()

        lateinit var etSender: EditText
        lateinit var etBody: EditText
        lateinit var decisionBox: LinearLayout
        lateinit var tvTgPreview: TextView
        lateinit var tvSmsPreview: TextView
        lateinit var activePalette: ThemePalette
        var simSlot = 1

        fun runSimulation() {
            val preview = RoutingEngine.simulateDryRun(
                cfg,
                etSender.text.toString().ifBlank { "BANK-ALERT" },
                etBody.text.toString(),
                simSlot
            )
            decisionBox.removeAllViews()
            val badgeRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, UiHelpers.dp(activity, 8))
            }
            badgeRow.addView(
                if (preview.isOtp) UiHelpers.makePillBadge(activity, "OTP: ${preview.otpCode}", activePalette.accentEmeraldText, activePalette.accentEmeraldDim, activePalette.accentEmeraldBorder)
                else UiHelpers.makePillBadge(activity, "STANDARD SMS", activePalette.textSecondary, activePalette.sheet, activePalette.border)
            )
            badgeRow.addView(View(activity).apply { layoutParams = LinearLayout.LayoutParams(UiHelpers.dp(activity, 6), 1) })
            badgeRow.addView(
                if (preview.quietHoursBlocked) UiHelpers.makePillBadge(activity, "QUIET BLOCKED", activePalette.accentAmberText, activePalette.accentAmberDim, activePalette.accentAmberBorder)
                else UiHelpers.makePillBadge(activity, "IMMEDIATE", activePalette.accentBlueText, activePalette.accentBlueDim, activePalette.accentBlueBorder)
            )
            decisionBox.addView(badgeRow)

            val rulesStr = if (preview.matchedRules.isEmpty()) "None" else preview.matchedRules.joinToString(", ")
            val destStr = if (preview.destinations.isEmpty()) "None (no active matching channel)"
            else preview.destinations.joinToString("  •  ") { it.label }
            decisionBox.addView(UiHelpers.makeMonoInfo(activity, activePalette, "Matched: $rulesStr\nTargets: $destStr"))

            tvTgPreview.text = preview.formattedTelegramHtml
            tvSmsPreview.text = preview.formattedSmsFooter
        }

        modal.openSheet(
            title = "Offline Dry-Run Simulator",
            primaryLabel = "Simulate",
            secondaryLabel = "Close",
            onPrimary = { runSimulation() }
        ) { container, palette ->
            activePalette = palette

            container.addView(UiHelpers.makeStatusBanner(activity, palette, "Sandboxed: zero database writes & zero network traffic", StatusTone.INFO))

            val inCard = UiHelpers.makeCard(activity, palette)
            inCard.addView(UiHelpers.makeCardTitle(activity, palette, "Simulated Incoming SMS"))
            inCard.addView(UiHelpers.makeLabel(activity, palette, "Sender ID"))
            etSender = UiHelpers.makeInput(activity, palette, "HDFCBK", "VM-BANKOTP")
            inCard.addView(etSender)

            val simRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, UiHelpers.dp(activity, 8), 0, 0)
            }
            lateinit var c1: TextView
            lateinit var c2: TextView
            c1 = UiHelpers.makeChip(activity, palette, "SIM 1", true) {
                simSlot = 1; UiHelpers.styleChip(activity, palette, c1, true); UiHelpers.styleChip(activity, palette, c2, false); runSimulation()
            }
            c2 = UiHelpers.makeChip(activity, palette, "SIM 2", false) {
                simSlot = 2; UiHelpers.styleChip(activity, palette, c1, false); UiHelpers.styleChip(activity, palette, c2, true); runSimulation()
            }
            simRow.addView(c1); simRow.addView(c2)
            inCard.addView(simRow)
            UiHelpers.expandCompactChipsTouchTargets(simRow, listOf(c1, c2))

            inCard.addView(UiHelpers.makeLabel(activity, palette, "Message Body"))
            etBody = UiHelpers.makeInput(activity, palette, "Your OTP is 492817", "Your one-time verification code is 492817. Do not share.", multiline = true)
            inCard.addView(etBody)
            container.addView(inCard)

            val outCard = UiHelpers.makeCard(activity, palette)
            outCard.addView(UiHelpers.makeCardTitle(activity, palette, "Routing Decision"))
            decisionBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            outCard.addView(decisionBox)
            container.addView(outCard)

            val prevCard = UiHelpers.makeCard(activity, palette)
            prevCard.addView(UiHelpers.makeCardTitle(activity, palette, "Formatted Output Previews"))
            prevCard.addView(UiHelpers.makeLabel(activity, palette, "Telegram HTML"))
            tvTgPreview = TextView(activity).apply {
                background = UiHelpers.makeSurfaceDrawable(activity, palette, 10)
                setTextColor(palette.textPrimary)
                typeface = UiHelpers.fontMono(activity, 400)
                textSize = 11.5f
                setLineSpacing(0f, 1.3f)
                setPadding(UiHelpers.dp(activity, 10), UiHelpers.dp(activity, 10), UiHelpers.dp(activity, 10), UiHelpers.dp(activity, 10))
            }
            prevCard.addView(tvTgPreview)

            prevCard.addView(UiHelpers.makeLabel(activity, palette, "SMS Forward (GSM-7 Header / Footer)"))
            tvSmsPreview = TextView(activity).apply {
                background = UiHelpers.makeSurfaceDrawable(activity, palette, 10)
                setTextColor(palette.textPrimary)
                typeface = UiHelpers.fontMono(activity, 400)
                textSize = 11.5f
                setLineSpacing(0f, 1.3f)
                setPadding(UiHelpers.dp(activity, 10), UiHelpers.dp(activity, 10), UiHelpers.dp(activity, 10), UiHelpers.dp(activity, 10))
            }
            prevCard.addView(tvSmsPreview)
            container.addView(prevCard)

            runSimulation()
        }
    }

    fun openCommandManual(activity: Activity, modal: ModalSheetController) {
        val cfg = AlarmsDatabase.getInstance(activity).getConfigSnapshot()
        lateinit var listContainer: LinearLayout
        var query = ""
        var selectedCat: CommandRegistry.Category? = null

        fun renderCommands(palette: ThemePalette) {
            listContainer.removeAllViews()
            val filtered = CommandRegistry.filter(query).filter { selectedCat == null || it.category == selectedCat }
            if (filtered.isEmpty()) {
                val empty = UiHelpers.makeCard(activity, palette)
                empty.addView(TextView(activity).apply {
                    text = "No commands match \"$query\""
                    setTextColor(palette.textSecondary)
                    typeface = UiHelpers.fontUi(activity, 500)
                    gravity = Gravity.CENTER
                    textSize = 13f
                })
                listContainer.addView(empty)
                return
            }
            for (doc in filtered) {
                val card = UiHelpers.makeCard(activity, palette)
                val ready = doc.capabilityCheck(cfg)
                val topRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                topRow.addView(TextView(activity).apply {
                    text = doc.syntax
                    setTextColor(if (ready) palette.textPrimary else palette.textMuted)
                    typeface = UiHelpers.fontMono(activity, 700)
                    textSize = 13f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = UiHelpers.dp(activity, 8)
                    }
                })
                topRow.addView(
                    if (ready) UiHelpers.makePillBadge(activity, "READY", palette.accentEmeraldText, palette.accentEmeraldDim, palette.accentEmeraldBorder)
                    else UiHelpers.makePillBadge(activity, "LOCKED: ${doc.capabilityLabel}", palette.textMuted, palette.sheet, palette.border)
                )
                card.addView(topRow)
                card.addView(TextView(activity).apply {
                    text = doc.summary
                    setTextColor(palette.textSecondary)
                    typeface = UiHelpers.fontUi(activity, 400)
                    setLineSpacing(0f, 1.28f)
                    textSize = 12f
                    setPadding(0, UiHelpers.dp(activity, 6), 0, UiHelpers.dp(activity, 4))
                })
                card.addView(UiHelpers.makeActionButton(activity, palette, "Copy Command", primary = false) {
                    UiHelpers.copyToClipboard(activity, doc.name, doc.syntax)
                })
                listContainer.addView(card)
            }
        }

        modal.openSheet(
            title = "Telegram Command Manual",
            primaryLabel = "Close",
            secondaryLabel = null,
            showBottomBar = false
        ) { container, palette ->
            val searchEt = UiHelpers.makeInput(activity, palette, "Search commands (del, otp, gps, logs…)", "")
            container.addView(searchEt)

            val catRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val scroll = HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(0, UiHelpers.dp(activity, 10), 0, UiHelpers.dp(activity, 10))
                addView(catRow)
            }
            UiHelpers.applyHorizontalGestureExclusion(scroll)
            val chips = ArrayList<TextView>()
            val chipCats = ArrayList<CommandRegistry.Category?>()
            fun refreshCatChips() {
                for (i in chips.indices) {
                    UiHelpers.styleChip(activity, palette, chips[i], chipCats[i] == selectedCat)
                }
            }
            val allChip = UiHelpers.makeChip(activity, palette, "All", true) {
                selectedCat = null; refreshCatChips(); renderCommands(palette)
            }
            catRow.addView(allChip); chips.add(allChip); chipCats.add(null)
            for (cat in CommandRegistry.Category.values()) {
                val c = UiHelpers.makeChip(activity, palette, cat.label, false) {
                    selectedCat = cat; refreshCatChips(); renderCommands(palette)
                }
                catRow.addView(c); chips.add(c); chipCats.add(cat)
            }
            container.addView(scroll)
            UiHelpers.expandCompactChipsTouchTargets(catRow, chips)

            listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            container.addView(listContainer)

            val searchHandler = Handler(Looper.getMainLooper())
            val searchRunnable = Runnable { renderCommands(palette) }
            searchEt.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {}
                override fun onViewDetachedFromWindow(v: View) {
                    searchHandler.removeCallbacks(searchRunnable)
                }
            })
            searchEt.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    query = s?.toString() ?: ""
                    searchHandler.removeCallbacks(searchRunnable)
                    searchHandler.postDelayed(searchRunnable, 120L)
                }
                override fun afterTextChanged(s: Editable?) {}
            })
            renderCommands(palette)
        }
    }

    fun openE2eDiagnosticsModal(activity: Activity, modal: ModalSheetController, onCompleteRefresh: () -> Unit) {
        lateinit var cbLiveSms: CheckBox
        lateinit var summaryBanner: LinearLayout
        lateinit var phasesContainer: LinearLayout
        lateinit var activePalette: ThemePalette
        var lastReportText = ""

        fun addPhaseCard(phase: E2ePhaseResult) {
            val tone = when {
                !phase.passed -> StatusTone.ERROR
                phase.degraded -> StatusTone.WARN
                else -> StatusTone.OK
            }
            val (fg, bg, brd) = when (tone) {
                StatusTone.OK -> Triple(activePalette.accentEmeraldText, activePalette.accentEmeraldDim, activePalette.accentEmeraldBorder)
                StatusTone.WARN -> Triple(activePalette.accentAmberText, activePalette.accentAmberDim, activePalette.accentAmberBorder)
                else -> Triple(activePalette.accentCrimsonText, activePalette.accentCrimsonDim, activePalette.accentCrimsonBorder)
            }
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = UiHelpers.makeCardDrawable(activity, activePalette, 12)
                setPadding(UiHelpers.dp(activity, 12), UiHelpers.dp(activity, 10), UiHelpers.dp(activity, 12), UiHelpers.dp(activity, 10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiHelpers.dp(activity, 7) }
            }
            card.addView(
                UiHelpers.makePillBadge(activity, "P${phase.phase}", fg, bg, brd)
            )
            val txtCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = UiHelpers.dp(activity, 10)
                    marginEnd = UiHelpers.dp(activity, 8)
                }
            }
            txtCol.addView(TextView(activity).apply {
                text = phase.name
                setTextColor(activePalette.textPrimary)
                typeface = UiHelpers.fontUi(activity, 600)
                textSize = 13f
            })
            txtCol.addView(TextView(activity).apply {
                text = phase.summary
                setTextColor(activePalette.textSecondary)
                typeface = UiHelpers.fontUi(activity, 400)
                textSize = 11.5f
            })
            card.addView(txtCol)
            card.addView(TextView(activity).apply {
                text = "${phase.latencyMs}ms"
                setTextColor(fg)
                fontFeatureSettings = "tnum"
                typeface = UiHelpers.fontMono(activity, 700)
                textSize = 11f
            })
            phasesContainer.addView(card)
            UiHelpers.animateFadeSlideIn(card, distanceDp = 6, durationMs = 150L)
        }

        fun startRun() {
            if (E2eTestRunner.isRunning()) {
                Toast.makeText(activity, "E2E diagnostic already running", Toast.LENGTH_SHORT).show()
                return
            }
            phasesContainer.removeAllViews()
            var passedCount = 0
            var failedCount = 0
            UiHelpers.updateStatusBanner(summaryBanner, activePalette, "Running 10-phase self-cleaning diagnostic…", StatusTone.INFO)
            val liveSms = cbLiveSms.isChecked
            ThreadRegistry.netExecutor.execute {
                val report = E2eTestRunner.run(activity, liveSms) { phase ->
                    if (phase.passed) passedCount++ else failedCount++
                    activity.runOnUiThread {
                        addPhaseCard(phase)
                        UiHelpers.updateStatusBanner(
                            summaryBanner, activePalette,
                            "Progress: ${passedCount + failedCount}/10  •  Pass: $passedCount  •  Fail: $failedCount",
                            if (failedCount > 0) StatusTone.ERROR else StatusTone.INFO
                        )
                    }
                }
                activity.runOnUiThread {
                    if (report != null) {
                        lastReportText = E2eTestRunner.formatPlainReport(report)
                        val tone = if (failedCount > 0) StatusTone.ERROR else StatusTone.OK
                        UiHelpers.updateStatusBanner(
                            summaryBanner, activePalette,
                            if (failedCount > 0) "Completed with $failedCount failure(s) • tap Copy Report" else "All 10 phases passed • clean rollback verified",
                            tone
                        )
                    }
                    onCompleteRefresh()
                }
            }
        }

        modal.openSheet(
            title = "10-Phase E2E Diagnostics",
            primaryLabel = "Run Test",
            secondaryLabel = "Copy Report",
            onPrimary = { startRun() },
            onSecondary = {
                if (lastReportText.isNotEmpty()) {
                    UiHelpers.copyToClipboard(activity, "E2E Report", lastReportText)
                } else {
                    Toast.makeText(activity, "Run test first", Toast.LENGTH_SHORT).show()
                }
            }
        ) { container, palette ->
            activePalette = palette
            summaryBanner = UiHelpers.makeStatusBanner(
                activity, palette,
                "Verifies Permissions, WAL, Keystore, Clock, Parser, Dedup, NAT64, Handshakes, Backoff & Flight Log.",
                StatusTone.INFO
            )
            container.addView(summaryBanner)
            cbLiveSms = UiHelpers.makeCheckBox(activity, palette, "Include Live SMS Probe (uses 1 carrier segment)", false)
            container.addView(cbLiveSms)
            phasesContainer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, UiHelpers.dp(activity, 8), 0, 0)
            }
            container.addView(phasesContainer)
        }
    }

    fun openSideloadPolicyChecklist(activity: Activity, modal: ModalSheetController) {
        val hasRx = activity.checkSelfPermission(Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
        val hasRead = activity.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
        val hasSend = activity.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
        val hasPhone = activity.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        val batOk = OemSurvivalHelper.isBatteryOptimizationIgnored(activity)
        val alarmOk = OemSurvivalHelper.canScheduleExactAlarms(activity)
        val notifOk = OemSurvivalHelper.areAnchorNotificationsHealthy(activity)
        val defSms = AutoDeleteManager.isDefaultSmsApp(activity)

        val plainReport = buildString {
            append("SIDELOAD & TRUST READINESS\n")
            append(if (hasRx && hasRead && hasSend) "[OK] SMS permissions\n" else "[ACTION] Grant SMS permissions\n")
            append(if (hasPhone) "[OK] Dual-SIM phone state\n" else "[WARN] Phone state missing\n")
            append(if (batOk) "[OK] Battery unrestricted\n" else "[ACTION] Disable battery optimization\n")
            append(if (alarmOk) "[OK] Exact alarms permitted\n" else "[WARN] Exact alarms restricted\n")
            append(if (notifOk) "[OK] Anchor notification active\n" else "[ACTION] Enable notification channel\n")
            append(if (defSms) "[OK] ROLE_SMS held\n" else "[INFO] ROLE_SMS not held\n")
            append("\nPLAY POLICY & PRIVACY GUARDRAILS\n")
            append("[OK] Zero broad storage permissions (SAF only)\n")
            append("[OK] Zero dynamic code loading (DCL)\n")
            append("[OK] Zero cloud telemetry, ads, or analytics\n")
            append("[OK] Local PIN gate + Keystore AES-256-GCM\n")
        }

        modal.openSheet(
            title = "Trust & Play Policy",
            primaryLabel = "Copy Checklist",
            secondaryLabel = "Close",
            onPrimary = { UiHelpers.copyToClipboard(activity, "Trust Checklist", plainReport) }
        ) { container, palette ->
            fun addItem(card: LinearLayout, iconRes: Int, title: String, detail: String, badge: String, tone: StatusTone, fixAction: (() -> Unit)? = null) {
                val (fg, bg, brd) = when (tone) {
                    StatusTone.OK -> Triple(palette.accentEmeraldText, palette.accentEmeraldDim, palette.accentEmeraldBorder)
                    StatusTone.WARN -> Triple(palette.accentAmberText, palette.accentAmberDim, palette.accentAmberBorder)
                    StatusTone.ERROR -> Triple(palette.accentCrimsonText, palette.accentCrimsonDim, palette.accentCrimsonBorder)
                    StatusTone.INFO -> Triple(palette.accentBlueText, palette.accentBlueDim, palette.accentBlueBorder)
                }
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, UiHelpers.dp(activity, 5), 0, UiHelpers.dp(activity, 5))
                }
                row.addView(UiHelpers.makeIconTile(activity, iconRes, fg, bg, sizeDp = 32, iconSizeDp = 16, radiusDp = 9))
                val col = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = UiHelpers.dp(activity, 10)
                        marginEnd = UiHelpers.dp(activity, 8)
                    }
                }
                col.addView(TextView(activity).apply {
                    text = title
                    setTextColor(palette.textPrimary)
                    typeface = UiHelpers.fontUi(activity, 600)
                    textSize = 13f
                })
                col.addView(TextView(activity).apply {
                    text = detail
                    setTextColor(palette.textSecondary)
                    typeface = UiHelpers.fontUi(activity, 400)
                    textSize = 11f
                })
                row.addView(col)
                row.addView(UiHelpers.makePillBadge(activity, badge, fg, bg, brd))
                if (fixAction != null) {
                    row.minimumHeight = UiHelpers.dp(activity, 48)
                    row.background = UiHelpers.makeRippleTileDrawable(activity, palette, radiusDp = 10)
                    row.setPadding(UiHelpers.dp(activity, 6), UiHelpers.dp(activity, 6), UiHelpers.dp(activity, 6), UiHelpers.dp(activity, 6))
                    row.isClickable = true
                    row.isFocusable = true
                    row.setOnClickListener {
                        UiHelpers.performKeypadTick(it)
                        fixAction()
                    }
                }
                card.addView(row)
            }

            val trustCard = UiHelpers.makeCard(activity, palette)
            trustCard.addView(UiHelpers.makeCardTitle(activity, palette, "Device Readiness"))
            addItem(trustCard, R.drawable.ic_sms_bridge, "SMS Permissions", "RECEIVE / READ / SEND access", if (hasRx && hasRead && hasSend) "OK" else "ACTION", if (hasRx && hasRead && hasSend) StatusTone.OK else StatusTone.ERROR)
            addItem(trustCard, R.drawable.ic_radio, "Dual-SIM Phone State", "Maps SIM1/SIM2 slot aliases", if (hasPhone) "OK" else "WARN", if (hasPhone) StatusTone.OK else StatusTone.WARN)
            addItem(trustCard, R.drawable.ic_battery, "Unrestricted Battery", "Prevents Doze killing relay", if (batOk) "OK" else "FIX", if (batOk) StatusTone.OK else StatusTone.ERROR) {
                try { activity.startActivity(OemSurvivalHelper.buildBatteryOptimizationIntent(activity)) } catch (_: Throwable) {}
            }
            addItem(trustCard, R.drawable.ic_clock_anchor, "Exact Alarms (API 31+)", "Windowed fallback if off", if (alarmOk) "OK" else "FIX", if (alarmOk) StatusTone.OK else StatusTone.WARN) {
                try { activity.startActivity(OemSurvivalHelper.buildExactAlarmSettingsIntent(activity)) } catch (_: Throwable) {}
            }
            addItem(trustCard, R.drawable.ic_shield_lock, "Silent Anchor Channel", "Required for foreground anchor", if (notifOk) "OK" else "FIX", if (notifOk) StatusTone.OK else StatusTone.ERROR) {
                try { activity.startActivity(OemSurvivalHelper.buildNotificationSettingsIntent(activity)) } catch (_: Throwable) {}
            }
            addItem(trustCard, R.drawable.ic_sliders, "Default SMS (ROLE_SMS)", "Optional: system inbox wipe", if (defSms) "HELD" else "LOCAL", if (defSms) StatusTone.OK else StatusTone.INFO)
            container.addView(trustCard)

            val policyCard = UiHelpers.makeCard(activity, palette)
            policyCard.addView(UiHelpers.makeCardTitle(activity, palette, "Privacy & Play Policy Guardrails"))
            addItem(policyCard, R.drawable.ic_check_circle, "Zero Broad Storage Access", "Uses SAF Document Picker only", "PASS", StatusTone.OK)
            addItem(policyCard, R.drawable.ic_check_circle, "Zero Dynamic Code Loading", "No remote binaries or DEX", "PASS", StatusTone.OK)
            addItem(policyCard, R.drawable.ic_check_circle, "Zero Cloud Telemetry", "No analytics, ads, or SDKs", "PASS", StatusTone.OK)
            addItem(policyCard, R.drawable.ic_key, "Hardware-Backed Crypto", "PIN + Keystore AES-256-GCM", "PASS", StatusTone.OK)
            container.addView(policyCard)
        }
    }
}
