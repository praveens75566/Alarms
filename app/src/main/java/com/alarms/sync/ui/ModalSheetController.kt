package com.alarms.sync.ui

import android.app.Activity
import android.view.View
import android.view.ViewStub
import android.widget.LinearLayout
import android.widget.TextView
import com.alarms.sync.core.storage.AlarmsDatabase
import com.alarms.sync.databinding.ViewModalSheetBinding

class ModalSheetController(
    private val activity: Activity,
    private val stub: ViewStub
) {
    private var binding: ViewModalSheetBinding? = null
    private var boundPalette: ThemePalette? = null

    fun isOpen(): Boolean = binding?.modalSheetRoot?.visibility == View.VISIBLE

    fun getBottomBarView(): View? = binding?.modalBottomBar

    fun close() {
        binding?.let {
            it.modalBodyContainer.animate().cancel()
            it.modalBodyContainer.removeAllViews()
            it.modalSheetRoot.visibility = View.GONE
            it.modalBottomBar.translationY = 0f
        }
    }

    fun openSheet(
        title: String,
        primaryLabel: String = "Save",
        secondaryLabel: String? = "Cancel",
        showBottomBar: Boolean = true,
        onPrimary: (() -> Unit)? = null,
        onSecondary: (() -> Unit)? = null,
        buildBody: (container: LinearLayout, palette: ThemePalette) -> Unit
    ) {
        val b = ensureInflated()
        val cfg = AlarmsDatabase.peekConfigSafe(activity)
        val palette = UiHelpers.resolvePalette(activity, cfg.themeMode)

        if (boundPalette !== palette) {
            boundPalette = palette
            b.modalSheetRoot.setBackgroundColor(palette.canvas)
            b.modalHeaderBar.setBackgroundColor(palette.canvas)
            b.modalHandlePill.background = UiHelpers.makePillDrawable(activity, palette.borderStrong, palette.borderStrong)
            b.modalHeaderDivider.setBackgroundColor(palette.border)
            b.modalBottomBar.setBackgroundColor(palette.surface)
            b.modalBottomDivider.setBackgroundColor(palette.border)
            b.tvModalTitle.setTextColor(palette.textPrimary)
            b.tvModalTitle.typeface = UiHelpers.fontUi(activity, 700)
            b.btnModalClose.imageTintList = UiHelpers.cachedColorStateList(palette.textSecondary)
            UiHelpers.styleActionButton(activity, palette, b.btnModalPrimary, primary = true)
            UiHelpers.styleActionButton(activity, palette, b.btnModalSecondary, primary = false)
        }
        b.tvModalTitle.text = title

        b.modalBodyContainer.animate().cancel()
        b.modalBodyContainer.removeAllViews()
        b.modalScroll.scrollTo(0, 0)

        buildBody(b.modalBodyContainer, palette)

        b.modalBottomBar.visibility = if (showBottomBar) View.VISIBLE else View.GONE
        b.modalBottomBar.translationY = 0f

        b.btnModalPrimary.text = primaryLabel
        b.btnModalPrimary.visibility = if (onPrimary != null) View.VISIBLE else View.GONE
        b.btnModalPrimary.setOnClickListener { onPrimary?.invoke() }

        if (secondaryLabel != null) {
            b.btnModalSecondary.text = secondaryLabel
            b.btnModalSecondary.visibility = View.VISIBLE
            b.btnModalSecondary.setOnClickListener {
                if (onSecondary != null) onSecondary.invoke() else close()
            }
        } else {
            b.btnModalSecondary.visibility = View.GONE
        }

        b.btnModalClose.setOnClickListener { close() }
        b.modalSheetRoot.visibility = View.VISIBLE
        b.modalSheetRoot.bringToFront()
        UiHelpers.animateFadeSlideIn(b.modalBodyContainer, distanceDp = 12, durationMs = 200L)
    }

    fun showConfirmation(
        title: String,
        impactSummary: String,
        confirmLabel: String,
        onConfirm: () -> Unit
    ) {
        openSheet(
            title = title,
            primaryLabel = confirmLabel,
            secondaryLabel = "Cancel",
            onPrimary = {
                close()
                onConfirm()
            }
        ) { container, palette ->
            val card = UiHelpers.makeCard(activity, palette)
            card.addView(TextView(activity).apply {
                text = impactSummary
                setTextColor(palette.textPrimary)
                typeface = UiHelpers.fontUi(activity, 400)
                setLineSpacing(0f, 1.35f)
                textSize = 14f
            })
            container.addView(card)
        }
    }

    fun showSingleChoice(
        title: String,
        options: List<Pair<String, String>>,
        selectedKey: String,
        onSelect: (String) -> Unit
    ) {
        openSheet(
            title = title,
            primaryLabel = "Close",
            secondaryLabel = null,
            showBottomBar = false
        ) { container, palette ->
            for ((key, label) in options) {
                val isSel = key == selectedKey
                container.addView(
                    UiHelpers.makeActionButton(
                        activity,
                        palette,
                        if (isSel) "●  $label" else label,
                        primary = isSel
                    ) {
                        close()
                        onSelect(key)
                    }
                )
            }
        }
    }

    fun showTextPrompt(
        title: String,
        hint: String,
        initial: String,
        isSecret: Boolean = false,
        isNumeric: Boolean = false,
        confirmLabel: String = "Save",
        onSubmit: (String) -> Unit
    ) {
        lateinit var et: android.widget.EditText
        openSheet(
            title = title,
            primaryLabel = confirmLabel,
            secondaryLabel = "Cancel",
            onPrimary = {
                val valStr = et.text.toString().trim()
                close()
                onSubmit(valStr)
            }
        ) { container, palette ->
            container.addView(UiHelpers.makeLabel(activity, palette, hint))
            et = UiHelpers.makeInput(activity, palette, hint, initial, isSecret = isSecret, isNumeric = isNumeric)
            container.addView(et)
        }
    }

    private fun ensureInflated(): ViewModalSheetBinding {
        binding?.let { return it }
        val view = stub.inflate()
        val b = ViewModalSheetBinding.bind(view)
        binding = b
        return b
    }
}
