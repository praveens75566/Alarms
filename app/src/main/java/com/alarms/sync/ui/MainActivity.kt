package com.alarms.sync.ui

import android.Manifest
import android.app.ActivityManager
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewTreeObserver
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.alarms.sync.AlarmsApplication
import com.alarms.sync.R
import com.alarms.sync.channels.SmsUsageMonitor
import com.alarms.sync.core.model.*
import com.alarms.sync.core.security.PinManager
import com.alarms.sync.core.security.SecretCache
import com.alarms.sync.core.security.SecureActivity
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.core.storage.BackupManager
import com.alarms.sync.core.storage.DeStateStore
import com.alarms.sync.diagnostics.FullShutdownManager
import com.alarms.sync.diagnostics.HealthMonitor
import com.alarms.sync.diagnostics.LifecycleNotifier
import com.alarms.sync.engine.capture.OemSurvivalHelper
import com.alarms.sync.engine.capture.SurvivalScheduler
import com.alarms.sync.engine.routing.AutoDeleteManager
import com.alarms.sync.engine.routing.OutboxDispatcher
import com.alarms.sync.remote.telegram.CmdHolders
import com.alarms.sync.remote.telegram.TelegramPollerController
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class MainActivity : SecureActivity(),
    OutboxDispatcher.UiRefreshListener,
    AlarmsApplication.MemoryTrimListener {

    private enum class Tab { OVERVIEW, ROUTING, LOGS, SETTINGS }

    private lateinit var rootFrame: View
    private lateinit var mainContent: View
    private lateinit var tabHost: android.widget.FrameLayout
    private lateinit var undoBar: View
    private lateinit var tvUndoMsg: TextView
    private lateinit var btnUndoAction: View
    private lateinit var bottomNavBar: View
    private lateinit var navOverview: View
    private lateinit var navRouting: View
    private lateinit var navLogs: View
    private lateinit var navSettings: View

    private lateinit var modalController: ModalSheetController
    private lateinit var pinController: PinGateController
    private lateinit var setupController: SetupWizardController

    private var activeTab: Tab = Tab.OVERVIEW
    private var routingShowRules = false
    private var logFilterKey = "ALL"

    private class NavItemRefs(val tab: Tab, val container: View, val pill: FrameLayout, val icon: ImageView, val label: TextView)

    private class OverviewHolder(
        val cardHero: View,
        val cardChannels: View,
        val divChannels: View,
        val tileAvgMs: View,
        val tileTodayKb: View,
        val tileSent: View,
        val tileQueued: View,
        val labels: List<TextView>,
        val ivLinkIcon: ImageView,
        val brandTile: FrameLayout,
        val ivBrandAnchor: ImageView,
        val tvDevice: TextView,
        val swMaster: Switch,
        val tvModeBadge: TextView,
        val tvAvgMs: TextView,
        val tvTodayKb: TextView,
        val tvSent: TextView,
        val tvQueued: TextView,
        val healthCard: LinearLayout,
        val healthIcon: ImageView,
        val healthTitle: TextView,
        val issuesContainer: LinearLayout,
        val channelGrid: LinearLayout,
        val tvChannelsSummary: TextView,
        val tvRecentsHint: TextView,
        val btnRetryAll: Button,
        val btnRunE2e: Button,
        val btnLockNow: Button,
        var boundPalette: ThemePalette? = null,
        var boundModeKey: String = "",
        var boundHealthSig: String = "",
        var boundChannelSig: String = "",
        var boundNetSig: String = "",
        var boundDeviceTag: String = "",
        var boundAvgMs: Long = Long.MIN_VALUE,
        var boundTodayBytes: Long = Long.MIN_VALUE,
        var boundSent: Long = Long.MIN_VALUE,
        var boundQueued: Long = Long.MIN_VALUE,
        var boundFailed: Long = Long.MIN_VALUE,
        var boundHint: String = ""
    )

    private class LogsHolder(
        val chipContainer: LinearLayout,
        val tvCount: TextView,
        val chipExportTxt: TextView,
        val chipExportCsv: TextView,
        val chipExportFlight: TextView,
        val listView: ListView,
        val emptyBox: LinearLayout,
        val emptyIconBg: FrameLayout,
        val ivEmpty: ImageView,
        val tvEmptyTitle: TextView,
        val tvEmptySub: TextView,
        val filterChips: HashMap<String, TextView> = HashMap(),
        var boundPalette: ThemePalette? = null,
        var boundFilterKey: String = "",
        var boundCountText: String = "",
        var boundEmptyState: Int = -1
    )

    private class SettingsHolder(
        val searchBox: LinearLayout,
        val ivSearchIcon: ImageView,
        val etSearch: EditText,
        val btnClear: ImageButton,
        val listView: ListView,
        val emptyBox: LinearLayout,
        val tvEmptyTitle: TextView,
        val tvEmptySub: TextView,
        var boundPalette: ThemePalette? = null
    )

    private class RoutingHolder(
        val segHost: View,
        val segDest: TextView,
        val segRules: TextView,
        val container: LinearLayout,
        var boundPalette: ThemePalette? = null,
        var boundShowRules: Int = -1,
        var boundSig: Int = 0
    )

    private var navRefs: List<NavItemRefs> = emptyList()
    private var navPalette: ThemePalette? = null
    private var navActivePillDrawable: GradientDrawable? = null

    private var overviewView: View? = null
    private var overviewHolder: OverviewHolder? = null
    private var routingView: View? = null
    private var routingHolder: RoutingHolder? = null
    private var logsView: View? = null
    private var logsHolder: LogsHolder? = null
    private var settingsView: View? = null
    private var settingsHolder: SettingsHolder? = null

    private var auditAdapter: AuditLogAdapter? = null
    private var settingsAdapter: SettingsAdapter? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var refreshPosted = false
    private var pendingUndoRollback: (() -> Unit)? = null
    private var pendingExportKind: String = ""
    private var pendingBackupPass: CharArray? = null
    private var channelMetricsMap: Map<ChannelType, Pair<Long, Long>> = emptyMap()
    private val routingInlineFeedback = HashMap<ChannelType, Pair<Boolean, String>>()
    @Volatile
    private var initialBootDone = false
    private var lastLoadedLogs: List<AuditLogEntry> = emptyList()
    private var lastLoadedCfg: ConfigSnapshot? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action == Intent.ACTION_MAIN) {
            FullShutdownManager.resumeFromFullShutdownIfNeeded(this)
        }
        setContentView(R.layout.activity_main)

        rootFrame = findViewById(R.id.root_frame)
        mainContent = findViewById(R.id.main_content_container)
        tabHost = findViewById(R.id.tab_host)
        undoBar = findViewById(R.id.undo_bar)
        tvUndoMsg = findViewById(R.id.tv_undo_msg)
        btnUndoAction = findViewById(R.id.btn_undo_action)
        bottomNavBar = findViewById(R.id.bottom_nav_bar)
        navOverview = findViewById(R.id.nav_overview)
        navRouting = findViewById(R.id.nav_routing)
        navLogs = findViewById(R.id.nav_logs)
        navSettings = findViewById(R.id.nav_settings)
        navRefs = listOf(
            NavItemRefs(Tab.OVERVIEW, navOverview, findViewById(R.id.nav_pill_overview), findViewById(R.id.nav_icon_overview), findViewById(R.id.nav_label_overview)),
            NavItemRefs(Tab.ROUTING, navRouting, findViewById(R.id.nav_pill_routing), findViewById(R.id.nav_icon_routing), findViewById(R.id.nav_label_routing)),
            NavItemRefs(Tab.LOGS, navLogs, findViewById(R.id.nav_pill_logs), findViewById(R.id.nav_icon_logs), findViewById(R.id.nav_label_logs)),
            NavItemRefs(Tab.SETTINGS, navSettings, findViewById(R.id.nav_pill_settings), findViewById(R.id.nav_icon_settings), findViewById(R.id.nav_label_settings))
        )

        modalController = ModalSheetController(this, findViewById(R.id.stub_modal_sheet))
        pinController = PinGateController(this, findViewById(R.id.stub_pin_overlay), mainContent)
        setupController = SetupWizardController(
            activity = this,
            stub = findViewById(R.id.stub_setup),
            modal = modalController,
            onRequestPermissions = { perms -> requestPermissions(perms, REQ_PERMISSIONS) },
            onSetupFinished = {
                selectTab(Tab.OVERVIEW)
                refreshCurrentTab()
            }
        )

        UiHelpers.installAdaptiveInsets(this, rootFrame) { modalController.getBottomBarView() }

        // Report Fully Drawn on first frame pre-draw for cold TTFD telemetry
        rootFrame.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                rootFrame.viewTreeObserver.removeOnPreDrawListener(this)
                try {
                    reportFullyDrawn()
                } catch (_: Throwable) {
                }
                return true
            }
        })

        navOverview.setOnClickListener { UiHelpers.performKeypadTick(it); selectTab(Tab.OVERVIEW) }
        navRouting.setOnClickListener { UiHelpers.performKeypadTick(it); selectTab(Tab.ROUTING) }
        navLogs.setOnClickListener { UiHelpers.performKeypadTick(it); selectTab(Tab.LOGS) }
        navSettings.setOnClickListener { UiHelpers.performKeypadTick(it); selectTab(Tab.SETTINGS) }

        val initialCfg = AlarmsDatabase.peekConfigSafe(this)
        applyPaletteToShell(initialCfg.themeMode)
        applyHideFromRecentsIfNeeded(initialCfg.hideFromRecents)

        ThreadRegistry.dbWriter.execute {
            val loadedCfg = try {
                val db = AlarmsDatabase.getInstance(this)
                SecretCache.ensureLoaded(this)
                db.getConfigSnapshot()
            } catch (_: Throwable) {
                AlarmsDatabase.peekConfigSafe(this)
            }
            val pinExists = try {
                PinManager.hasPin(this)
            } catch (_: Throwable) {
                false
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                initialBootDone = true
                applyPaletteToShell(loadedCfg.themeMode)
                applyHideFromRecentsIfNeeded(loadedCfg.hideFromRecents)
                if (!loadedCfg.setupCompleted || !pinExists) {
                    PinManager.unlockFromBiometric()
                    setupController.show(if (pinExists) 2 else 1)
                } else {
                    selectTab(Tab.OVERVIEW)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        ServiceLocator.outboxDispatcher(this).addUiListener(this)
        AlarmsApplication.addTrimListener(this)
        if (initialBootDone) {
            refreshCurrentTab()
        }
    }

    override fun onStop() {
        super.onStop()
        ServiceLocator.outboxDispatcher(this).removeUiListener(this)
        AlarmsApplication.removeTrimListener(this)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(hideUndoRunnable)
        mainHandler.removeCallbacks(coalescedRefreshRunnable)
        refreshPosted = false
        pendingUndoRollback = null
        pendingBackupPass?.fill('\u0000')
        pendingBackupPass = null
        if (::pinController.isInitialized) {
            pinController.hide()
        }
        super.onDestroy()
    }

    override fun onLockStateChanged(locked: Boolean) {
        val cfg = AlarmsDatabase.peekConfigSafe(this)
        if (!cfg.setupCompleted && !PinManager.hasPin(this)) return
        if (locked) {
            pinController.showUnlock { refreshCurrentTab() }
        } else {
            pinController.hide()
            refreshCurrentTab()
        }
    }

    override fun onEngineDataUpdated() {
        scheduleRefresh()
    }

    override fun onUiMemoryTrim() {
        runOnUiThread {
            if (activeTab != Tab.OVERVIEW) {
                overviewView?.let { tabHost.removeView(it) }
                overviewView = null
                overviewHolder = null
            }
            if (activeTab != Tab.ROUTING) {
                routingView?.let { tabHost.removeView(it) }
                routingView = null
                routingHolder = null
            }
            if (activeTab != Tab.LOGS) {
                logsView?.let { tabHost.removeView(it) }
                logsView = null
                logsHolder = null
                auditAdapter = null
                lastLoadedLogs = emptyList()
            }
            if (activeTab != Tab.SETTINGS) {
                settingsView?.let { tabHost.removeView(it) }
                settingsView = null
                settingsHolder = null
                settingsAdapter = null
            }
            UiHelpers.clearTextPrecomputeCache()
        }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when {
            pinController.isOverlayVisible() -> moveTaskToBack(true)
            modalController.isOpen() -> modalController.close()
            setupController.isVisible() -> moveTaskToBack(true)
            activeTab != Tab.OVERVIEW -> selectTab(Tab.OVERVIEW)
            else -> super.onBackPressed()
        }
    }

    private fun applyPaletteToShell(mode: AppThemeMode) {
        val palette = UiHelpers.resolvePalette(this, mode)
        UiHelpers.applySystemBarAppearance(this, palette)
        rootFrame.setBackgroundColor(palette.canvas)
        bottomNavBar.background = UiHelpers.makeNavBarDrawable(this, palette)
        undoBar.background = UiHelpers.makeSheetDrawable(this, palette, 14)
        tvUndoMsg.setTextColor(palette.textPrimary)
        tvUndoMsg.typeface = UiHelpers.fontUi(this, 500)
        (btnUndoAction as? TextView)?.apply {
            setTextColor(palette.accentBlueText)
            typeface = UiHelpers.fontUi(this@MainActivity, 700)
        }
        updateBottomNavStyles(palette)
        auditAdapter?.updatePalette(palette)
        settingsAdapter?.updatePalette(palette)
    }

    private fun selectTab(tab: Tab) {
        val targetView = when (tab) {
            Tab.OVERVIEW -> getOrCreateOverviewView()
            Tab.ROUTING -> getOrCreateRoutingView()
            Tab.LOGS -> getOrCreateLogsView()
            Tab.SETTINGS -> getOrCreateSettingsView()
        }
        val changed = activeTab != tab || targetView.visibility != View.VISIBLE
        activeTab = tab
        // Keep inflated tab views attached and toggle visibility for instant 0-ms switching & preserved scroll
        if (targetView.parent == null) {
            tabHost.addView(targetView)
        }
        overviewView?.let { if (it !== targetView) it.visibility = View.GONE }
        routingView?.let { if (it !== targetView) it.visibility = View.GONE }
        logsView?.let { if (it !== targetView) it.visibility = View.GONE }
        settingsView?.let { if (it !== targetView) it.visibility = View.GONE }
        targetView.visibility = View.VISIBLE
        if (changed) {
            UiHelpers.animateFadeSlideIn(targetView, distanceDp = 6, durationMs = 155L)
        }
        val palette = UiHelpers.resolvePalette(this, AlarmsDatabase.peekConfigSafe(this).themeMode)
        updateBottomNavStyles(palette)
        refreshCurrentTab()
    }

    private fun updateBottomNavStyles(palette: ThemePalette) {
        val paletteChanged = navPalette !== palette
        if (paletteChanged) {
            navPalette = palette
            navActivePillDrawable = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(palette.accentBlueDim)
                cornerRadius = UiHelpers.dp(this@MainActivity, 999).toFloat()
            }
        }
        val activeCsl = UiHelpers.cachedColorStateList(palette.accentBlueText)
        val mutedCsl = UiHelpers.cachedColorStateList(palette.textMuted)
        val pillDrawable = navActivePillDrawable
        for (item in navRefs) {
            val active = item.tab == activeTab
            val wasActive = item.container.isSelected
            item.container.isSelected = active
            if (active) {
                if (item.pill.background !== pillDrawable) item.pill.background = pillDrawable
                item.icon.imageTintList = activeCsl
                item.label.setTextColor(palette.accentBlueText)
                item.label.typeface = UiHelpers.fontUi(this, 700)
                if (!wasActive) UiHelpers.animateTapPop(item.pill)
            } else {
                if (item.pill.background != null) item.pill.background = null
                item.icon.imageTintList = mutedCsl
                item.label.setTextColor(palette.textSecondary)
                item.label.typeface = UiHelpers.fontUi(this, 500)
            }
        }
    }

    private val coalescedRefreshRunnable = Runnable {
        refreshPosted = false
        if (!isFinishing && !isDestroyed) {
            refreshCurrentTab()
        }
    }

    private fun scheduleRefresh() {
        mainHandler.post {
            if (refreshPosted) return@post
            refreshPosted = true
            mainHandler.postDelayed(coalescedRefreshRunnable, 80L)
        }
    }

    private fun refreshCurrentTab() {
        if (setupController.isVisible()) {
            setupController.refreshIfVisible()
            return
        }
        val requestedTab = activeTab
        ThreadRegistry.dbWriter.execute {
            val db = AlarmsDatabase.getInstance(this)
            val cfg = db.getConfigSnapshot()
            val stats = if (requestedTab == Tab.OVERVIEW) db.getStatsSnapshot() else null
            val health = if (requestedTab == Tab.OVERVIEW) HealthMonitor.inspect(this) else null
            val logs = if (requestedTab == Tab.LOGS) db.getAuditLogs(100) else emptyList()
            val chMetrics = if (requestedTab == Tab.ROUTING) {
                ChannelType.values().associateWith { ch ->
                    db.getStatValue("lat_${ch.id}") to db.getStatValue("bytes_${ch.id}")
                }
            } else emptyMap()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                lastLoadedCfg = cfg
                if (requestedTab != activeTab) return@runOnUiThread
                if (requestedTab == Tab.ROUTING) channelMetricsMap = chMetrics
                when (requestedTab) {
                    Tab.OVERVIEW -> if (stats != null && health != null) bindOverview(cfg, stats, health)
                    Tab.ROUTING -> bindRouting(cfg)
                    Tab.LOGS -> {
                        lastLoadedLogs = logs
                        bindLogs(cfg, logs)
                    }
                    Tab.SETTINGS -> bindSettings(cfg)
                }
            }
        }
    }

    // ==================== TAB 1: OVERVIEW ====================

    private fun getOrCreateOverviewView(): View {
        overviewView?.let { return it }
        val v = LayoutInflater.from(this).inflate(R.layout.tab_overview, tabHost, false)
        overviewView = v

        val holder = OverviewHolder(
            cardHero = v.findViewById(R.id.card_overview_hero),
            cardChannels = v.findViewById(R.id.card_overview_channels),
            divChannels = v.findViewById(R.id.div_overview_channels),
            tileAvgMs = v.findViewById(R.id.tile_avg_ms),
            tileTodayKb = v.findViewById(R.id.tile_today_kb),
            tileSent = v.findViewById(R.id.tile_sent),
            tileQueued = v.findViewById(R.id.tile_queued),
            labels = listOf(
                v.findViewById(R.id.lbl_avg_ms),
                v.findViewById(R.id.lbl_today_kb),
                v.findViewById(R.id.lbl_sent),
                v.findViewById(R.id.lbl_queued),
                v.findViewById(R.id.lbl_active_channels)
            ),
            ivLinkIcon = v.findViewById(R.id.iv_link_icon),
            brandTile = v.findViewById(R.id.brand_icon_tile),
            ivBrandAnchor = v.findViewById(R.id.iv_brand_anchor),
            tvDevice = v.findViewById(R.id.tv_overview_device),
            swMaster = v.findViewById(R.id.switch_master_engine),
            tvModeBadge = v.findViewById(R.id.tv_overview_mode),
            tvAvgMs = v.findViewById(R.id.tv_metric_avg_ms),
            tvTodayKb = v.findViewById(R.id.tv_metric_today_kb),
            tvSent = v.findViewById(R.id.tv_metric_sent),
            tvQueued = v.findViewById(R.id.tv_metric_queued),
            healthCard = v.findViewById(R.id.card_health_pill),
            healthIcon = v.findViewById(R.id.iv_health_icon),
            healthTitle = v.findViewById(R.id.tv_health_pill_title),
            issuesContainer = v.findViewById(R.id.health_issues_container),
            channelGrid = v.findViewById(R.id.ll_overview_channel_grid),
            tvChannelsSummary = v.findViewById(R.id.tv_overview_channels_summary),
            tvRecentsHint = v.findViewById(R.id.tv_overview_recents_hint),
            btnRetryAll = v.findViewById(R.id.btn_overview_retry_all),
            btnRunE2e = v.findViewById(R.id.btn_overview_run_e2e),
            btnLockNow = v.findViewById(R.id.btn_overview_lock_now)
        )
        overviewHolder = holder

        val ui700 = UiHelpers.fontUi(this, 700)
        val ui600 = UiHelpers.fontUi(this, 600)
        val ui400 = UiHelpers.fontUi(this, 400)
        val mono700 = UiHelpers.fontMono(this, 700)
        val mono400 = UiHelpers.fontMono(this, 400)
        holder.labels.forEach { it.typeface = ui700 }
        holder.tvDevice.typeface = ui700
        holder.tvModeBadge.typeface = mono700
        holder.tvAvgMs.typeface = mono700
        holder.tvTodayKb.typeface = mono700
        holder.tvSent.typeface = mono700
        holder.tvQueued.typeface = mono700
        holder.healthTitle.typeface = ui700
        holder.tvChannelsSummary.typeface = mono400
        holder.tvRecentsHint.typeface = ui400
        holder.btnRetryAll.typeface = ui600
        holder.btnRunE2e.typeface = ui700
        holder.btnLockNow.typeface = ui600

        holder.tileSent.setOnClickListener {
            UiHelpers.performKeypadTick(it)
            logFilterKey = "SENT"
            selectTab(Tab.LOGS)
        }
        holder.tileQueued.setOnClickListener {
            UiHelpers.performKeypadTick(it)
            logFilterKey = if (holder.boundFailed > 0) "FAIL" else "QUEUED"
            selectTab(Tab.LOGS)
        }

        holder.swMaster.setOnCheckedChangeListener { button, isChecked ->
            if (!button.isPressed) return@setOnCheckedChangeListener
            UiHelpers.performKeypadTick(button)
            val prevState = !isChecked
            ThreadRegistry.dbWriter.execute {
                val db = AlarmsDatabase.getInstance(this)
                db.setConfigValue(ConfigKey.ENGINE_ENABLED, isChecked.toString())
                val cfg = db.getConfigSnapshot()
                if (isChecked) {
                    if (cfg.powerMode == PowerMode.ANCHOR) SurvivalScheduler.startAnchorServiceSafe(this)
                    SurvivalScheduler.ensureAllJobsArmed(this, cfg)
                    ServiceLocator.outboxDispatcher(this).kickDispatch()
                } else {
                    SurvivalScheduler.stopAnchorService(this)
                }
                LifecycleNotifier.notifyConfigChanged(this, "Master Engine = $isChecked")
                runOnUiThread {
                    refreshCurrentTab()
                    showUndo(if (isChecked) "Engine enabled" else "Engine paused") {
                        ThreadRegistry.dbWriter.execute {
                            val undoDb = AlarmsDatabase.getInstance(this)
                            undoDb.setConfigValue(ConfigKey.ENGINE_ENABLED, prevState.toString())
                            val revertedCfg = undoDb.getConfigSnapshot()
                            if (prevState) {
                                if (revertedCfg.powerMode == PowerMode.ANCHOR) SurvivalScheduler.startAnchorServiceSafe(this)
                                SurvivalScheduler.ensureAllJobsArmed(this, revertedCfg)
                                ServiceLocator.outboxDispatcher(this).kickDispatch()
                            } else {
                                SurvivalScheduler.stopAnchorService(this)
                            }
                            LifecycleNotifier.notifyConfigChanged(this, "Master Engine reverted = $prevState")
                            runOnUiThread { refreshCurrentTab() }
                        }
                    }
                }
            }
        }

        holder.btnRetryAll.setOnClickListener {
            UiHelpers.performKeypadTick(it)
            ThreadRegistry.dbWriter.execute {
                val count = AlarmsDatabase.getInstance(this).enqueueRetryForFailedJobs()
                if (count > 0) ServiceLocator.outboxDispatcher(this).kickDispatch()
                runOnUiThread {
                    Toast.makeText(this, "Re-queued $count pending/failed jobs", Toast.LENGTH_SHORT).show()
                    refreshCurrentTab()
                }
            }
        }

        holder.btnRunE2e.setOnClickListener {
            UiHelpers.performKeypadTick(it)
            ToolModals.openE2eDiagnosticsModal(this, modalController) { refreshCurrentTab() }
        }

        holder.btnLockNow.setOnClickListener {
            UiHelpers.performKeypadTick(it)
            if (PinManager.hasPin(this)) {
                PinManager.lockNow()
                pinController.showUnlock { refreshCurrentTab() }
            } else {
                Toast.makeText(this, "No PIN configured yet", Toast.LENGTH_SHORT).show()
            }
        }
        return v
    }

    private fun bindOverview(cfg: ConfigSnapshot, stats: StatsSnapshot, health: SystemHealthReport) {
        val h = overviewHolder ?: return
        val palette = UiHelpers.resolvePalette(this, cfg.themeMode)
        val paletteChanged = h.boundPalette !== palette

        if (paletteChanged) {
            h.boundPalette = palette
            h.cardHero.background = UiHelpers.makeCardDrawable(this, palette, 16)
            h.cardChannels.background = UiHelpers.makeCardDrawable(this, palette, 16)
            h.divChannels.setBackgroundColor(palette.border)
            h.tileAvgMs.background = UiHelpers.makeMetricTileDrawable(this, palette, 12)
            h.tileTodayKb.background = UiHelpers.makeMetricTileDrawable(this, palette, 12)
            h.tileSent.background = UiHelpers.makeRippleTileDrawable(this, palette, 12)
            h.tileQueued.background = UiHelpers.makeRippleTileDrawable(this, palette, 12)
            h.labels.forEach { it.setTextColor(palette.textSecondary) }
            h.ivLinkIcon.imageTintList = UiHelpers.cachedColorStateList(palette.accentBlueText)
            h.tvDevice.setTextColor(palette.textPrimary)
            h.tvAvgMs.setTextColor(palette.textPrimary)
            h.tvTodayKb.setTextColor(palette.textPrimary)
            h.tvSent.setTextColor(palette.accentEmeraldText)
            h.tvChannelsSummary.setTextColor(palette.textPrimary)
            h.tvRecentsHint.setTextColor(palette.textSecondary)
            h.btnRetryAll.background = UiHelpers.makeSecondaryButtonDrawable(this, palette, 12)
            h.btnRetryAll.setTextColor(palette.textPrimary)
            h.btnRetryAll.compoundDrawableTintList = UiHelpers.cachedColorStateList(palette.textPrimary)
            h.btnRunE2e.background = UiHelpers.makePrimaryButtonDrawable(this, 12)
            val whiteColor = getColor(R.color.white)
            h.btnRunE2e.setTextColor(whiteColor)
            h.btnRunE2e.compoundDrawableTintList = UiHelpers.cachedColorStateList(whiteColor)
            h.btnLockNow.background = UiHelpers.makeSecondaryButtonDrawable(this, palette, 12)
            h.btnLockNow.setTextColor(palette.textSecondary)
            h.btnLockNow.compoundDrawableTintList = UiHelpers.cachedColorStateList(palette.textSecondary)
            h.boundModeKey = ""
            h.boundHealthSig = ""
            h.boundChannelSig = ""
        }

        if (h.boundDeviceTag != cfg.deviceTag) {
            h.boundDeviceTag = cfg.deviceTag
            h.tvDevice.text = "Alarms • ${cfg.deviceTag}"
        }
        if (h.swMaster.isChecked != cfg.engineEnabled) {
            h.swMaster.isChecked = cfg.engineEnabled
        }

        val paused = cfg.pausedUntilWallMs > System.currentTimeMillis()
        val activeChannelCount = cfg.activeChannels().size
        val modeKey = when {
            !cfg.engineEnabled -> "PAUSED"
            paused -> "TIMED_PAUSE"
            activeChannelCount == 0 -> "NO_CH"
            health.anchorActive && cfg.powerMode == PowerMode.ANCHOR -> "ANCHOR_ON"
            health.anchorActive -> "ZERO_IDLE"
            else -> "STANDBY"
        }
        if (h.boundModeKey != modeKey) {
            h.boundModeKey = modeKey
            val brandTint: Int
            val brandDim: Int
            val badgeBorder: Int
            val badgeLabel: String
            when (modeKey) {
                "PAUSED" -> {
                    brandTint = palette.accentCrimsonText; brandDim = palette.accentCrimsonDim
                    badgeBorder = palette.accentCrimsonBorder; badgeLabel = "● ENGINE PAUSED"
                }
                "TIMED_PAUSE" -> {
                    brandTint = palette.accentAmberText; brandDim = palette.accentAmberDim
                    badgeBorder = palette.accentAmberBorder; badgeLabel = "● TIMED PAUSE"
                }
                "NO_CH" -> {
                    brandTint = palette.accentAmberText; brandDim = palette.accentAmberDim
                    badgeBorder = palette.accentAmberBorder; badgeLabel = "● NO CHANNELS"
                }
                "ANCHOR_ON" -> {
                    brandTint = palette.accentEmeraldText; brandDim = palette.accentEmeraldDim
                    badgeBorder = palette.accentEmeraldBorder; badgeLabel = "● ANCHOR ACTIVE"
                }
                "ZERO_IDLE" -> {
                    brandTint = palette.accentEmeraldText; brandDim = palette.accentEmeraldDim
                    badgeBorder = palette.accentEmeraldBorder; badgeLabel = "● ZERO-IDLE ARMED"
                }
                else -> {
                    brandTint = palette.accentAmberText; brandDim = palette.accentAmberDim
                    badgeBorder = palette.accentAmberBorder; badgeLabel = "● ANCHOR STANDBY"
                }
            }
            h.brandTile.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(brandDim)
                cornerRadius = UiHelpers.dp(this@MainActivity, 12).toFloat()
            }
            h.ivBrandAnchor.imageTintList = UiHelpers.cachedColorStateList(brandTint)
            h.tvModeBadge.background = UiHelpers.makePillDrawable(this, brandDim, badgeBorder)
            h.tvModeBadge.setTextColor(brandTint)
            h.tvModeBadge.text = badgeLabel
        }

        if (h.boundAvgMs != stats.avgLatencyMs) {
            h.boundAvgMs = stats.avgLatencyMs
            h.tvAvgMs.text = "${stats.avgLatencyMs} ms"
        }
        if (h.boundTodayBytes != stats.todayBytesL3L4) {
            h.boundTodayBytes = stats.todayBytesL3L4
            h.tvTodayKb.text = "${stats.todayBytesL3L4 / 1024L} KB"
        }
        if (h.boundSent != stats.totalSent) {
            h.boundSent = stats.totalSent
            h.tvSent.text = "${stats.totalSent}"
        }
        val queuedTotal = stats.queuedCount + stats.retryCount
        if (h.boundQueued != queuedTotal || h.boundFailed != stats.totalFailed) {
            h.boundQueued = queuedTotal
            h.boundFailed = stats.totalFailed
            h.tvQueued.text = "$queuedTotal / ${stats.totalFailed}"
            h.tvQueued.setTextColor(if (stats.totalFailed > 0) palette.accentCrimsonText else palette.accentAmberText)
        }

        // Rebuild health banner ONLY when nominal state or issue list actually changed
        val healthSig = if (health.nominal) "NOMINAL" else health.issues.joinToString("|") { "${it.key}:${it.title}" }
        if (h.boundHealthSig != healthSig) {
            val hadPrev = h.boundHealthSig.isNotEmpty()
            h.boundHealthSig = healthSig
            h.issuesContainer.removeAllViews()
            if (health.nominal) {
                h.healthCard.background = UiHelpers.makePillDrawable(this, palette.accentEmeraldDim, palette.accentEmeraldBorder, radiusDp = 14)
                h.healthIcon.setImageResource(R.drawable.ic_check_circle)
                h.healthIcon.imageTintList = UiHelpers.cachedColorStateList(palette.accentEmeraldText)
                h.healthTitle.setTextColor(palette.accentEmeraldText)
                h.healthTitle.text = "SYSTEM NOMINAL  •  ALL SYSTEMS READY"
                h.issuesContainer.visibility = View.GONE
            } else {
                h.healthCard.background = UiHelpers.makePillDrawable(this, palette.accentAmberDim, palette.accentAmberBorder, radiusDp = 14)
                h.healthIcon.setImageResource(R.drawable.ic_warning)
                h.healthIcon.imageTintList = UiHelpers.cachedColorStateList(palette.accentAmberText)
                h.healthTitle.setTextColor(palette.accentAmberText)
                h.healthTitle.text = "${health.issues.size} HEALTH ALERT(S)  •  ACTION REQUIRED"
                h.issuesContainer.visibility = View.VISIBLE
                for (issue in health.issues) {
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, UiHelpers.dp(this@MainActivity, 6), 0, UiHelpers.dp(this@MainActivity, 4))
                    }
                    val txtCol = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = UiHelpers.dp(this@MainActivity, 8)
                        }
                    }
                    txtCol.addView(TextView(this).apply {
                        text = issue.title
                        setTextColor(palette.textPrimary)
                        typeface = UiHelpers.fontUi(this@MainActivity, 600)
                        textSize = 13f
                    })
                    txtCol.addView(TextView(this).apply {
                        text = issue.detail
                        setTextColor(palette.textSecondary)
                        typeface = UiHelpers.fontUi(this@MainActivity, 400)
                        textSize = 11f
                    })
                    val fixBtn = Button(this, null, 0, android.R.style.Widget_DeviceDefault_Button_Borderless).apply {
                        text = issue.actionLabel
                        isAllCaps = false
                        typeface = UiHelpers.fontUi(this@MainActivity, 700)
                        background = UiHelpers.makePrimaryButtonDrawable(this@MainActivity, 10)
                        setTextColor(getColor(R.color.white))
                        textSize = 12f
                        minHeight = UiHelpers.dp(this@MainActivity, 48)
                        minWidth = UiHelpers.dp(this@MainActivity, 68)
                        setPadding(UiHelpers.dp(this@MainActivity, 12), 0, UiHelpers.dp(this@MainActivity, 12), 0)
                        setOnClickListener { UiHelpers.performKeypadTick(it); handleHealthFix(issue.key) }
                    }
                    row.addView(txtCol)
                    row.addView(fixBtn)
                    h.issuesContainer.addView(row)
                }
            }
            if (hadPrev) UiHelpers.animateFadeSlideIn(h.healthCard, distanceDp = 4, durationMs = 150L)
        }

        // Rebuild 2x2 Channel Status Matrix ONLY when channel states or circuit breakers changed
        val dispatcher = ServiceLocator.outboxDispatcher(this)
        val chSpecs = listOf(
            Triple(ChannelType.WEBHOOK, "Webhook", cfg.webhookEnabled to cfg.webhookVerified),
            Triple(ChannelType.TELEGRAM, "Telegram", cfg.tgEnabled to cfg.tgVerified),
            Triple(ChannelType.SMS, "SMS Bridge", cfg.smsFwdEnabled to cfg.smsFwdVerified),
            Triple(ChannelType.SMTP, "SMTP Mail", cfg.smtpEnabled to cfg.smtpVerified)
        )
        val chSig = buildString(48) {
            for ((ch, _, st) in chSpecs) {
                append(ch.id).append(':')
                    .append(if (st.first) '1' else '0')
                    .append(if (st.second) '1' else '0')
                    .append(if (dispatcher.isCircuitOpen(ch)) '1' else '0')
                    .append(';')
            }
        }
        if (h.boundChannelSig != chSig) {
            h.boundChannelSig = chSig
            h.channelGrid.removeAllViews()
            for (pair in chSpecs.chunked(2)) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    isBaselineAligned = false
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = UiHelpers.dp(this@MainActivity, 8) }
                }
                pair.forEachIndexed { idx, (ch, name, state) ->
                    val (enabled, verified) = state
                    val cbOpen = dispatcher.isCircuitOpen(ch)
                    val (chTint, chDim) = UiHelpers.channelColorPair(palette, ch)
                    val statusTxt = when {
                        cbOpen -> "● OPEN"
                        verified -> "● READY"
                        enabled -> "● ACTIVE"
                        else -> "○ OFF"
                    }
                    val chip = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = UiHelpers.makeRippleTileDrawable(this@MainActivity, palette, 12)
                        minimumHeight = UiHelpers.dp(this@MainActivity, 52)
                        contentDescription = "$name channel, ${statusTxt.removePrefix("● ").removePrefix("○ ")}. Tap to configure."
                        setPadding(
                            UiHelpers.dp(this@MainActivity, 10),
                            UiHelpers.dp(this@MainActivity, 9),
                            UiHelpers.dp(this@MainActivity, 10),
                            UiHelpers.dp(this@MainActivity, 9)
                        )
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (idx == 0) marginEnd = UiHelpers.dp(this@MainActivity, 5)
                            else marginStart = UiHelpers.dp(this@MainActivity, 5)
                        }
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            UiHelpers.performKeypadTick(it)
                            ChannelModals.openChannelEditor(this@MainActivity, modalController, ch) { refreshCurrentTab() }
                        }
                    }
                    val iconTint = if (enabled) chTint else palette.textMuted
                    val iconBg = if (enabled) chDim else palette.sheet
                    chip.addView(UiHelpers.makeIconTile(this, UiHelpers.channelIconRes(ch), iconTint, iconBg, sizeDp = 30, iconSizeDp = 15, radiusDp = 8))
                    val col = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginStart = UiHelpers.dp(this@MainActivity, 8)
                        }
                    }
                    col.addView(TextView(this).apply {
                        text = name
                        setTextColor(if (enabled) palette.textPrimary else palette.textSecondary)
                        typeface = UiHelpers.fontUi(this@MainActivity, 600)
                        textSize = 12f
                        maxLines = 1
                    })
                    val statusColor = when {
                        cbOpen -> palette.accentCrimsonText
                        verified -> palette.accentEmeraldText
                        enabled -> palette.accentBlueText
                        else -> palette.textMuted
                    }
                    col.addView(TextView(this).apply {
                        text = statusTxt
                        setTextColor(statusColor)
                        typeface = UiHelpers.fontMono(this@MainActivity, 700)
                        textSize = 10f
                    })
                    chip.addView(col)
                    row.addView(chip)
                }
                h.channelGrid.addView(row)
            }
        }

        val net = ServiceLocator.networkMonitor(this).inspect()
        val netSig = "${net.transport}|${net.validated}|${net.is2gSurvivalActive}|${cfg.tgRemoteEnabled}|${cfg.tgPollerMode.id}"
        if (h.boundNetSig != netSig) {
            h.boundNetSig = netSig
            h.tvChannelsSummary.text =
                "Transport: ${net.transport}  •  Validated: ${if (net.validated) "Yes" else "No"}\n" +
                    "2G Survival: ${if (net.is2gSurvivalActive) "Active" else "Standby"}  •  Remote Bot: ${if (cfg.tgRemoteEnabled) cfg.tgPollerMode.label else "Disabled"}"
        }
        val hint = OemSurvivalHelper.getOemRecentsLockHint()
        if (h.boundHint != hint) {
            h.boundHint = hint
            h.tvRecentsHint.text = hint
        }
    }

    private fun handleHealthFix(issueKey: String) {
        when (issueKey) {
            "perm_sms" -> {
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
                requestPermissions(perms.toTypedArray(), REQ_PERMISSIONS)
            }
            "battery_opt" -> try { startActivity(OemSurvivalHelper.buildBatteryOptimizationIntent(this)) } catch (_: Throwable) {}
            "exact_alarm" -> try { startActivity(OemSurvivalHelper.buildExactAlarmSettingsIntent(this)) } catch (_: Throwable) {}
            "anchor_notif" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_PERMISSIONS)
                } else {
                    try { startActivity(OemSurvivalHelper.buildNotificationSettingsIntent(this)) } catch (_: Throwable) {}
                }
            }
            "tg_409" -> ChannelModals.openChannelEditor(this, modalController, ChannelType.TELEGRAM) { refreshCurrentTab() }
            "keystore_safe" -> Toast.makeText(this, "Unlock lockscreen & re-save credentials if needed", Toast.LENGTH_LONG).show()
            "clock_skew" -> ServiceLocator.networkMonitor(this).clearClockSkewFlag().also { refreshCurrentTab() }
            "no_channel" -> selectTab(Tab.ROUTING)
        }
    }

    // ==================== TAB 2: ROUTING ====================

    private fun getOrCreateRoutingView(): View {
        routingView?.let { return it }
        val v = LayoutInflater.from(this).inflate(R.layout.tab_routing, tabHost, false)
        routingView = v
        val holder = RoutingHolder(
            segHost = v.findViewById(R.id.ll_routing_seg_host),
            segDest = v.findViewById(R.id.seg_destinations),
            segRules = v.findViewById(R.id.seg_rules),
            container = v.findViewById(R.id.routing_content_container)
        )
        routingHolder = holder
        holder.segDest.setOnClickListener {
            if (routingShowRules) {
                UiHelpers.performKeypadTick(it)
                routingShowRules = false
                lastLoadedCfg?.let { cfg -> bindRouting(cfg) } ?: refreshCurrentTab()
            }
        }
        holder.segRules.setOnClickListener {
            if (!routingShowRules) {
                UiHelpers.performKeypadTick(it)
                routingShowRules = true
                lastLoadedCfg?.let { cfg -> bindRouting(cfg) } ?: refreshCurrentTab()
            }
        }
        return v
    }

    private fun bindRouting(cfg: ConfigSnapshot) {
        val h = routingHolder ?: return
        val palette = UiHelpers.resolvePalette(this, cfg.themeMode)
        val paletteChanged = h.boundPalette !== palette
        if (paletteChanged) {
            h.boundPalette = palette
            h.segHost.background = UiHelpers.makeSurfaceDrawable(this, palette, 12)
            h.boundShowRules = -1
            h.boundSig = 0
        }

        val showRulesInt = if (routingShowRules) 1 else 0
        if (h.boundShowRules != showRulesInt) {
            h.boundShowRules = showRulesInt
            h.segDest.isSelected = !routingShowRules
            h.segRules.isSelected = routingShowRules
            if (!routingShowRules) {
                h.segDest.background = UiHelpers.makePrimaryButtonDrawable(this, 9)
                h.segDest.setTextColor(getColor(R.color.white))
                h.segDest.typeface = UiHelpers.fontUi(this, 700)
                h.segRules.background = null
                h.segRules.setTextColor(palette.textSecondary)
                h.segRules.typeface = UiHelpers.fontUi(this, 500)
            } else {
                h.segRules.background = UiHelpers.makePrimaryButtonDrawable(this, 9)
                h.segRules.setTextColor(getColor(R.color.white))
                h.segRules.typeface = UiHelpers.fontUi(this, 700)
                h.segDest.background = null
                h.segDest.setTextColor(palette.textSecondary)
                h.segDest.typeface = UiHelpers.fontUi(this, 500)
            }
        }

        val q1 = if (!routingShowRules) SmsUsageMonitor.getStatus(this, 1) else null
        val dispatcher = ServiceLocator.outboxDispatcher(this)
        val sig = if (!routingShowRules) {
            var hash = 17
            hash = 31 * hash + cfg.webhookEnabled.hashCode()
            hash = 31 * hash + cfg.webhookVerified.hashCode()
            hash = 31 * hash + cfg.webhookUrl.hashCode()
            hash = 31 * hash + cfg.webhookFormat.hashCode()
            hash = 31 * hash + cfg.tgEnabled.hashCode()
            hash = 31 * hash + cfg.tgVerified.hashCode()
            hash = 31 * hash + cfg.tgBotUsername.hashCode()
            hash = 31 * hash + cfg.tgChatId.hashCode()
            hash = 31 * hash + cfg.smsFwdEnabled.hashCode()
            hash = 31 * hash + cfg.smsFwdVerified.hashCode()
            hash = 31 * hash + cfg.smsFwdTargets.hashCode()
            hash = 31 * hash + (q1?.segmentsLast60s ?: 0)
            hash = 31 * hash + cfg.smtpEnabled.hashCode()
            hash = 31 * hash + cfg.smtpVerified.hashCode()
            hash = 31 * hash + cfg.smtpHost.hashCode()
            hash = 31 * hash + cfg.smtpPort
            hash = 31 * hash + cfg.smtpToAddresses.hashCode()
            hash = 31 * hash + cfg.fallbackTrigger.hashCode()
            hash = 31 * hash + (cfg.fallbackChannel?.hashCode() ?: 0)
            hash = 31 * hash + cfg.fallbackAfterRetries
            hash = 31 * hash + channelMetricsMap.hashCode()
            hash = 31 * hash + routingInlineFeedback.hashCode()
            for (ch in ChannelType.values()) hash = 31 * hash + dispatcher.isCircuitOpen(ch).hashCode()
            hash
        } else {
            var hash = 53
            hash = 31 * hash + cfg.routingRules.hashCode()
            hash = 31 * hash + cfg.quietHoursEnabled.hashCode()
            hash = 31 * hash + cfg.quietStartHour
            hash = 31 * hash + cfg.quietEndHour
            hash = 31 * hash + cfg.quietOtpBypass.hashCode()
            hash = 31 * hash + cfg.maskRegex.hashCode()
            hash = 31 * hash + cfg.ignoreClass0.hashCode()
            hash = 31 * hash + cfg.otpPinningEnabled.hashCode()
            hash
        }
        if (h.boundSig == sig && h.container.childCount > 0) return
        h.boundSig = sig

        val container = h.container
        container.removeAllViews()

        if (!routingShowRules) {
            val q1 = SmsUsageMonitor.getStatus(this, 1)
            val rows = listOf(
                Triple(ChannelType.WEBHOOK, "Webhook / REST API", if (cfg.webhookEnabled) "${cfg.webhookUrl} (${cfg.webhookFormat.label})" else "Not enabled — tap Configure to set up") to cfg.webhookVerified,
                Triple(ChannelType.TELEGRAM, "Telegram Bot API", if (cfg.tgEnabled) "@${cfg.tgBotUsername.ifBlank { "bot" }} → ${cfg.tgChatId}" else "Not enabled — tap Configure to set up") to cfg.tgVerified,
                Triple(ChannelType.SMS, "SMS-to-SMS Bridge", if (cfg.smsFwdEnabled) "${cfg.smsFwdTargets} (${q1.segmentsLast60s}/${q1.maxPer60s} 60s)" else "Not enabled — tap Configure to set up") to cfg.smsFwdVerified,
                Triple(ChannelType.SMTP, "Universal SMTP", if (cfg.smtpEnabled) "${cfg.smtpHost}:${cfg.smtpPort} → ${cfg.smtpToAddresses}" else "Not enabled — tap Configure to set up") to cfg.smtpVerified
            )
            for ((meta, verified) in rows) {
                val (ch, title, summary) = meta
                val enabled = when (ch) {
                    ChannelType.WEBHOOK -> cfg.webhookEnabled
                    ChannelType.TELEGRAM -> cfg.tgEnabled
                    ChannelType.SMS -> cfg.smsFwdEnabled
                    ChannelType.SMTP -> cfg.smtpEnabled
                }
                val enableKey = when (ch) {
                    ChannelType.WEBHOOK -> ConfigKey.WEBHOOK_ENABLED
                    ChannelType.TELEGRAM -> ConfigKey.TG_ENABLED
                    ChannelType.SMS -> ConfigKey.SMS_FWD_ENABLED
                    ChannelType.SMTP -> ConfigKey.SMTP_ENABLED
                }
                val cbOpen = ServiceLocator.outboxDispatcher(this).isCircuitOpen(ch)
                val (lastLat, lastBytes) = channelMetricsMap[ch] ?: (0L to 0L)
                val latBadge = when {
                    lastLat > 0L && lastBytes > 0L -> "${lastLat}ms • ${lastBytes}B"
                    lastLat > 0L -> "${lastLat}ms"
                    else -> "No probe yet"
                }
                val (chColor, chDim) = UiHelpers.channelColorPair(palette, ch)
                val card = UiHelpers.makeCard(this, palette)

                val topRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                topRow.addView(
                    UiHelpers.makeIconTile(
                        this,
                        UiHelpers.channelIconRes(ch),
                        if (enabled) chColor else palette.textMuted,
                        if (enabled) chDim else palette.sheet,
                        sizeDp = 42,
                        iconSizeDp = 21,
                        radiusDp = 11
                    )
                )
                val titleCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = UiHelpers.dp(this@MainActivity, 12)
                        marginEnd = UiHelpers.dp(this@MainActivity, 8)
                    }
                }
                titleCol.addView(TextView(this).apply {
                    text = title
                    setTextColor(palette.textPrimary)
                    typeface = UiHelpers.fontUi(this@MainActivity, 700)
                    textSize = 15f
                    maxLines = 1
                })
                val badgeRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, UiHelpers.dp(this@MainActivity, 4), 0, 0)
                }
                badgeRow.addView(
                    when {
                        cbOpen -> UiHelpers.makePillBadge(this, "CIRCUIT OPEN", palette.accentCrimsonText, palette.accentCrimsonDim, palette.accentCrimsonBorder)
                        verified -> UiHelpers.makePillBadge(this, "VERIFIED", palette.accentEmeraldText, palette.accentEmeraldDim, palette.accentEmeraldBorder)
                        enabled -> UiHelpers.makePillBadge(this, "ACTIVE", palette.accentBlueText, palette.accentBlueDim, palette.accentBlueBorder)
                        else -> UiHelpers.makePillBadge(this, "OFF", palette.textMuted, palette.sheet, palette.border)
                    }
                )
                badgeRow.addView(TextView(this).apply {
                    text = "  $latBadge"
                    setTextColor(palette.textSecondary)
                    textSize = 10.5f
                    fontFeatureSettings = "tnum"
                    typeface = UiHelpers.fontMono(this@MainActivity, 500)
                })
                titleCol.addView(badgeRow)

                val toggle = Switch(this).apply {
                    isChecked = enabled
                    contentDescription = "Toggle $title"
                    minimumHeight = UiHelpers.dp(this@MainActivity, 48)
                    minimumWidth = UiHelpers.dp(this@MainActivity, 48)
                    setOnCheckedChangeListener { btn, checked ->
                        if (!btn.isPressed) return@setOnCheckedChangeListener
                        updateConfigAndRefresh(mapOf(enableKey to checked.toString()))
                    }
                }
                topRow.addView(titleCol)
                topRow.addView(toggle)
                card.addView(topRow)

                card.addView(TextView(this).apply {
                    text = summary
                    setTextColor(palette.textSecondary)
                    typeface = UiHelpers.fontUi(this@MainActivity, 400)
                    textSize = 12f
                    setPadding(0, UiHelpers.dp(this@MainActivity, 10), 0, UiHelpers.dp(this@MainActivity, 4))
                })

                val inlineFeedback = routingInlineFeedback[ch]
                val tvTestFeedback = TextView(this).apply {
                    textSize = 11f
                    typeface = UiHelpers.fontMono(this@MainActivity, 600)
                    if (inlineFeedback != null) {
                        visibility = View.VISIBLE
                        text = inlineFeedback.second
                        setTextColor(if (inlineFeedback.first) palette.accentEmeraldText else palette.accentCrimsonText)
                        setPadding(0, UiHelpers.dp(this@MainActivity, 4), 0, UiHelpers.dp(this@MainActivity, 4))
                    } else {
                        visibility = View.GONE
                    }
                }
                card.addView(tvTestFeedback)

                val btnRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, UiHelpers.dp(this@MainActivity, 4), 0, 0)
                }
                val cfgBtn = UiHelpers.makeActionButton(this, palette, "Configure", primary = false) {
                    ChannelModals.openChannelEditor(this, modalController, ch) { refreshCurrentTab() }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, UiHelpers.dp(this@MainActivity, 48), 1f).apply {
                        marginEnd = UiHelpers.dp(this@MainActivity, 8)
                    }
                }
                val testBtn = UiHelpers.makeActionButton(this, palette, "Test Probe", primary = enabled) {
                    tvTestFeedback.visibility = View.VISIBLE
                    tvTestFeedback.setTextColor(palette.accentBlueText)
                    tvTestFeedback.text = "… TESTING"
                    ChannelModals.runInlineChannelTest(this, ch) { res ->
                        val bytes = res.bytesL3L4.coerceAtLeast(res.bytesL7)
                        val msg = if (res.success) "● OK  •  ${res.latencyMs}ms  •  ${bytes}B"
                        else "● ERR  •  ${res.message}"
                        routingInlineFeedback[ch] = res.success to msg
                        refreshCurrentTab()
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, UiHelpers.dp(this@MainActivity, 48), 1f)
                }
                btnRow.addView(cfgBtn)
                btnRow.addView(testBtn)
                card.addView(btnRow)

                if (cbOpen) {
                    card.addView(UiHelpers.makeActionButton(this, palette, "Reset Circuit Breaker", primary = false, danger = true) {
                        ServiceLocator.outboxDispatcher(this).resetCircuitBreaker(ch)
                        refreshCurrentTab()
                    })
                }
                container.addView(card)
            }

            // Fallback chain summary card
            val fbCard = UiHelpers.makeCard(this, palette)
            val fbTop = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            fbTop.addView(UiHelpers.makeIconTile(this, R.drawable.ic_nav_routing, palette.accentAmberText, palette.accentAmberDim, sizeDp = 36, iconSizeDp = 18, radiusDp = 10))
            val fbTxtCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = UiHelpers.dp(this@MainActivity, 12)
                }
            }
            fbTxtCol.addView(TextView(this).apply {
                text = "FALLBACK DELIVERY CHAIN"
                setTextColor(palette.textSecondary)
                textSize = 10.5f
                letterSpacing = 0.08f
                typeface = UiHelpers.fontUi(this@MainActivity, 700)
            })
            fbTxtCol.addView(TextView(this).apply {
                text = "${cfg.fallbackTrigger.label} → ${cfg.fallbackChannel?.label ?: "None"}" +
                    if (cfg.fallbackTrigger == FallbackTrigger.AFTER_N_RETRIES) " (after ${cfg.fallbackAfterRetries} retries)" else ""
                setTextColor(palette.textPrimary)
                typeface = UiHelpers.fontUi(this@MainActivity, 600)
                textSize = 13f
                setPadding(0, UiHelpers.dp(this@MainActivity, 2), 0, 0)
            })
            fbTop.addView(fbTxtCol)
            fbCard.addView(fbTop)
            fbCard.addView(UiHelpers.makeActionButton(this, palette, "Edit Fallback Chain", primary = false) {
                openFallbackEditor(cfg)
            })
            container.addView(fbCard)
        } else {
            container.addView(UiHelpers.makeActionButton(this, palette, "Open Offline Dry-Run Simulator", primary = true) {
                ToolModals.openDryRunSimulator(this, modalController)
            })
            container.addView(UiHelpers.makeActionButton(this, palette, "+  Add Custom Routing Rule", primary = false) {
                ToolModals.openRuleEditor(this, modalController, null) { refreshCurrentTab() }
            })

            val catchAllOn = cfg.routingRules.any { it.enabled && it.senderFilter == "*" && it.keywordFilter.isBlank() }
            val defaultsCard = UiHelpers.makeCard(this, palette).apply {
                layoutParams = (layoutParams as LinearLayout.LayoutParams).apply {
                    topMargin = UiHelpers.dp(this@MainActivity, 12)
                }
            }
            defaultsCard.addView(TextView(this).apply {
                text = "GLOBAL ROUTING DEFAULTS"
                setTextColor(palette.accentBlueText)
                textSize = 10.5f
                letterSpacing = 0.08f
                typeface = UiHelpers.fontUi(this@MainActivity, 700)
            })
            defaultsCard.addView(TextView(this).apply {
                val quietTxt = if (cfg.quietHoursEnabled) {
                    "${cfg.quietStartHour}:00–${cfg.quietEndHour}:00 (OTP override: ${if (cfg.quietOtpBypass) "ON" else "OFF"})"
                } else "Off"
                val maskTxt = if (cfg.maskRegex.isNotBlank()) "Active (${cfg.maskRegex})" else "Off"
                text = "Catch-All: ${if (catchAllOn) "ON" else "Custom Only"}\n" +
                    "Quiet Hours: $quietTxt\n" +
                    "Regex Mask: $maskTxt"
                setTextColor(palette.textPrimary)
                textSize = 12f
                typeface = UiHelpers.fontMono(this@MainActivity, 400)
                setLineSpacing(0f, 1.35f)
                setPadding(0, UiHelpers.dp(this@MainActivity, 6), 0, UiHelpers.dp(this@MainActivity, 6))
            })
            defaultsCard.addView(UiHelpers.makeDivider(this, palette, 4))
            val (c0Row, _) = UiHelpers.makeSwitchRow(
                this, palette,
                "Ignore Class-0 Flash SMS",
                "Drops ephemeral Flash popups before forwarding",
                cfg.ignoreClass0
            ) { checked ->
                updateConfigAndRefresh(mapOf(ConfigKey.IGNORE_CLASS_0 to checked.toString()))
            }
            defaultsCard.addView(c0Row)

            val (otpRow, _) = UiHelpers.makeSwitchRow(
                this, palette,
                "OTP Priority Pinning (P0 LIFO)",
                "Preempts standard P1/P2 backlog on dispatch",
                cfg.otpPinningEnabled
            ) { checked ->
                updateConfigAndRefresh(mapOf(ConfigKey.OTP_PINNING_ENABLED to checked.toString()))
            }
            defaultsCard.addView(otpRow)

            defaultsCard.addView(UiHelpers.makeActionButton(this, palette, "Edit Quiet Hours & Regex Mask", primary = false) {
                openQuietAndMaskEditor(cfg)
            })
            container.addView(defaultsCard)

            container.addView(UiHelpers.makeSectionHeader(this, palette, "ACTIVE ROUTING RULES (${cfg.routingRules.size})"))

            for (rule in cfg.routingRules) {
                val card = UiHelpers.makeCard(this, palette)
                val targets = if (rule.targetChannels.isEmpty()) "All Active Channels"
                else rule.targetChannels.joinToString(", ") { it.label }
                val headRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                headRow.addView(TextView(this).apply {
                    text = rule.name
                    setTextColor(if (rule.enabled) palette.textPrimary else palette.textMuted)
                    textSize = 14.5f
                    typeface = UiHelpers.fontUi(this@MainActivity, 700)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = UiHelpers.dp(this@MainActivity, 6)
                    }
                })
                rule.priorityOverride?.let { p ->
                    val (pFg, pBg, pBrd) = when (p) {
                        0 -> Triple(palette.accentAmberText, palette.accentAmberDim, palette.accentAmberBorder)
                        1 -> Triple(palette.accentBlueText, palette.accentBlueDim, palette.accentBlueBorder)
                        else -> Triple(palette.textSecondary, palette.sheet, palette.border)
                    }
                    headRow.addView(UiHelpers.makePillBadge(this, "P$p", pFg, pBg, pBrd).apply {
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            marginEnd = UiHelpers.dp(this@MainActivity, 4)
                        }
                    })
                }
                if (rule.maskRegex.isNotBlank()) {
                    headRow.addView(UiHelpers.makePillBadge(this, "MASK", palette.accentViolet, palette.accentVioletDim, palette.borderStrong).apply {
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            marginEnd = UiHelpers.dp(this@MainActivity, 4)
                        }
                    })
                }
                headRow.addView(
                    if (rule.enabled) UiHelpers.makePillBadge(this, "ON", palette.accentEmeraldText, palette.accentEmeraldDim, palette.accentEmeraldBorder)
                    else UiHelpers.makePillBadge(this, "OFF", palette.textMuted, palette.sheet, palette.border)
                )
                card.addView(headRow)
                card.addView(TextView(this).apply {
                    text = "Sender: ${rule.senderFilter}  •  Kw: ${rule.keywordFilter.ifEmpty { "*" }}  •  SIM: ${if (rule.simFilter == 0) "Any" else "SIM${rule.simFilter}"}\n" +
                        "Targets: $targets"
                    setTextColor(palette.textSecondary)
                    typeface = UiHelpers.fontMono(this@MainActivity, 400)
                    setLineSpacing(0f, 1.3f)
                    textSize = 11.5f
                    setPadding(0, UiHelpers.dp(this@MainActivity, 6), 0, UiHelpers.dp(this@MainActivity, 4))
                })
                val actRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                val editBtn = UiHelpers.makeActionButton(this, palette, "Edit Rule", primary = false) {
                    ToolModals.openRuleEditor(this, modalController, rule) { refreshCurrentTab() }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, UiHelpers.dp(this@MainActivity, 48), 1f).apply {
                        if (cfg.routingRules.size > 1) marginEnd = UiHelpers.dp(this@MainActivity, 8)
                    }
                }
                actRow.addView(editBtn)
                if (cfg.routingRules.size > 1) {
                    val delBtn = UiHelpers.makeActionButton(this, palette, "Delete", primary = false, danger = true) {
                        val snapshotRules = cfg.routingRules
                        val nextRules = snapshotRules.filter { it.id != rule.id }
                        ThreadRegistry.dbWriter.execute {
                            AlarmsDatabase.getInstance(this).saveRoutingRules(nextRules)
                            runOnUiThread {
                                refreshCurrentTab()
                                showUndo("Deleted '${rule.name}'") {
                                    ThreadRegistry.dbWriter.execute {
                                        AlarmsDatabase.getInstance(this).saveRoutingRules(snapshotRules)
                                        runOnUiThread { refreshCurrentTab() }
                                    }
                                }
                            }
                        }
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(0, UiHelpers.dp(this@MainActivity, 48), 0.7f)
                    }
                    actRow.addView(delBtn)
                }
                card.addView(actRow)
                container.addView(card)
            }
        }
    }

    // ==================== TAB 3: LOGS ====================

    private fun getOrCreateLogsView(): View {
        logsView?.let { return it }
        val v = LayoutInflater.from(this).inflate(R.layout.tab_logs, tabHost, false)
        logsView = v

        val palette = UiHelpers.resolvePalette(this, AlarmsDatabase.peekConfigSafe(this).themeMode)
        val adapter = AuditLogAdapter(this, palette) { refId ->
            ThreadRegistry.dbWriter.execute {
                val n = AlarmsDatabase.getInstance(this).retrySingleRef(refId)
                if (n > 0) ServiceLocator.outboxDispatcher(this).kickDispatch()
                runOnUiThread {
                    Toast.makeText(this, "Retrying #$refId", Toast.LENGTH_SHORT).show()
                    refreshCurrentTab()
                }
            }
        }
        auditAdapter = adapter
        val listView = v.findViewById<ListView>(R.id.lv_audit_logs)
        listView.adapter = adapter

        val chipScroll = v.findViewById<HorizontalScrollView>(R.id.logs_chip_scroll)
        UiHelpers.applyHorizontalGestureExclusion(chipScroll)

        val holder = LogsHolder(
            chipContainer = v.findViewById(R.id.logs_chip_container),
            tvCount = v.findViewById(R.id.tv_logs_count),
            chipExportTxt = v.findViewById(R.id.chip_export_txt),
            chipExportCsv = v.findViewById(R.id.chip_export_csv),
            chipExportFlight = v.findViewById(R.id.chip_export_flight),
            listView = listView,
            emptyBox = v.findViewById(R.id.ll_logs_empty),
            emptyIconBg = v.findViewById(R.id.fl_logs_empty_icon),
            ivEmpty = v.findViewById(R.id.iv_logs_empty),
            tvEmptyTitle = v.findViewById(R.id.tv_logs_empty_title),
            tvEmptySub = v.findViewById(R.id.tv_logs_empty_sub)
        )
        logsHolder = holder
        holder.tvCount.typeface = UiHelpers.fontMono(this, 500)
        holder.chipExportTxt.typeface = UiHelpers.fontUi(this, 600)
        holder.chipExportCsv.typeface = UiHelpers.fontUi(this, 600)
        holder.chipExportFlight.typeface = UiHelpers.fontUi(this, 600)
        holder.tvEmptyTitle.typeface = UiHelpers.fontUi(this, 700)
        holder.tvEmptySub.typeface = UiHelpers.fontUi(this, 400)

        // Build static filter chips ONCE and only restyle active state on click
        val filters = listOf(
            "ALL" to "All",
            "QUEUED" to "Queued",
            "RETRYING" to "Retrying",
            "SENT" to "Sent",
            "FAIL" to "Failed",
            "CMD" to "Commands"
        )
        val filterChipViews = ArrayList<View>(filters.size)
        for ((key, label) in filters) {
            val chip = UiHelpers.makeChip(this, palette, label, logFilterKey == key) {
                if (logFilterKey != key) {
                    UiHelpers.performKeypadTick(holder.chipContainer)
                    logFilterKey = key
                    val cfgNow = lastLoadedCfg ?: AlarmsDatabase.peekConfigSafe(this)
                    bindLogs(cfgNow, lastLoadedLogs)
                    holder.listView.setSelection(0)
                }
            }
            holder.chipContainer.addView(chip)
            holder.filterChips[key] = chip
            filterChipViews.add(chip)
        }
        UiHelpers.expandCompactChipsTouchTargets(holder.chipContainer, filterChipViews)

        holder.chipExportTxt.setOnClickListener { UiHelpers.performKeypadTick(it); launchSafExport("TXT", "alarms_messages.txt", "text/plain") }
        holder.chipExportCsv.setOnClickListener { UiHelpers.performKeypadTick(it); launchSafExport("CSV", "alarms_messages.csv", "text/csv") }
        holder.chipExportFlight.setOnClickListener { UiHelpers.performKeypadTick(it); launchSafExport("FLIGHT", "alarms_flight_log.txt", "text/plain") }
        UiHelpers.expandCompactChipsTouchTargets(
            v.findViewById(R.id.logs_export_bar),
            listOf(holder.chipExportTxt, holder.chipExportCsv, holder.chipExportFlight)
        )

        return v
    }

    private fun bindLogs(cfg: ConfigSnapshot, allLogs: List<AuditLogEntry>) {
        val h = logsHolder ?: return
        val palette = UiHelpers.resolvePalette(this, cfg.themeMode)
        val paletteChanged = h.boundPalette !== palette

        if (paletteChanged) {
            h.boundPalette = palette
            h.tvCount.setTextColor(palette.textSecondary)
            h.chipExportTxt.background = UiHelpers.makePillDrawable(this, palette.sheet, palette.borderStrong)
            h.chipExportTxt.setTextColor(palette.textPrimary)
            h.chipExportCsv.background = UiHelpers.makePillDrawable(this, palette.sheet, palette.borderStrong)
            h.chipExportCsv.setTextColor(palette.textPrimary)
            h.chipExportFlight.background = UiHelpers.makePillDrawable(this, palette.sheet, palette.borderStrong)
            h.chipExportFlight.setTextColor(palette.accentBlueText)
            h.emptyBox.background = UiHelpers.makeCardDrawable(this, palette, 16)
            h.emptyIconBg.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(palette.accentBlueDim)
                cornerRadius = UiHelpers.dp(this@MainActivity, 16).toFloat()
            }
            h.ivEmpty.imageTintList = UiHelpers.cachedColorStateList(palette.accentBlueText)
            h.tvEmptyTitle.setTextColor(palette.textPrimary)
            h.tvEmptySub.setTextColor(palette.textSecondary)
            for ((k, chip) in h.filterChips) {
                UiHelpers.styleChip(this, palette, chip, logFilterKey == k)
            }
            h.boundFilterKey = logFilterKey
        } else if (h.boundFilterKey != logFilterKey) {
            h.filterChips[h.boundFilterKey]?.let { UiHelpers.styleChip(this, palette, it, false) }
            h.filterChips[logFilterKey]?.let { UiHelpers.styleChip(this, palette, it, true) }
            h.boundFilterKey = logFilterKey
        }

        val filtered = if (logFilterKey == "ALL") {
            allLogs
        } else {
            allLogs.filter { e ->
                when (logFilterKey) {
                    "QUEUED" -> e.state == JobState.QUEUED || e.state == JobState.IN_FLIGHT
                    "RETRYING" -> e.state == JobState.RETRY_WAIT
                    "SENT" -> e.state == JobState.SENT && !e.isCommand
                    "FAIL" -> e.state == JobState.PERMANENT_FAIL || e.state == JobState.EXPIRED
                    "CMD" -> e.isCommand
                    else -> true
                }
            }
        }
        val countText = "${filtered.size} / ${allLogs.size} entries"
        if (h.boundCountText != countText) {
            h.boundCountText = countText
            h.tvCount.text = countText
        }

        val emptyState = when {
            filtered.isNotEmpty() -> 0
            logFilterKey == "ALL" -> 1
            else -> 2
        }
        if (h.boundEmptyState != emptyState) {
            h.boundEmptyState = emptyState
            if (emptyState == 0) {
                h.emptyBox.visibility = View.GONE
                h.listView.visibility = View.VISIBLE
            } else {
                h.listView.visibility = View.GONE
                h.emptyBox.visibility = View.VISIBLE
                if (emptyState == 1) {
                    h.tvEmptyTitle.text = "No audit entries yet"
                    h.tvEmptySub.text = "Forwarded SMS telemetry, retries, and remote bot commands will appear here in real time."
                } else {
                    h.tvEmptyTitle.text = "No matching entries"
                    h.tvEmptySub.text = "Try selecting another filter chip above to view all recent forwarding events."
                }
            }
        }

        auditAdapter?.updatePalette(palette)
        auditAdapter?.submitList(filtered)
    }

    // ==================== TAB 4: SETTINGS ====================

    private fun getOrCreateSettingsView(): View {
        settingsView?.let { return it }
        val v = LayoutInflater.from(this).inflate(R.layout.tab_settings, tabHost, false)
        settingsView = v

        val palette = UiHelpers.resolvePalette(this, AlarmsDatabase.peekConfigSafe(this).themeMode)
        val adapter = SettingsAdapter(this, palette) { key ->
            UiHelpers.performKeypadTick(v)
            handleSettingAction(key)
        }
        settingsAdapter = adapter
        val listView = v.findViewById<ListView>(R.id.lv_settings)
        listView.adapter = adapter

        val holder = SettingsHolder(
            searchBox = v.findViewById(R.id.ll_settings_search_box),
            ivSearchIcon = v.findViewById(R.id.iv_settings_search_icon),
            etSearch = v.findViewById(R.id.et_settings_search),
            btnClear = v.findViewById(R.id.btn_settings_search_clear),
            listView = listView,
            emptyBox = v.findViewById(R.id.ll_settings_empty),
            tvEmptyTitle = v.findViewById(R.id.tv_settings_empty_title),
            tvEmptySub = v.findViewById(R.id.tv_settings_empty_sub)
        )
        settingsHolder = holder
        holder.etSearch.typeface = UiHelpers.fontUi(this, 400)
        holder.tvEmptyTitle.typeface = UiHelpers.fontUi(this, 700)
        holder.tvEmptySub.typeface = UiHelpers.fontUi(this, 400)

        holder.btnClear.setOnClickListener {
            UiHelpers.performKeypadTick(it)
            holder.etSearch.setText("")
        }
        holder.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val q = s?.toString() ?: ""
                holder.btnClear.visibility = if (q.isNotEmpty()) View.VISIBLE else View.GONE
                adapter.applyFilter(q)
                val empty = adapter.count == 0
                holder.emptyBox.visibility = if (empty) View.VISIBLE else View.GONE
                holder.listView.visibility = if (empty) View.GONE else View.VISIBLE
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        return v
    }

    private fun bindSettings(cfg: ConfigSnapshot) {
        val adapter = settingsAdapter ?: return
        val h = settingsHolder ?: return
        val palette = UiHelpers.resolvePalette(this, cfg.themeMode)
        if (h.boundPalette !== palette) {
            h.boundPalette = palette
            h.searchBox.background = UiHelpers.makeSurfaceDrawable(this, palette, 14)
            h.ivSearchIcon.imageTintList = UiHelpers.cachedColorStateList(palette.textMuted)
            h.btnClear.imageTintList = UiHelpers.cachedColorStateList(palette.textSecondary)
            h.etSearch.setTextColor(palette.textPrimary)
            h.etSearch.setHintTextColor(palette.textMuted)
            h.tvEmptyTitle.setTextColor(palette.textPrimary)
            h.tvEmptySub.setTextColor(palette.textSecondary)
        }
        // Single notifyDataSetChanged via rebuild() after updating palette silently
        adapter.setPaletteSilently(palette)
        adapter.rebuild(cfg)
        val empty = adapter.count == 0
        h.emptyBox.visibility = if (empty) View.VISIBLE else View.GONE
        h.listView.visibility = if (empty) View.GONE else View.VISIBLE
    }

    private fun handleSettingAction(key: String) {
        val cfg = AlarmsDatabase.peekConfigSafe(this)

        when (key) {
            "device_tag" -> modalController.showTextPrompt("Device Tag", "Device identifier label", cfg.deviceTag) { newTag ->
                if (newTag.isNotEmpty()) updateConfigAndRefresh(mapOf(ConfigKey.DEVICE_TAG to newTag))
            }
            "ch_webhook" -> ChannelModals.openChannelEditor(this, modalController, ChannelType.WEBHOOK) { refreshCurrentTab() }
            "ch_telegram" -> ChannelModals.openChannelEditor(this, modalController, ChannelType.TELEGRAM) { refreshCurrentTab() }
            "ch_sms" -> ChannelModals.openChannelEditor(this, modalController, ChannelType.SMS) { refreshCurrentTab() }
            "ch_smtp" -> ChannelModals.openChannelEditor(this, modalController, ChannelType.SMTP) { refreshCurrentTab() }

            "fallback_chain" -> openFallbackEditor(cfg)
            "quiet_mask" -> openQuietAndMaskEditor(cfg)

            "tg_remote_toggle" -> {
                if (!cfg.tgVerified || !SecretCache.hasSecret(this, SecretCache.KEY_TG_BOT_TOKEN)) {
                    Toast.makeText(this, "Verify Telegram channel first", Toast.LENGTH_SHORT).show()
                    return
                }
                val next = !cfg.tgRemoteEnabled
                ThreadRegistry.dbWriter.execute {
                    val db = AlarmsDatabase.getInstance(this)
                    TelegramPollerController.clearConflictFlag()
                    db.setConfigValue(ConfigKey.TG_REMOTE_ENABLED, next.toString())
                    val updated = db.getConfigSnapshot()
                    TelegramPollerController.applyConfigTransition(this, updated)
                    if (next) {
                        ThreadRegistry.netExecutor.execute {
                            ServiceLocator.telegramChannel(this).registerBotCommands(com.alarms.sync.remote.telegram.CommandRegistry.REGISTERED_10_COMMANDS)
                        }
                    }
                    runOnUiThread { refreshCurrentTab() }
                }
            }

            "tg_poller_mode" -> {
                if (!cfg.tgVerified) return
                modalController.showSingleChoice(
                    "Telegram Polling Strategy",
                    listOf(
                        PollerMode.MODE_1_WATCH.id to "Mode 1: Post-SMS Active Watch (0 Idle Battery)",
                        PollerMode.MODE_2_CONTINUOUS.id to "Mode 2: 24/7 Continuous Poller"
                    ),
                    cfg.tgPollerMode.id
                ) { chosen ->
                    ThreadRegistry.dbWriter.execute {
                        val db = AlarmsDatabase.getInstance(this)
                        db.setConfigValue(ConfigKey.TG_POLLER_MODE, chosen)
                        TelegramPollerController.applyConfigTransition(this, db.getConfigSnapshot())
                        runOnUiThread { refreshCurrentTab() }
                    }
                }
            }

            "tg_mode1_timing" -> openMode1TimingModal(cfg)
            "tg_mode2_timing" -> openMode2TimingModal(cfg)
            "tg_caps" -> openTelegramCapsModal(cfg)
            "tg_cmd_manual" -> ToolModals.openCommandManual(this, modalController)

            "power_mode" -> modalController.showSingleChoice(
                "Background Power Mode",
                listOf(
                    PowerMode.ANCHOR.id to "Persistent Silent Anchor (~10-14 MB RAM, instant wakeup)",
                    PowerMode.ZERO_IDLE.id to "Zero-Idle Event Mode (starts only during SMS/jobs)"
                ),
                cfg.powerMode.id
            ) { chosen ->
                val mode = PowerMode.values().firstOrNull { it.id == chosen } ?: PowerMode.ANCHOR
                ThreadRegistry.dbWriter.execute {
                    AlarmsDatabase.getInstance(this).setConfigValue(ConfigKey.POWER_MODE, mode.id)
                    SurvivalScheduler.applyPowerMode(this, mode)
                    runOnUiThread { refreshCurrentTab() }
                }
            }

            "auto_delete" -> {
                val next = !cfg.autoDeleteEnabled
                if (next && !AutoDeleteManager.isDefaultSmsApp(this)) {
                    modalController.showConfirmation(
                        title = "Enable Auto-Delete",
                        impactSummary = "Alarms is not the Default SMS App (ROLE_SMS). Forwarded SMS bodies will be wiped from Alarms' local database after terminal SENT, while the system SMS inbox retains its copy unless ROLE_SMS is granted.",
                        confirmLabel = "Enable Local Wipe"
                    ) {
                        updateConfigAndRefresh(mapOf(ConfigKey.AUTO_DELETE_ENABLED to "true"))
                    }
                } else {
                    updateConfigAndRefresh(mapOf(ConfigKey.AUTO_DELETE_ENABLED to next.toString()))
                }
            }

            "role_sms" -> {
                if (AutoDeleteManager.isDefaultSmsApp(this)) {
                    Toast.makeText(this, "Alarms already holds ROLE_SMS", Toast.LENGTH_SHORT).show()
                } else {
                    modalController.showConfirmation(
                        title = "Default SMS App (ROLE_SMS)",
                        impactSummary = "Android requires Default SMS App status strictly to delete SMS from the system inbox after forwarding.\n\nAlarms provides only headless inbox capture & deletion — MMS attachments and standard chat threads are handled as stub alerts.",
                        confirmLabel = "Request ROLE_SMS"
                    ) { requestDefaultSmsRole() }
                }
            }

            "ignore_class0" -> updateConfigAndRefresh(mapOf(ConfigKey.IGNORE_CLASS_0 to (!cfg.ignoreClass0).toString()))
            "sim_aliases" -> openSimAliasModal(cfg)
            "deadman" -> modalController.showSingleChoice(
                "Dead Man's Switch Heartbeat",
                listOf("0" to "Off", "12" to "Every 12 hours", "24" to "Every 24 hours"),
                cfg.deadmanHours.toString()
            ) { chosen ->
                val hrs = chosen.toIntOrNull() ?: 0
                ThreadRegistry.dbWriter.execute {
                    AlarmsDatabase.getInstance(this).setConfigValue(ConfigKey.DEADMAN_HOURS, hrs.toString())
                    SurvivalScheduler.scheduleDeadmanHeartbeat(this, hrs)
                    runOnUiThread { refreshCurrentTab() }
                }
            }
            "bfu_relay" -> updateConfigAndRefresh(mapOf(ConfigKey.BFU_RELAY_MODE to (!cfg.bfuRelayMode).toString()))
            "survival_battery" -> {
                if (!OemSurvivalHelper.isBatteryOptimizationIgnored(this)) {
                    try { startActivity(OemSurvivalHelper.buildBatteryOptimizationIntent(this)) } catch (_: Throwable) {}
                } else if (!OemSurvivalHelper.canScheduleExactAlarms(this)) {
                    try { startActivity(OemSurvivalHelper.buildExactAlarmSettingsIntent(this)) } catch (_: Throwable) {}
                } else {
                    Toast.makeText(this, "Battery Unrestricted & Exact Alarms both OK", Toast.LENGTH_SHORT).show()
                }
            }
            "survival_oem" -> OemSurvivalHelper.openOemAutostartSettings(this)

            "net_profile" -> modalController.showSingleChoice(
                "Network Profile",
                listOf(
                    NetworkProfileMode.RECOMMENDED.id to "Recommended (Balanced 4s-300s, 24h TTL)",
                    NetworkProfileMode.ULTRA_SAVER.id to "Ultra-Saver (Longer intervals, fewer radios wakes)",
                    NetworkProfileMode.ALWAYS_PLUGGED.id to "Always-Plugged Relay (Max throughput)",
                    NetworkProfileMode.MANUAL_2G.id to "2G Survival (Forced 12/15/18/25s + 4KB SO_SNDBUF)"
                ),
                cfg.networkProfile.id
            ) { chosen ->
                val prof = NetworkProfileMode.values().firstOrNull { it.id == chosen } ?: NetworkProfileMode.RECOMMENDED
                val updates = when (prof) {
                    NetworkProfileMode.RECOMMENDED -> mapOf(
                        ConfigKey.NETWORK_PROFILE to prof.id,
                        ConfigKey.FORCE_2G_SURVIVAL to "false",
                        ConfigKey.MAX_RETRIES to "6",
                        ConfigKey.GLOBAL_TTL_HOURS to "24",
                        ConfigKey.OTP_TTL_MINUTES to "15"
                    )
                    NetworkProfileMode.ULTRA_SAVER -> mapOf(
                        ConfigKey.NETWORK_PROFILE to prof.id,
                        ConfigKey.FORCE_2G_SURVIVAL to "false",
                        ConfigKey.MAX_RETRIES to "5",
                        ConfigKey.GLOBAL_TTL_HOURS to "48",
                        ConfigKey.OTP_TTL_MINUTES to "10"
                    )
                    NetworkProfileMode.ALWAYS_PLUGGED -> mapOf(
                        ConfigKey.NETWORK_PROFILE to prof.id,
                        ConfigKey.FORCE_2G_SURVIVAL to "false",
                        ConfigKey.MAX_RETRIES to "8",
                        ConfigKey.GLOBAL_TTL_HOURS to "72",
                        ConfigKey.OTP_TTL_MINUTES to "20"
                    )
                    NetworkProfileMode.MANUAL_2G -> mapOf(
                        ConfigKey.NETWORK_PROFILE to prof.id,
                        ConfigKey.FORCE_2G_SURVIVAL to "true",
                        ConfigKey.MAX_RETRIES to "8",
                        ConfigKey.GLOBAL_TTL_HOURS to "24",
                        ConfigKey.OTP_TTL_MINUTES to "15"
                    )
                }
                updateConfigAndRefresh(updates)
            }

            "toggle_advanced_tuning" -> {
                settingsAdapter?.showAdvancedTuning = !(settingsAdapter?.showAdvancedTuning ?: false)
                bindSettings(cfg)
            }
            "tune_retries" -> modalController.showTextPrompt("Max Retries (1-12)", "Attempts before permanent failure", cfg.maxRetries.toString(), isNumeric = true) { s ->
                val v = s.toIntOrNull()?.coerceIn(1, 12) ?: return@showTextPrompt
                updateConfigAndRefresh(mapOf(ConfigKey.MAX_RETRIES to v.toString()))
            }
            "tune_ttl" -> modalController.showTextPrompt("Global TTL Hours (1-168)", "Hours before undelivered job expires", cfg.globalTtlHours.toString(), isNumeric = true) { s ->
                val v = s.toIntOrNull()?.coerceIn(1, 168) ?: return@showTextPrompt
                updateConfigAndRefresh(mapOf(ConfigKey.GLOBAL_TTL_HOURS to v.toString()))
            }
            "tune_dedup" -> modalController.showTextPrompt("Dedup Window Seconds (5-120)", "Rolling SMSC-clamped dedup window", cfg.dedupWindowSec.toString(), isNumeric = true) { s ->
                val v = s.toIntOrNull()?.coerceIn(5, 120) ?: return@showTextPrompt
                updateConfigAndRefresh(mapOf(ConfigKey.DEDUP_WINDOW_SEC to v.toString()))
            }
            "tune_otp_pin" -> updateConfigAndRefresh(mapOf(ConfigKey.OTP_PINNING_ENABLED to (!cfg.otpPinningEnabled).toString()))
            "lifecycle_notices" -> openLifecycleNoticesModal(cfg)

            "change_pin" -> pinController.showChangePin {
                Toast.makeText(this, "Offline PIN updated", Toast.LENGTH_SHORT).show()
                refreshCurrentTab()
            }
            "pin_autolock" -> openPinAutoLockModal(cfg)
            "hide_recents" -> {
                val next = !cfg.hideFromRecents
                applyHideFromRecentsIfNeeded(next)
                updateConfigAndRefresh(mapOf(ConfigKey.HIDE_FROM_RECENTS to next.toString()))
            }
            "theme_mode" -> modalController.showSingleChoice(
                "Appearance Theme",
                AppThemeMode.values().map { it.id to it.label },
                cfg.themeMode.id
            ) { chosen ->
                val nextTheme = AppThemeMode.values().firstOrNull { it.id == chosen } ?: AppThemeMode.OBSIDIAN
                ThreadRegistry.dbWriter.execute {
                    AlarmsDatabase.getInstance(this).setConfigValue(ConfigKey.THEME_MODE, nextTheme.id)
                    runOnUiThread { recreate() }
                }
            }

            "backup_export" -> promptPassphraseForExport()
            "backup_import" -> startSafImport()
            "run_e2e" -> ToolModals.openE2eDiagnosticsModal(this, modalController) { refreshCurrentTab() }
            "sideload_checklist" -> ToolModals.openSideloadPolicyChecklist(this, modalController)

            "pause_toggle" -> {
                if (cfg.pausedUntilWallMs > System.currentTimeMillis()) {
                    ThreadRegistry.dbWriter.execute {
                        AlarmsDatabase.getInstance(this).setConfigValue(ConfigKey.PAUSED_UNTIL_WALL_MS, "0")
                        ServiceLocator.outboxDispatcher(this).kickDispatch()
                        runOnUiThread { refreshCurrentTab() }
                    }
                } else {
                    modalController.showSingleChoice(
                        "Pause Forwarding",
                        listOf("10m" to "Pause for 10 minutes", "1h" to "Pause for 1 hour", "forever" to "Disable Master Engine until resumed"),
                        "10m"
                    ) { choice ->
                        when (choice) {
                            "10m" -> updateConfigAndRefresh(mapOf(ConfigKey.PAUSED_UNTIL_WALL_MS to (System.currentTimeMillis() + 600_000L).toString()))
                            "1h" -> updateConfigAndRefresh(mapOf(ConfigKey.PAUSED_UNTIL_WALL_MS to (System.currentTimeMillis() + 3_600_000L).toString()))
                            "forever" -> updateConfigAndRefresh(mapOf(ConfigKey.ENGINE_ENABLED to "false"))
                        }
                    }
                }
            }

            "safe_raw_reset" -> {
                DeStateStore.clearCrashCounter(this)
                Toast.makeText(this, "Crash quarantine cleared", Toast.LENGTH_SHORT).show()
                refreshCurrentTab()
            }

            "reset_all_messages" -> modalController.showConfirmation(
                title = "Reset All Messages & Logs",
                impactSummary = "Permanently deletes all inbound messages, delivery outbox jobs, deduplication records, and the 100-entry audit log.\n\nYour channels, rules, and Offline PIN remain intact.",
                confirmLabel = "Wipe Messages & Logs"
            ) {
                ThreadRegistry.dbWriter.execute {
                    AlarmsDatabase.getInstance(this).resetAllMessagesAndLogs()
                    runOnUiThread {
                        Toast.makeText(this, "Messages & logs wiped", Toast.LENGTH_SHORT).show()
                        refreshCurrentTab()
                    }
                }
            }

            "full_shutdown" -> modalController.showConfirmation(
                title = "Full Stealth Shutdown",
                impactSummary = "Sends final notice, stops Persistent Silent Anchor & Telegram polling, cancels all alarms & jobs, zeroes SecretCache in RAM, and disables background SMS receivers.\n\nOnly manually opening Alarms resumes forwarding.",
                confirmLabel = "Execute Full Shutdown"
            ) {
                FullShutdownManager.executeFullShutdown(this) {
                    runOnUiThread {
                        Toast.makeText(this, "Alarms shut down safely", Toast.LENGTH_LONG).show()
                        finishAffinity()
                    }
                }
            }
        }
    }

    // ==================== SETTINGS SUB-MODALS ====================

    private fun openFallbackEditor(cfg: ConfigSnapshot) {
        var trigger = cfg.fallbackTrigger
        var fbChan = cfg.fallbackChannel
        lateinit var etN: EditText
        modalController.openSheet("Fallback Delivery Chain", "Save", "Cancel", onPrimary = {
            val n = etN.text.toString().trim().toIntOrNull()?.coerceIn(1, 6) ?: 3
            modalController.close()
            updateConfigAndRefresh(
                mapOf(
                    ConfigKey.FALLBACK_TRIGGER to trigger.id,
                    ConfigKey.FALLBACK_AFTER_RETRIES to n.toString(),
                    ConfigKey.FALLBACK_CHANNEL to (fbChan?.id ?: "")
                )
            )
        }) { container, palette ->
            container.addView(UiHelpers.makeLabel(this, palette, "Fallback Trigger Condition"))
            val triggerOpts = FallbackTrigger.values()
            val triggerBtns = ArrayList<Button>(triggerOpts.size)
            for (t in triggerOpts) {
                val b = UiHelpers.makeActionButton(this, palette, (if (trigger == t) "● " else "") + t.label, trigger == t) {
                    trigger = t
                    for (i in triggerOpts.indices) {
                        val active = triggerOpts[i] == trigger
                        triggerBtns[i].text = (if (active) "● " else "") + triggerOpts[i].label
                        UiHelpers.styleActionButton(this, palette, triggerBtns[i], active)
                    }
                }
                triggerBtns.add(b)
                container.addView(b)
            }
            container.addView(UiHelpers.makeLabel(this, palette, "Retry Threshold N (for 'After N Retries')"))
            etN = UiHelpers.makeInput(this, palette, "3", cfg.fallbackAfterRetries.toString(), isNumeric = true)
            container.addView(etN)

            container.addView(UiHelpers.makeLabel(this, palette, "Secondary Fallback Channel"))
            val fbOpts = listOf<Pair<ChannelType?, String>>(null to "None") + ChannelType.values().map { it to it.label }
            val fbBtns = ArrayList<Button>(fbOpts.size)
            for ((chOpt, label) in fbOpts) {
                val b = UiHelpers.makeActionButton(this, palette, (if (fbChan == chOpt) "● " else "") + label, fbChan == chOpt) {
                    fbChan = chOpt
                    for (i in fbOpts.indices) {
                        val active = fbOpts[i].first == fbChan
                        fbBtns[i].text = (if (active) "● " else "") + fbOpts[i].second
                        UiHelpers.styleActionButton(this, palette, fbBtns[i], active)
                    }
                }
                fbBtns.add(b)
                container.addView(b)
            }
        }
    }

    private fun openQuietAndMaskEditor(cfg: ConfigSnapshot) {
        lateinit var swQuiet: Switch
        lateinit var etStart: EditText
        lateinit var etEnd: EditText
        lateinit var swOtpBypass: Switch
        lateinit var etMask: EditText

        modalController.openSheet("Quiet Hours & Regex Masking", "Save", "Cancel", onPrimary = {
            val sh = etStart.text.toString().toIntOrNull()?.coerceIn(0, 23) ?: 23
            val eh = etEnd.text.toString().toIntOrNull()?.coerceIn(0, 23) ?: 7
            modalController.close()
            updateConfigAndRefresh(
                mapOf(
                    ConfigKey.QUIET_HOURS_ENABLED to swQuiet.isChecked.toString(),
                    ConfigKey.QUIET_START_HOUR to sh.toString(),
                    ConfigKey.QUIET_END_HOUR to eh.toString(),
                    ConfigKey.QUIET_OTP_BYPASS to swOtpBypass.isChecked.toString(),
                    ConfigKey.MASK_REGEX to etMask.text.toString().trim()
                )
            )
        }) { container, palette ->
            val (qRow, qSw) = UiHelpers.makeSwitchRow(this, palette, "Enable Quiet Hours", "Drops non-urgent forwarding inside quiet window", cfg.quietHoursEnabled)
            swQuiet = qSw
            container.addView(qRow)

            container.addView(UiHelpers.makeLabel(this, palette, "Start Hour (0-23)"))
            etStart = UiHelpers.makeInput(this, palette, "23", cfg.quietStartHour.toString())
            container.addView(etStart)

            container.addView(UiHelpers.makeLabel(this, palette, "End Hour (0-23)"))
            etEnd = UiHelpers.makeInput(this, palette, "7", cfg.quietEndHour.toString())
            container.addView(etEnd)

            val (oRow, oSw) = UiHelpers.makeSwitchRow(this, palette, "Always Deliver OTPs During Quiet Hours", "P0 auth codes bypass quiet hours", cfg.quietOtpBypass)
            swOtpBypass = oSw
            container.addView(oRow)

            container.addView(UiHelpers.makeLabel(this, palette, "Global Regex Masking Pattern (replaced with ***, 50ms ReDoS-safe)"))
            etMask = UiHelpers.makeInput(this, palette, "\\b\\d{12,16}\\b", cfg.maskRegex)
            container.addView(etMask)
        }
    }

    private fun openMode1TimingModal(cfg: ConfigSnapshot) {
        lateinit var etInt: EditText
        lateinit var etDur: EditText
        modalController.openSheet("Mode 1: Post-SMS Watch Timing", "Save", "Cancel", onPrimary = {
            val i = etInt.text.toString().toIntOrNull()?.coerceIn(3, 60) ?: 5
            val d = etDur.text.toString().toIntOrNull()?.coerceIn(30, 600) ?: 120
            modalController.close()
            updateConfigAndRefresh(
                mapOf(
                    ConfigKey.TG_MODE1_INTERVAL_SEC to i.toString(),
                    ConfigKey.TG_MODE1_DURATION_SEC to d.toString()
                )
            )
        }) { container, palette ->
            container.addView(UiHelpers.makeLabel(this, palette, "Watch Interval Seconds (3-60s)"))
            etInt = UiHelpers.makeInput(this, palette, "5", cfg.tgMode1IntervalSec.toString())
            container.addView(etInt)

            container.addView(UiHelpers.makeLabel(this, palette, "Watch Duration After SMS (30-600s)"))
            etDur = UiHelpers.makeInput(this, palette, "120", cfg.tgMode1DurationSec.toString())
            container.addView(etDur)
        }
    }

    private fun openMode2TimingModal(cfg: ConfigSnapshot) {
        lateinit var etInt: EditText
        lateinit var swLowBat: Switch
        modalController.openSheet("Mode 2: 24/7 Continuous Poller", "Save", "Cancel", onPrimary = {
            val i = etInt.text.toString().toIntOrNull()?.coerceIn(5, 3600) ?: 60
            val lowBat = swLowBat.isChecked
            modalController.close()
            ThreadRegistry.dbWriter.execute {
                AlarmsDatabase.getInstance(this).updateConfig(
                    mapOf(
                        ConfigKey.TG_MODE2_INTERVAL_SEC to i.toString(),
                        ConfigKey.TG_LOW_BAT_THROTTLE to lowBat.toString()
                    )
                )
                TelegramPollerController.applyConfigTransition(this, AlarmsDatabase.getInstance(this).getConfigSnapshot())
                runOnUiThread { refreshCurrentTab() }
            }
        }) { container, palette ->
            container.addView(UiHelpers.makeLabel(this, palette, "Poll Interval Seconds (5-3600s, >=60s uses battery-friendly window)"))
            etInt = UiHelpers.makeInput(this, palette, "60", cfg.tgMode2IntervalSec.toString())
            container.addView(etInt)

            val (bRow, bSw) = UiHelpers.makeSwitchRow(this, palette, "Low-Battery Coalescing (<20% Unplugged)", "Clamps interval >=60s using non-wakeup alarms", cfg.tgLowBatThrottle)
            swLowBat = bSw
            container.addView(bRow)
        }
    }

    private fun openTelegramCapsModal(cfg: ConfigSnapshot) {
        lateinit var cRead: CheckBox
        lateinit var cCtrl: CheckBox
        lateinit var cSend: CheckBox
        lateinit var cDel: CheckBox
        lateinit var cLoc: CheckBox
        lateinit var cCfg: CheckBox
        lateinit var swAuthPin: Switch
        var delMode = cfg.delDefaultMode

        modalController.openSheet("Telegram Remote Capabilities", "Save", "Cancel", onPrimary = {
            modalController.close()
            updateConfigAndRefresh(
                mapOf(
                    ConfigKey.TG_CAP_READ to cRead.isChecked.toString(),
                    ConfigKey.TG_CAP_CONTROL to cCtrl.isChecked.toString(),
                    ConfigKey.TG_CAP_SEND_SMS to cSend.isChecked.toString(),
                    ConfigKey.TG_CAP_DELETE_SMS to cDel.isChecked.toString(),
                    ConfigKey.TG_CAP_LOCATION to cLoc.isChecked.toString(),
                    ConfigKey.TG_CAP_WRITE_CONFIG to cCfg.isChecked.toString(),
                    ConfigKey.TG_REQUIRE_AUTH_PIN to swAuthPin.isChecked.toString(),
                    ConfigKey.DEL_DEFAULT_MODE to delMode.id
                )
            )
        }) { container, palette ->
            cRead = UiHelpers.makeCheckBox(this, palette, "Read Messages, Logs, Stats & Status", cfg.tgCapRead)
            cCtrl = UiHelpers.makeCheckBox(this, palette, "Engine Control (/pause, /resume, /retry, /sync, /test)", cfg.tgCapControl)
            cSend = UiHelpers.makeCheckBox(this, palette, "Send & Reply SMS (/send, /s1, /s2, /r)", cfg.tgCapSendSms)
            cDel = UiHelpers.makeCheckBox(this, palette, "Delete Messages (/del, /delete all, /reset all)", cfg.tgCapDeleteSms)
            cLoc = UiHelpers.makeCheckBox(this, palette, "Fetch GPS Location (/get location)", cfg.tgCapLocation)
            cCfg = UiHelpers.makeCheckBox(this, palette, "Write Config & Export (/set, /export_config)", cfg.tgCapWriteConfig)
            listOf(cRead, cCtrl, cSend, cDel, cLoc, cCfg).forEach { container.addView(it) }

            val (pRow, pSw) = UiHelpers.makeSwitchRow(this, palette, "Require '/auth <pin>' Session Unlock", "Locks mutating commands behind 10-min PIN session", cfg.tgRequireAuthPin)
            swAuthPin = pSw
            container.addView(pRow)

            container.addView(UiHelpers.makeLabel(this, palette, "/del N Default Ambiguity Rule"))
            val delModes = DeleteDefaultMode.values()
            val delBtns = ArrayList<Button>(delModes.size)
            for (m in delModes) {
                val b = UiHelpers.makeActionButton(this, palette, (if (delMode == m) "● " else "") + m.id.uppercase(), delMode == m) {
                    delMode = m
                    for (i in delModes.indices) {
                        val active = delModes[i] == delMode
                        delBtns[i].text = (if (active) "● " else "") + delModes[i].id.uppercase()
                        UiHelpers.styleActionButton(this, palette, delBtns[i], active)
                    }
                }
                delBtns.add(b)
                container.addView(b)
            }
        }
    }

    private fun openSimAliasModal(cfg: ConfigSnapshot) {
        lateinit var etS1: EditText
        lateinit var etS2: EditText
        modalController.openSheet("SIM Slot Aliases", "Save", "Cancel", onPrimary = {
            val s1 = etS1.text.toString().trim().ifEmpty { "SIM 1" }
            val s2 = etS2.text.toString().trim().ifEmpty { "SIM 2" }
            modalController.close()
            updateConfigAndRefresh(mapOf(ConfigKey.SIM1_ALIAS to s1, ConfigKey.SIM2_ALIAS to s2))
        }) { container, palette ->
            container.addView(UiHelpers.makeLabel(this, palette, "SIM 1 Alias"))
            etS1 = UiHelpers.makeInput(this, palette, "SIM 1", cfg.sim1Alias)
            container.addView(etS1)
            container.addView(UiHelpers.makeLabel(this, palette, "SIM 2 Alias"))
            etS2 = UiHelpers.makeInput(this, palette, "SIM 2", cfg.sim2Alias)
            container.addView(etS2)
        }
    }

    private fun openLifecycleNoticesModal(cfg: ConfigSnapshot) {
        lateinit var swRemote: Switch
        lateinit var swSms: Switch
        modalController.openSheet("Lifecycle & Boot Notices", "Save", "Cancel", onPrimary = {
            modalController.close()
            updateConfigAndRefresh(
                mapOf(
                    ConfigKey.LIFECYCLE_NOTICES_ENABLED to swRemote.isChecked.toString(),
                    ConfigKey.SMS_LIFECYCLE_ENABLED to swSms.isChecked.toString()
                )
            )
        }) { container, palette ->
            val (rRow, rSw) = UiHelpers.makeSwitchRow(this, palette, "Remote Warmup & Config Notices", "Sends masked status notices on Boot, Unpause & Shutdown", cfg.lifecycleNoticesEnabled)
            swRemote = rSw
            container.addView(rRow)
            val (sRow, sSw) = UiHelpers.makeSwitchRow(this, palette, "SMS-to-SMS Boot & Resume Notice", "Sends low-frequency GSM-7 notice on boot/resume (10m cooldown)", cfg.smsLifecycleEnabled)
            swSms = sSw
            container.addView(sRow)
        }
    }

    private fun openPinAutoLockModal(cfg: ConfigSnapshot) {
        var selectedSec = cfg.pinAutoLockSec
        lateinit var swBio: Switch
        modalController.openSheet("PIN Auto-Lock & Biometric", "Save", "Cancel", onPrimary = {
            modalController.close()
            updateConfigAndRefresh(
                mapOf(
                    ConfigKey.PIN_AUTO_LOCK_SEC to selectedSec.toString(),
                    ConfigKey.BIOMETRIC_ENABLED to swBio.isChecked.toString()
                )
            )
        }) { container, palette ->
            val (bRow, bSw) = UiHelpers.makeSwitchRow(this, palette, "Allow Biometric Unlock", "Uses device Fingerprint/Face alongside Offline PIN", cfg.biometricEnabled)
            swBio = bSw
            container.addView(bRow)

            container.addView(UiHelpers.makeLabel(this, palette, "Auto-Lock Inactivity Timeout"))
            val lockOpts = PinAutoLockTimeout.values()
            val lockBtns = ArrayList<Button>(lockOpts.size)
            for (opt in lockOpts) {
                val b = UiHelpers.makeActionButton(this, palette, (if (selectedSec == opt.seconds) "● " else "") + opt.label, selectedSec == opt.seconds) {
                    selectedSec = opt.seconds
                    for (i in lockOpts.indices) {
                        val active = lockOpts[i].seconds == selectedSec
                        lockBtns[i].text = (if (active) "● " else "") + lockOpts[i].label
                        UiHelpers.styleActionButton(this, palette, lockBtns[i], active)
                    }
                }
                lockBtns.add(b)
                container.addView(b)
            }
        }
    }

    // ==================== SAF EXPORTS & ENCRYPTED .ALMBAK BACKUP ====================

    private fun promptPassphraseForExport() {
        modalController.showTextPrompt(
            title = "Export Encrypted Backup (.almbak)",
            hint = "Enter backup encryption passphrase (min 6 chars)",
            initial = "",
            isSecret = true,
            confirmLabel = "Choose File"
        ) { pass ->
            if (pass.length < 6) {
                Toast.makeText(this, "Passphrase must be >= 6 characters", Toast.LENGTH_SHORT).show()
                return@showTextPrompt
            }
            pendingBackupPass?.fill('\u0000')
            pendingBackupPass = pass.toCharArray()
            val safeTag = AlarmsDatabase.peekConfigSafe(this).deviceTag.replace(Regex("[^A-Za-z0-9._-]"), "_")
            launchSafExport("ALMBAK", "alarms_${safeTag}.almbak", "application/octet-stream")
        }
    }

    private fun startSafImport() {
        PinManager.suppressNextLockOnce = true
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            startActivityForResult(intent, REQ_SAF_IMPORT)
        } catch (_: Throwable) {
            PinManager.suppressNextLockOnce = false
            Toast.makeText(this, "No file picker available", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchSafExport(kind: String, fileName: String, mimeType: String) {
        pendingExportKind = kind
        PinManager.suppressNextLockOnce = true
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mimeType
            putExtra(Intent.EXTRA_TITLE, fileName)
        }
        try {
            startActivityForResult(intent, REQ_SAF_EXPORT)
        } catch (_: Throwable) {
            PinManager.suppressNextLockOnce = false
            pendingBackupPass?.fill('\u0000')
            pendingBackupPass = null
            Toast.makeText(this, "No file saver available", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestDefaultSmsRole() {
        PinManager.suppressNextLockOnce = true
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val rm = getSystemService(RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_SMS)) {
                    startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_SMS), REQ_ROLE_SMS)
                } else {
                    PinManager.suppressNextLockOnce = false
                }
            } else {
                val i = Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT).apply {
                    putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName)
                }
                startActivityForResult(i, REQ_ROLE_SMS)
            }
        } catch (_: Throwable) {
            PinManager.suppressNextLockOnce = false
            Toast.makeText(this, "Unable to open Default SMS picker", Toast.LENGTH_SHORT).show()
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_ROLE_SMS -> refreshCurrentTab()
            REQ_SAF_EXPORT -> {
                val uri = data?.data
                if (resultCode == RESULT_OK && uri != null) {
                    writeSafExport(uri)
                } else {
                    pendingBackupPass?.fill('\u0000')
                    pendingBackupPass = null
                }
            }
            REQ_SAF_IMPORT -> {
                val uri = data?.data
                if (resultCode == RESULT_OK && uri != null) {
                    promptPassphraseForImport(uri)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            refreshCurrentTab()
        }
    }

    private fun writeSafExport(uri: Uri) {
        val kind = pendingExportKind
        val passCopy = pendingBackupPass
        pendingBackupPass = null
        ThreadRegistry.dbWriter.execute {
            try {
                val db = AlarmsDatabase.getInstance(this)
                val bytes: ByteArray = when (kind) {
                    "ALMBAK" -> BackupManager.exportEncrypted(this, passCopy ?: CharArray(0))
                    "CSV" -> buildMessagesCsv(db).toByteArray(StandardCharsets.UTF_8)
                    "FLIGHT" -> buildFlightLogTxt(db).toByteArray(StandardCharsets.UTF_8)
                    else -> buildMessagesTxt(db).toByteArray(StandardCharsets.UTF_8)
                }
                val out = contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("Could not open destination file")
                out.use { it.write(bytes) }
                runOnUiThread { Toast.makeText(this, "Exported $kind successfully", Toast.LENGTH_SHORT).show() }
            } catch (t: Throwable) {
                runOnUiThread { Toast.makeText(this, "Export failed: ${t.message}", Toast.LENGTH_LONG).show() }
            } finally {
                passCopy?.fill('\u0000')
            }
        }
    }

    private fun promptPassphraseForImport(uri: Uri) {
        lateinit var etPass: EditText
        lateinit var cbClone: CheckBox
        modalController.openSheet("Import Encrypted .almbak", "Restore", "Cancel", onPrimary = {
            val pass = etPass.text.toString().toCharArray()
            val clone = cbClone.isChecked
            modalController.close()
            ThreadRegistry.dbWriter.execute {
                try {
                    val stream = contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("Could not read file")
                    val blob = stream.use { input ->
                        val maxBytes = 5 * 1024 * 1024
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n == -1) break
                            total += n
                            if (total > maxBytes) throw IllegalStateException("Backup file exceeds 5 MB limit")
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    }
                    val res = BackupManager.importEncrypted(this, blob, pass, cloningToNewDevice = clone)
                    runOnUiThread {
                        Toast.makeText(this, "Restored ${res.importedKeys} settings (${res.deviceTag})", Toast.LENGTH_LONG).show()
                        refreshCurrentTab()
                    }
                } catch (t: Throwable) {
                    runOnUiThread { Toast.makeText(this, "Import failed: ${t.message}", Toast.LENGTH_LONG).show() }
                } finally {
                    pass.fill('\u0000')
                }
            }
        }) { container, palette ->
            container.addView(UiHelpers.makeLabel(this, palette, "Backup Passphrase"))
            etPass = UiHelpers.makeInput(this, palette, "Enter .almbak passphrase", "", isSecret = true)
            container.addView(etPass)
            cbClone = UiHelpers.makeCheckBox(
                this,
                palette,
                "Cloning to a new device? (Randomizes Device Tag & disables Telegram Remote Control to prevent HTTP 409 conflict)",
                true
            )
            container.addView(cbClone)
        }
    }

    private fun buildMessagesTxt(db: AlarmsDatabase): String {
        val sb = StringBuilder(4096)
        var beforeId = 0L
        while (true) {
            val batch = db.getMessagesKeysetBatch(beforeId, 100)
            if (batch.isEmpty()) break
            for (m in batch) {
                sb.append('#').append(m.refId)
                    .append(" [").append(EXPORT_TIME_FMT.format(Instant.ofEpochMilli(m.receivedTimestampMs))).append("] ")
                    .append("SIM").append(m.simSlot).append(' ')
                    .append(m.sender).append(": ")
                    .append(m.body.replace('\n', ' ')).append('\n')
            }
            beforeId = batch.last().id
            if (batch.size < 100) break
        }
        return sb.toString()
    }

    private fun buildMessagesCsv(db: AlarmsDatabase): String {
        val sb = StringBuilder(4096).append("ref_id,time,sim,sender,otp,body\n")
        var beforeId = 0L
        while (true) {
            val batch = db.getMessagesKeysetBatch(beforeId, 100)
            if (batch.isEmpty()) break
            for (m in batch) {
                sb.append(m.refId).append(',')
                    .append(CmdHolders.escapeCsvCell(EXPORT_TIME_FMT.format(Instant.ofEpochMilli(m.receivedTimestampMs)))).append(',')
                    .append(m.simSlot).append(',')
                    .append(CmdHolders.escapeCsvCell(m.sender)).append(',')
                    .append(CmdHolders.escapeCsvCell(m.otpCode ?: "")).append(',')
                    .append(CmdHolders.escapeCsvCell(m.body)).append('\n')
            }
            beforeId = batch.last().id
            if (batch.size < 100) break
        }
        return sb.toString()
    }

    private fun buildFlightLogTxt(db: AlarmsDatabase): String {
        val events = db.getFlightLogEvents(150)
        val sb = StringBuilder(2048).append("ALARMS REDACTED FLIGHT RECORDER (MAX 150 EVENTS)\n")
        for (ev in events) {
            sb.append(EXPORT_TIME_FMT.format(Instant.ofEpochMilli(ev.wallMs)))
                .append(" [").append(ev.component).append("] ")
                .append(ev.transition)
                .append(" code=").append(ev.code)
                .append(' ').append(ev.detail).append('\n')
        }
        return sb.toString()
    }

    // ==================== HELPERS ====================

    private fun updateConfigAndRefresh(updates: Map<ConfigKey, String>) {
        ThreadRegistry.dbWriter.execute {
            AlarmsDatabase.getInstance(this).updateConfig(updates)
            LifecycleNotifier.notifyConfigChanged(this, updates.keys.joinToString(",") { it.key })
            runOnUiThread { refreshCurrentTab() }
        }
    }

    private fun showUndo(message: String, onUndo: () -> Unit) {
        mainHandler.removeCallbacks(hideUndoRunnable)
        pendingUndoRollback = onUndo
        tvUndoMsg.text = message
        undoBar.visibility = View.VISIBLE
        btnUndoAction.setOnClickListener {
            mainHandler.removeCallbacks(hideUndoRunnable)
            val action = pendingUndoRollback
            pendingUndoRollback = null
            undoBar.visibility = View.GONE
            action?.invoke()
        }
        mainHandler.postDelayed(hideUndoRunnable, 4_000L)
    }

    private val hideUndoRunnable = Runnable {
        pendingUndoRollback = null
        undoBar.visibility = View.GONE
    }

    private fun applyHideFromRecentsIfNeeded(hide: Boolean) {
        try {
            val am = getSystemService(ACTIVITY_SERVICE) as? ActivityManager ?: return
            for (task in am.appTasks) {
                task.setExcludeFromRecents(hide)
            }
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val REQ_PERMISSIONS = 2001
        private const val REQ_ROLE_SMS = 2002
        private const val REQ_SAF_EXPORT = 2003
        private const val REQ_SAF_IMPORT = 2004

        private val EXPORT_TIME_FMT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())
    }
}
