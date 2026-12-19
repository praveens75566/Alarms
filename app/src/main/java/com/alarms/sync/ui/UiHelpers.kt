package com.alarms.sync.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.text.BidiFormatter
import android.text.InputType
import android.text.PrecomputedText
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.TouchDelegate
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.alarms.sync.R
import com.alarms.sync.core.model.AppThemeMode
import com.alarms.sync.core.model.ChannelType
import com.alarms.sync.core.model.ThreadRegistry
import com.alarms.sync.engine.routing.SmsParseHolders
import java.util.concurrent.ConcurrentHashMap

enum class StatusTone { INFO, OK, WARN, ERROR }

data class ThemePalette(
    val canvas: Int,
    val surface: Int,
    val card: Int,
    val sheet: Int,
    val border: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val textMuted: Int,
    val accentBlue: Int,
    val accentEmerald: Int,
    val accentAmber: Int,
    val accentCrimson: Int,
    val isLight: Boolean,
    val borderStrong: Int = border,
    val specular: Int = 0x22FFFFFF,
    val accentViolet: Int = 0xFF8B5CF6.toInt(),
    val accentCyan: Int = 0xFF06B6D4.toInt(),
    val accentBlueDim: Int = 0x223B82F6,
    val accentEmeraldDim: Int = 0x2210B981,
    val accentAmberDim: Int = 0x22F59E0B,
    val accentCrimsonDim: Int = 0x22EF4444,
    val accentVioletDim: Int = 0x228B5CF6,
    val accentCyanDim: Int = 0x2206B6D4,
    val accentBlueBorder: Int = 0x663B82F6,
    val accentEmeraldBorder: Int = 0x6610B981,
    val accentAmberBorder: Int = 0x66F59E0B,
    val accentCrimsonBorder: Int = 0x66EF4444,
    val accentBlueText: Int = accentBlue,
    val accentEmeraldText: Int = accentEmerald,
    val accentAmberText: Int = accentAmber,
    val accentCrimsonText: Int = accentCrimson,
    val ripple: Int = 0x283B82F6
)

class CompositeTouchDelegate(hostView: View) : TouchDelegate(Rect(), hostView) {
    private val delegates = ArrayList<TouchDelegate>()

    fun add(delegate: TouchDelegate) {
        delegates.add(delegate)
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        var handled = false
        for (d in delegates) {
            event.setLocation(x, y)
            if (d.onTouchEvent(event)) {
                handled = true
            }
        }
        return handled
    }
}

object UiHelpers {

    private val precomputedCache = ConcurrentHashMap<String, PrecomputedText>()
    private val bidiFormatter = BidiFormatter.getInstance()
    private val fontCache = ConcurrentHashMap<String, Typeface>()
    private val paletteCache = ConcurrentHashMap<AppThemeMode, ThemePalette>()
    private val colorStateListCache = ConcurrentHashMap<Int, ColorStateList>()

    fun cachedColorStateList(color: Int): ColorStateList {
        colorStateListCache[color]?.let { return it }
        val csl = ColorStateList.valueOf(color)
        if (colorStateListCache.size >= 64) colorStateListCache.clear()
        colorStateListCache[color] = csl
        return csl
    }

    fun onMemoryTrim() {
        precomputedCache.clear()
        colorStateListCache.clear()
    }

    private fun hasRtlOrBidiControl(s: String): Boolean {
        for (i in 0 until s.length) {
            val c = s[i].code
            if (c >= 0x0590) return true
        }
        return false
    }

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    // ==================== TYPOGRAPHY (Bundled Inter + JetBrains Mono) ====================

    fun fontUi(context: Context, weight: Int = 400): Typeface {
        val key = "inter_$weight"
        fontCache[key]?.let { return it }
        val tf = try {
            val base = context.resources.getFont(R.font.inter)
            Typeface.create(base, weight, false)
        } catch (_: Throwable) {
            if (weight >= 600) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        fontCache[key] = tf
        return tf
    }

    fun fontMono(context: Context, weight: Int = 400): Typeface {
        val key = "jbm_$weight"
        fontCache[key]?.let { return it }
        val tf = try {
            val base = context.resources.getFont(R.font.jetbrains_mono)
            Typeface.create(base, weight, false)
        } catch (_: Throwable) {
            if (weight >= 600) Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) else Typeface.MONOSPACE
        }
        fontCache[key] = tf
        return tf
    }

    // ==================== THEME PALETTE ====================

    fun resolvePalette(context: Context, mode: AppThemeMode): ThemePalette {
        paletteCache[mode]?.let { return it }
        val isLight = mode == AppThemeMode.LIGHT
        val border = context.getColor(
            when (mode) {
                AppThemeMode.OBSIDIAN -> R.color.obsidian_border
                AppThemeMode.AMOLED -> R.color.amoled_border
                AppThemeMode.LIGHT -> R.color.light_border
            }
        )
        val borderStrong = context.getColor(
            when (mode) {
                AppThemeMode.OBSIDIAN -> R.color.obsidian_border_strong
                AppThemeMode.AMOLED -> R.color.amoled_border_strong
                AppThemeMode.LIGHT -> R.color.light_border_strong
            }
        )
        val blue = context.getColor(R.color.accent_blue)
        val emerald = context.getColor(R.color.accent_emerald)
        val amber = context.getColor(R.color.accent_amber)
        val crimson = context.getColor(R.color.accent_crimson)
        return ThemePalette(
            canvas = context.getColor(
                when (mode) {
                    AppThemeMode.OBSIDIAN -> R.color.obsidian_canvas
                    AppThemeMode.AMOLED -> R.color.amoled_canvas
                    AppThemeMode.LIGHT -> R.color.light_canvas
                }
            ),
            surface = context.getColor(
                when (mode) {
                    AppThemeMode.OBSIDIAN -> R.color.obsidian_surface
                    AppThemeMode.AMOLED -> R.color.amoled_surface
                    AppThemeMode.LIGHT -> R.color.light_surface
                }
            ),
            card = context.getColor(
                when (mode) {
                    AppThemeMode.OBSIDIAN -> R.color.obsidian_card
                    AppThemeMode.AMOLED -> R.color.amoled_card
                    AppThemeMode.LIGHT -> R.color.light_card
                }
            ),
            sheet = context.getColor(
                when (mode) {
                    AppThemeMode.OBSIDIAN -> R.color.obsidian_sheet
                    AppThemeMode.AMOLED -> R.color.amoled_sheet
                    AppThemeMode.LIGHT -> R.color.light_sheet
                }
            ),
            border = border,
            borderStrong = borderStrong,
            specular = context.getColor(R.color.obsidian_specular),
            textPrimary = context.getColor(if (isLight) R.color.text_primary_light else R.color.text_primary_dark),
            textSecondary = context.getColor(if (isLight) R.color.text_secondary_light else R.color.text_secondary_dark),
            textMuted = context.getColor(if (isLight) R.color.text_muted_light else R.color.text_muted),
            accentBlue = blue,
            accentEmerald = emerald,
            accentAmber = amber,
            accentCrimson = crimson,
            accentViolet = context.getColor(R.color.accent_violet),
            accentCyan = context.getColor(R.color.accent_cyan),
            accentBlueDim = context.getColor(R.color.accent_blue_dim),
            accentEmeraldDim = context.getColor(R.color.accent_emerald_dim),
            accentAmberDim = context.getColor(R.color.accent_amber_dim),
            accentCrimsonDim = context.getColor(R.color.accent_crimson_dim),
            accentVioletDim = context.getColor(R.color.accent_violet_dim),
            accentCyanDim = context.getColor(R.color.accent_cyan_dim),
            accentBlueBorder = context.getColor(R.color.accent_blue_border),
            accentEmeraldBorder = context.getColor(R.color.accent_emerald_border),
            accentAmberBorder = context.getColor(R.color.accent_amber_border),
            accentCrimsonBorder = context.getColor(R.color.accent_crimson_border),
            accentBlueText = if (isLight) context.getColor(R.color.accent_blue_text_light) else blue,
            accentEmeraldText = if (isLight) context.getColor(R.color.accent_emerald_text_light) else emerald,
            accentAmberText = if (isLight) context.getColor(R.color.accent_amber_text_light) else amber,
            accentCrimsonText = if (isLight) context.getColor(R.color.accent_crimson_text_light) else crimson,
            isLight = isLight,
            ripple = if (isLight) 0x1A0F172A else 0x283B82F6
        ).also { paletteCache[mode] = it }
    }

    fun applySystemBarAppearance(activity: Activity, palette: ThemePalette) {
        try {
            @Suppress("DEPRECATION")
            activity.window.statusBarColor = palette.canvas
            @Suppress("DEPRECATION")
            activity.window.navigationBarColor = palette.surface
            val decor = activity.window.peekDecorView() ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val flag = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                decor.windowInsetsController?.setSystemBarsAppearance(if (palette.isLight) flag else 0, flag)
            } else {
                @Suppress("DEPRECATION")
                val vis = decor.systemUiVisibility
                @Suppress("DEPRECATION")
                decor.systemUiVisibility = if (palette.isLight) {
                    vis or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                } else {
                    vis and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
                }
            }
        } catch (_: Throwable) {
        }
    }

    // ==================== SURFACES & DRAWABLES ====================

    fun makeCardDrawable(context: Context, palette: ThemePalette, radiusDp: Int = 16): Drawable {
        val outerRadius = dp(context, radiusDp).toFloat()
        val innerRadius = dp(context, (radiusDp - 1).coerceAtLeast(1)).toFloat()
        val strokePx = dp(context, 1)
        if (palette.isLight) {
            return GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(palette.card)
                cornerRadius = outerRadius
                setStroke(strokePx, palette.border)
            }
        }
        val borderLayer = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(palette.border)
            cornerRadius = outerRadius
        }
        val specularLayer = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(palette.specular)
            cornerRadius = innerRadius
        }
        val fillLayer = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(palette.card)
            cornerRadius = innerRadius
        }
        return LayerDrawable(arrayOf(borderLayer, specularLayer, fillLayer)).apply {
            setLayerInset(1, strokePx, strokePx, strokePx, strokePx)
            setLayerInset(2, strokePx, strokePx * 2, strokePx, strokePx)
        }
    }

    fun makeRippleCardDrawable(context: Context, palette: ThemePalette, radiusDp: Int = 16): Drawable {
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.WHITE)
            cornerRadius = dp(context, radiusDp).toFloat()
        }
        return RippleDrawable(
            cachedColorStateList(palette.ripple),
            makeCardDrawable(context, palette, radiusDp),
            mask
        )
    }

    fun makeRippleTileDrawable(context: Context, palette: ThemePalette, radiusDp: Int = 12): Drawable {
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.WHITE)
            cornerRadius = dp(context, radiusDp).toFloat()
        }
        return RippleDrawable(
            cachedColorStateList(palette.ripple),
            makeMetricTileDrawable(context, palette, radiusDp),
            mask
        )
    }

    fun makeSurfaceDrawable(context: Context, palette: ThemePalette, radiusDp: Int = 12): Drawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(palette.surface)
            cornerRadius = dp(context, radiusDp).toFloat()
            setStroke(dp(context, 1), palette.border)
        }
    }

    fun makeMetricTileDrawable(context: Context, palette: ThemePalette, radiusDp: Int = 12): Drawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(if (palette.isLight) palette.sheet else palette.surface)
            cornerRadius = dp(context, radiusDp).toFloat()
            setStroke(dp(context, 1), palette.border)
        }
    }

    fun makeSheetDrawable(context: Context, palette: ThemePalette, radiusDp: Int = 16): Drawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(palette.sheet)
            cornerRadius = dp(context, radiusDp).toFloat()
            setStroke(dp(context, 1), palette.borderStrong)
        }
    }

    fun makeNavBarDrawable(context: Context, palette: ThemePalette): Drawable {
        val borderLayer = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(palette.border)
        }
        val fillLayer = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(palette.surface)
        }
        return LayerDrawable(arrayOf(borderLayer, fillLayer)).apply {
            setLayerInset(1, 0, dp(context, 1), 0, 0)
        }
    }

    fun makeNavPillDrawable(context: Context, palette: ThemePalette): Drawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(palette.accentBlueDim)
            cornerRadius = dp(context, 999).toFloat()
        }
    }

    fun makePillDrawable(
        context: Context,
        fillColor: Int,
        borderColor: Int,
        radiusDp: Int = 999
    ): Drawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fillColor)
            setStroke(dp(context, 1), borderColor)
            cornerRadius = dp(context, radiusDp).toFloat()
        }
    }

    fun makeCircleDrawable(fillColor: Int, borderColor: Int = 0, strokePx: Int = 0): Drawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
            if (strokePx > 0) setStroke(strokePx, borderColor)
        }
    }

    fun makePrimaryButtonDrawable(context: Context, radiusDp: Int = 12): Drawable {
        val content = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(context.getColor(R.color.accent_blue), context.getColor(R.color.accent_blue_deep))
        ).apply {
            cornerRadius = dp(context, radiusDp).toFloat()
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.WHITE)
            cornerRadius = dp(context, radiusDp).toFloat()
        }
        return RippleDrawable(cachedColorStateList(0x38FFFFFF), content, mask)
    }

    fun makeSecondaryButtonDrawable(context: Context, palette: ThemePalette, radiusDp: Int = 12): Drawable {
        val content = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(palette.sheet)
            cornerRadius = dp(context, radiusDp).toFloat()
            setStroke(dp(context, 1), palette.borderStrong)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.WHITE)
            cornerRadius = dp(context, radiusDp).toFloat()
        }
        return RippleDrawable(cachedColorStateList(palette.ripple), content, mask)
    }

    fun makeDangerButtonDrawable(context: Context, palette: ThemePalette, radiusDp: Int = 12): Drawable {
        val content = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(palette.accentCrimsonDim)
            cornerRadius = dp(context, radiusDp).toFloat()
            setStroke(dp(context, 1), palette.accentCrimsonBorder)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.WHITE)
            cornerRadius = dp(context, radiusDp).toFloat()
        }
        return RippleDrawable(cachedColorStateList(0x30EF4444), content, mask)
    }

    fun makeInputDrawable(context: Context, palette: ThemePalette, radiusDp: Int = 12): Drawable {
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(palette.surface)
            cornerRadius = dp(context, radiusDp).toFloat()
            setStroke(dp(context, 1), palette.borderStrong)
        }
        val focused = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(palette.card)
            cornerRadius = dp(context, radiusDp).toFloat()
            setStroke(dp(context, 2), palette.accentBlue)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), normal)
        }
    }

    fun makeKeypadKeyDrawable(context: Context, palette: ThemePalette): Drawable {
        val content = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(palette.card)
            setStroke(dp(context, 1), palette.borderStrong)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }
        return RippleDrawable(cachedColorStateList(0x403B82F6), content, mask)
    }

    fun makeDivider(context: Context, palette: ThemePalette, verticalMarginDp: Int = 0): View {
        return View(context).apply {
            setBackgroundColor(palette.border)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(context, 1)
            ).apply {
                val m = dp(context, verticalMarginDp)
                setMargins(0, m, 0, m)
            }
        }
    }

    // ==================== CHANNEL & ICON HELPERS ====================

    fun channelIconRes(ch: ChannelType): Int = when (ch) {
        ChannelType.WEBHOOK -> R.drawable.ic_webhook
        ChannelType.TELEGRAM -> R.drawable.ic_telegram
        ChannelType.SMS -> R.drawable.ic_sms_bridge
        ChannelType.SMTP -> R.drawable.ic_smtp_mail
    }

    fun channelColorPair(palette: ThemePalette, ch: ChannelType): Pair<Int, Int> = when (ch) {
        ChannelType.WEBHOOK -> palette.accentBlue to palette.accentBlueDim
        ChannelType.TELEGRAM -> palette.accentCyan to palette.accentCyanDim
        ChannelType.SMS -> palette.accentEmerald to palette.accentEmeraldDim
        ChannelType.SMTP -> palette.accentViolet to palette.accentVioletDim
    }

    fun makeIconTile(
        context: Context,
        iconRes: Int,
        iconTint: Int,
        bgColor: Int,
        sizeDp: Int = 40,
        iconSizeDp: Int = 20,
        radiusDp: Int = 11,
        borderColor: Int = 0
    ): FrameLayout {
        val sizePx = dp(context, sizeDp)
        val iconPx = dp(context, iconSizeDp)
        return FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(bgColor)
                cornerRadius = dp(context, radiusDp).toFloat()
                if (borderColor != 0) setStroke(dp(context, 1), borderColor)
            }
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            addView(ImageView(context).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(iconTint)
                layoutParams = FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            })
        }
    }

    fun makePillBadge(
        context: Context,
        label: String,
        textColor: Int,
        fillColor: Int,
        borderColor: Int,
        mono: Boolean = true
    ): TextView {
        return TextView(context).apply {
            text = label
            textSize = 10f
            letterSpacing = 0.04f
            typeface = if (mono) fontMono(context, 700) else fontUi(context, 700)
            setTextColor(textColor)
            background = makePillDrawable(context, fillColor, borderColor)
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(dp(context, 8), dp(context, 3), dp(context, 8), dp(context, 3))
        }
    }

    // ==================== MOTION / MICRO-INTERACTIONS ====================

    fun animateFadeSlideIn(view: View, distanceDp: Int = 10, durationMs: Long = 190L) {
        view.animate().cancel()
        view.alpha = 0f
        view.translationY = dp(view.context, distanceDp).toFloat()
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(durationMs)
            .setInterpolator(DecelerateInterpolator(1.6f))
            .start()
    }

    fun animateTapPop(view: View) {
        view.animate().cancel()
        view.scaleX = 0.92f
        view.scaleY = 0.92f
        view.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180L)
            .setInterpolator(OvershootInterpolator(2.0f))
            .start()
    }

    fun animateShake(view: View) {
        val d = dp(view.context, 9).toFloat()
        view.animate().cancel()
        view.animate().translationX(-d).setDuration(45).withEndAction {
            view.animate().translationX(d).setDuration(55).withEndAction {
                view.animate().translationX(-d * 0.6f).setDuration(50).withEndAction {
                    view.animate().translationX(d * 0.35f).setDuration(45).withEndAction {
                        view.animate().translationX(0f).setDuration(45).start()
                    }.start()
                }.start()
            }.start()
        }.start()
    }

    // ==================== EDGE-TO-EDGE & ACCESSIBILITY ====================

    fun installAdaptiveInsets(
        activity: Activity,
        rootFrame: View,
        modalBottomBarProvider: () -> View?
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                activity.window.setDecorFitsSystemWindows(false)
                activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
            } catch (_: Throwable) {
            }

            var lastL = -1; var lastT = -1; var lastR = -1; var lastB = -1
            var lastShift = Float.NaN
            rootFrame.setOnApplyWindowInsetsListener { v, insets ->
                val sys = insets.getInsets(WindowInsets.Type.systemBars())
                val ime = insets.getInsets(WindowInsets.Type.ime())
                if (sys.left != lastL || sys.top != lastT || sys.right != lastR || sys.bottom != lastB) {
                    lastL = sys.left; lastT = sys.top; lastR = sys.right; lastB = sys.bottom
                    v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
                }
                val bar = modalBottomBarProvider()
                if (bar != null && bar.isShown) {
                    val shift = -(ime.bottom - sys.bottom).coerceAtLeast(0).toFloat()
                    if (shift != lastShift) {
                        lastShift = shift
                        bar.translationY = shift
                    }
                }
                insets
            }

            rootFrame.setWindowInsetsAnimationCallback(
                object : WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                    override fun onProgress(
                        insets: WindowInsets,
                        runningAnimations: MutableList<WindowInsetsAnimation>
                    ): WindowInsets {
                        val ime = insets.getInsets(WindowInsets.Type.ime())
                        val sys = insets.getInsets(WindowInsets.Type.systemBars())
                        val bar = modalBottomBarProvider()
                        if (bar != null && bar.isShown) {
                            val shift = -(ime.bottom - sys.bottom).coerceAtLeast(0).toFloat()
                            if (shift != lastShift) {
                                lastShift = shift
                                bar.translationY = shift
                            }
                        }
                        return insets
                    }

                    override fun onEnd(animation: WindowInsetsAnimation) {
                        val bar = modalBottomBarProvider()
                        if (bar != null && !bar.isShown && lastShift != 0f) {
                            lastShift = 0f
                            bar.translationY = 0f
                        }
                    }
                }
            )
        } else {
            @Suppress("DEPRECATION")
            activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            var lastL = -1; var lastT = -1; var lastR = -1; var lastB = -1
            rootFrame.setOnApplyWindowInsetsListener { v, insets ->
                @Suppress("DEPRECATION")
                val l = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                val t = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                val r = insets.systemWindowInsetRight
                @Suppress("DEPRECATION")
                val b = insets.systemWindowInsetBottom
                if (l != lastL || t != lastT || r != lastR || b != lastB) {
                    lastL = l; lastT = t; lastR = r; lastB = b
                    v.setPadding(l, t, r, b)
                }
                insets
            }
        }
    }

    fun expandCompactChipsTouchTargets(parent: ViewGroup, chips: List<View>) {
        if (chips.isEmpty()) return
        parent.post {
            val minSize = dp(parent.context, 48)
            val rects = ArrayList<Rect>(chips.size)
            for (chip in chips) {
                val rect = Rect()
                chip.getHitRect(rect)
                if (rect.width() < minSize) {
                    val dx = (minSize - rect.width()) / 2
                    rect.left -= dx
                    rect.right += dx
                }
                if (rect.height() < minSize) {
                    val dy = (minSize - rect.height()) / 2
                    rect.top -= dy
                    rect.bottom += dy
                }
                rects.add(rect)
            }
            // Prevent adjacent horizontal touch delegates from overlapping and stealing taps
            for (i in 0 until rects.size - 1) {
                val a = rects[i]
                val b = rects[i + 1]
                if (a.right > b.left) {
                    val mid = (a.right + b.left) / 2
                    a.right = mid
                    b.left = mid
                }
            }
            val composite = CompositeTouchDelegate(parent)
            for (i in chips.indices) {
                composite.add(TouchDelegate(rects[i], chips[i]))
            }
            parent.touchDelegate = composite
        }
    }

    fun applyHorizontalGestureExclusion(scrollView: HorizontalScrollView) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var lastW = -1
            var lastH = -1
            scrollView.addOnLayoutChangeListener { v, left, top, right, bottom, _, _, _, _ ->
                val w = right - left
                val h = bottom - top
                if (w != lastW || h != lastH) {
                    lastW = w
                    lastH = h
                    v.systemGestureExclusionRects = listOf(Rect(0, 0, w, h))
                }
            }
        }
    }

    fun performKeypadTick(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    fun performPinOutcomeHaptic(view: View, success: Boolean) {
        val flag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (success) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.REJECT
        } else {
            if (success) HapticFeedbackConstants.VIRTUAL_KEY else HapticFeedbackConstants.LONG_PRESS
        }
        view.performHapticFeedback(flag)
    }

    fun bidiSafeSingleLine(raw: String): String {
        val stripped = SmsParseHolders.stripBidiOverrides(raw)
        return if (hasRtlOrBidiControl(stripped)) bidiFormatter.unicodeWrap(stripped) else stripped
    }

    fun bindPrecomputedAsync(tv: TextView, cacheKey: String, rawText: String) {
        val safe = if (hasRtlOrBidiControl(rawText)) bidiFormatter.unicodeWrap(rawText) else rawText
        val cached = precomputedCache[cacheKey]
        if (cached != null && cached.toString() == safe) {
            tv.text = cached
            return
        }
        tv.text = safe
        if (safe.length <= 120) return
        val params = tv.textMetricsParams
        ThreadRegistry.dbWriter.execute {
            try {
                val pre = PrecomputedText.create(safe, params)
                if (precomputedCache.size > 150) precomputedCache.clear()
                precomputedCache[cacheKey] = pre
                tv.post {
                    if (tv.tag == cacheKey) {
                        tv.text = pre
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun clearTextPrecomputeCache() {
        precomputedCache.clear()
    }

    fun copyToClipboard(context: Context, label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context, "$label copied", Toast.LENGTH_SHORT).show()
    }

    fun pasteFromClipboard(context: Context): String? {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0).coerceToText(context)?.toString()
    }

    // ==================== FORM & COMPONENT BUILDERS ====================

    fun makeSectionHeader(context: Context, palette: ThemePalette, text: String): TextView {
        return TextView(context).apply {
            this.text = text.uppercase()
            setTextColor(palette.accentBlueText)
            textSize = 11f
            letterSpacing = 0.08f
            typeface = fontUi(context, 700)
            setPadding(dp(context, 2), dp(context, 14), 0, dp(context, 8))
        }
    }

    fun makeLabel(context: Context, palette: ThemePalette, text: String): TextView {
        return TextView(context).apply {
            this.text = text
            setTextColor(palette.textSecondary)
            textSize = 12f
            typeface = fontUi(context, 500)
            setPadding(dp(context, 2), dp(context, 8), 0, dp(context, 5))
        }
    }

    fun makeMonoInfo(context: Context, palette: ThemePalette, text: String): TextView {
        return TextView(context).apply {
            this.text = text
            setTextColor(palette.textPrimary)
            textSize = 12f
            fontFeatureSettings = "tnum"
            typeface = fontMono(context, 500)
            setLineSpacing(0f, 1.35f)
            setPadding(0, dp(context, 4), 0, dp(context, 6))
        }
    }

    fun makeInput(
        context: Context,
        palette: ThemePalette,
        hint: String,
        initial: String,
        isSecret: Boolean = false,
        isNumeric: Boolean = false,
        multiline: Boolean = false
    ): EditText {
        val hPad = dp(context, 14)
        val vPad = dp(context, 12)
        return EditText(context).apply {
            background = makeInputDrawable(context, palette, 12)
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textMuted)
            this.hint = hint
            setText(initial)
            textSize = 14f
            minHeight = dp(context, 48)
            setPadding(hPad, vPad, hPad, vPad)
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_DONE
            inputType = when {
                isNumeric && isSecret -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                isNumeric -> InputType.TYPE_CLASS_NUMBER
                isSecret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            typeface = if (isSecret || isNumeric) fontMono(context, 500) else fontUi(context, 400)
            if (isNumeric) fontFeatureSettings = "tnum"
            if (isSecret) {
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            }
            isSingleLine = !multiline
            if (multiline) {
                minLines = 3
                gravity = Gravity.TOP or Gravity.START
            }
        }
    }

    fun makeCardTitle(context: Context, palette: ThemePalette, text: String): TextView {
        return TextView(context).apply {
            this.text = text.uppercase()
            setTextColor(palette.accentBlueText)
            textSize = 10.5f
            letterSpacing = 0.08f
            typeface = fontUi(context, 700)
            setPadding(0, 0, 0, dp(context, 6))
        }
    }

    fun makeStatusBanner(
        context: Context,
        palette: ThemePalette,
        initialText: String,
        tone: StatusTone = StatusTone.INFO
    ): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 12), dp(context, 9), dp(context, 12), dp(context, 9))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(context, 6)
                bottomMargin = dp(context, 10)
            }
            val icon = ImageView(context).apply {
                id = android.R.id.icon
                layoutParams = LinearLayout.LayoutParams(dp(context, 16), dp(context, 16))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val label = TextView(context).apply {
                id = android.R.id.text1
                textSize = 11.5f
                typeface = fontMono(context, 600)
                setLineSpacing(0f, 1.28f)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(context, 8)
                }
            }
            addView(icon)
            addView(label)
            updateStatusBanner(this, palette, initialText, tone)
        }
    }

    fun updateStatusBanner(
        banner: LinearLayout,
        palette: ThemePalette,
        text: String,
        tone: StatusTone
    ) {
        val fg: Int
        val bg: Int
        val brd: Int
        val iconRes: Int
        when (tone) {
            StatusTone.OK -> {
                fg = palette.accentEmeraldText
                bg = palette.accentEmeraldDim
                brd = palette.accentEmeraldBorder
                iconRes = R.drawable.ic_check_circle
            }
            StatusTone.WARN -> {
                fg = palette.accentAmberText
                bg = palette.accentAmberDim
                brd = palette.accentAmberBorder
                iconRes = R.drawable.ic_warning
            }
            StatusTone.ERROR -> {
                fg = palette.accentCrimsonText
                bg = palette.accentCrimsonDim
                brd = palette.accentCrimsonBorder
                iconRes = R.drawable.ic_warning
            }
            StatusTone.INFO -> {
                fg = palette.accentBlueText
                bg = palette.accentBlueDim
                brd = palette.accentBlueBorder
                iconRes = R.drawable.ic_radio
            }
        }
        banner.background = makePillDrawable(banner.context, bg, brd, radiusDp = 12)
        banner.findViewById<ImageView>(android.R.id.icon)?.apply {
            setImageResource(iconRes)
            imageTintList = cachedColorStateList(fg)
        }
        banner.findViewById<TextView>(android.R.id.text1)?.apply {
            this.text = text
            setTextColor(fg)
        }
    }

    fun makeQuotaMeterBar(
        context: Context,
        palette: ThemePalette,
        label: String,
        used: Int,
        max: Int,
        extra: String = ""
    ): LinearLayout {
        val safeMax = max.coerceAtLeast(1)
        val rawRatio = (used.toFloat() / safeMax.toFloat()).coerceIn(0f, 1f)
        val displayRatio = if (used > 0 && rawRatio < 0.04f) 0.04f else rawRatio
        val fillColor = when {
            rawRatio >= 0.85f -> palette.accentCrimson
            rawRatio >= 0.60f -> palette.accentAmber
            else -> palette.accentEmerald
        }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(context, 4), 0, dp(context, 4))
            val top = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(TextView(context).apply {
                text = label
                setTextColor(palette.textPrimary)
                typeface = fontUi(context, 600)
                textSize = 11.5f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            top.addView(TextView(context).apply {
                text = "$used / $max$extra"
                setTextColor(palette.textSecondary)
                fontFeatureSettings = "tnum"
                typeface = fontMono(context, 600)
                textSize = 11f
            })
            addView(top)

            // Instant weight-based bar renders accurately on frame 1 with zero post() layout jump
            val track = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                weightSum = 1f
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(palette.borderStrong)
                    cornerRadius = dp(context, 999).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(context, 6)
                ).apply { topMargin = dp(context, 4) }
            }
            if (displayRatio > 0f) {
                track.addView(View(context).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        setColor(fillColor)
                        cornerRadius = dp(context, 999).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, displayRatio)
                })
            }
            if (displayRatio < 1f) {
                track.addView(View(context).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f - displayRatio)
                })
            }
            addView(track)
        }
    }

    fun makeSecretPasteRow(
        context: Context,
        palette: ThemePalette,
        hint: String,
        initial: String
    ): Pair<LinearLayout, EditText> {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val et = makeInput(context, palette, hint, initial, isSecret = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        var revealed = false
        val eyeBtn = android.widget.ImageButton(context).apply {
            setImageResource(R.drawable.ic_eye)
            imageTintList = ColorStateList.valueOf(palette.textSecondary)
            background = makeSecondaryButtonDrawable(context, palette, 12)
            contentDescription = "Toggle secret visibility"
            scaleType = ImageView.ScaleType.FIT_CENTER
            val pad = dp(context, 14)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(dp(context, 48), dp(context, 48)).apply {
                marginStart = dp(context, 6)
            }
            setOnClickListener {
                revealed = !revealed
                val sel = et.selectionEnd.coerceAtLeast(0)
                et.inputType = if (revealed) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                }
                et.typeface = fontMono(context, 500)
                et.setSelection(sel.coerceAtMost(et.text.length))
                imageTintList = ColorStateList.valueOf(if (revealed) palette.accentBlueText else palette.textSecondary)
            }
        }
        val pasteBtn = Button(context, null, 0, android.R.style.Widget_DeviceDefault_Button_Borderless).apply {
            text = "Paste"
            isAllCaps = false
            typeface = fontUi(context, 600)
            background = makeSecondaryButtonDrawable(context, palette, 12)
            setTextColor(palette.accentBlueText)
            textSize = 12f
            minHeight = dp(context, 48)
            minWidth = dp(context, 60)
            setPadding(dp(context, 10), 0, dp(context, 10), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 48)).apply {
                marginStart = dp(context, 6)
            }
            setOnClickListener {
                val clip = pasteFromClipboard(context)
                if (!clip.isNullOrBlank()) {
                    et.setText(clip.trim())
                    et.setSelection(et.text.length)
                } else {
                    Toast.makeText(context, "Clipboard empty", Toast.LENGTH_SHORT).show()
                }
            }
        }
        row.addView(et)
        row.addView(eyeBtn)
        row.addView(pasteBtn)
        return row to et
    }

    fun makeSwitchRow(
        context: Context,
        palette: ThemePalette,
        title: String,
        summary: String,
        checked: Boolean,
        onToggle: ((Boolean) -> Unit)? = null
    ): Pair<LinearLayout, Switch> {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(context, 8), 0, dp(context, 8))
            minimumHeight = dp(context, 52)
        }
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(context, 12)
            }
        }
        textCol.addView(TextView(context).apply {
            text = title
            setTextColor(palette.textPrimary)
            textSize = 14f
            typeface = fontUi(context, 600)
        })
        if (summary.isNotEmpty()) {
            textCol.addView(TextView(context).apply {
                text = summary
                setTextColor(palette.textSecondary)
                textSize = 12f
                typeface = fontUi(context, 400)
                setPadding(0, dp(context, 2), 0, 0)
            })
        }
        val sw = Switch(context).apply {
            isChecked = checked
            contentDescription = title
            minWidth = dp(context, 48)
            minHeight = dp(context, 48)
            if (onToggle != null) {
                setOnCheckedChangeListener { _, isCh -> onToggle(isCh) }
            }
        }
        container.isClickable = true
        container.isFocusable = true
        container.setOnClickListener {
            performKeypadTick(it)
            sw.toggle()
        }
        container.addView(textCol)
        container.addView(sw)
        return container to sw
    }

    fun makeCheckBox(context: Context, palette: ThemePalette, label: String, checked: Boolean): CheckBox {
        return CheckBox(context).apply {
            text = label
            isChecked = checked
            typeface = fontUi(context, 500)
            setTextColor(palette.textPrimary)
            buttonTintList = ColorStateList.valueOf(palette.accentBlue)
            textSize = 13f
            minHeight = dp(context, 48)
        }
    }

    fun makeActionButton(
        context: Context,
        palette: ThemePalette,
        label: String,
        primary: Boolean,
        danger: Boolean = false,
        onClick: () -> Unit
    ): Button {
        return Button(context, null, 0, android.R.style.Widget_DeviceDefault_Button_Borderless).apply {
            text = label
            isAllCaps = false
            when {
                danger -> {
                    background = makeDangerButtonDrawable(context, palette, 12)
                    setTextColor(palette.accentCrimsonText)
                    typeface = fontUi(context, 600)
                }
                primary -> {
                    background = makePrimaryButtonDrawable(context, 12)
                    setTextColor(context.getColor(R.color.white))
                    typeface = fontUi(context, 700)
                }
                else -> {
                    background = makeSecondaryButtonDrawable(context, palette, 12)
                    setTextColor(palette.textPrimary)
                    typeface = fontUi(context, 600)
                }
            }
            textSize = 13f
            minHeight = dp(context, 48)
            setPadding(dp(context, 14), 0, dp(context, 14), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(context, 48)
            ).apply {
                topMargin = dp(context, 8)
            }
            setOnClickListener { onClick() }
        }
    }

    fun styleActionButton(context: Context, palette: ThemePalette, btn: Button, primary: Boolean) {
        btn.isAllCaps = false
        if (primary) {
            btn.background = makePrimaryButtonDrawable(context, 12)
            btn.setTextColor(context.getColor(R.color.white))
            btn.typeface = fontUi(context, 700)
        } else {
            btn.background = makeSecondaryButtonDrawable(context, palette, 12)
            btn.setTextColor(palette.textPrimary)
            btn.typeface = fontUi(context, 600)
        }
    }

    fun styleChip(context: Context, palette: ThemePalette, chip: TextView, selected: Boolean) {
        chip.isSelected = selected
        chip.typeface = fontUi(context, if (selected) 700 else 500)
        if (selected) {
            chip.background = makePrimaryButtonDrawable(context, 999)
            chip.setTextColor(context.getColor(R.color.white))
        } else {
            val content = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(palette.sheet)
                setStroke(dp(context, 1), palette.border)
                cornerRadius = dp(context, 999).toFloat()
            }
            val mask = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.WHITE)
                cornerRadius = dp(context, 999).toFloat()
            }
            chip.background = RippleDrawable(cachedColorStateList(palette.ripple), content, mask)
            chip.setTextColor(palette.textSecondary)
        }
    }

    fun makeChip(
        context: Context,
        palette: ThemePalette,
        label: String,
        selected: Boolean,
        onClick: () -> Unit
    ): TextView {
        return TextView(context).apply {
            text = label
            textSize = 12f
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            styleChip(context, palette, this, selected)
            val hPad = dp(context, 14)
            setPadding(hPad, 0, hPad, 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(context, 34)
            ).apply {
                marginEnd = dp(context, 8)
            }
            setOnClickListener { onClick() }
        }
    }

    fun makeCard(context: Context, palette: ThemePalette? = null): LinearLayout {
        val p = dp(context, 16)
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            if (palette != null) {
                background = makeCardDrawable(context, palette, 16)
            } else {
                setBackgroundResource(R.drawable.bg_card_specular)
            }
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(context, 12)
            }
        }
    }
}
