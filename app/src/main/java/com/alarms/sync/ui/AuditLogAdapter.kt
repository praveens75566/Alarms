package com.alarms.sync.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.TextView
import com.alarms.sync.R
import com.alarms.sync.core.model.AuditLogEntry
import com.alarms.sync.core.model.JobState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class AuditLogAdapter(
    private val context: Context,
    private var palette: ThemePalette,
    private val onRetryClick: (Long) -> Unit
) : BaseAdapter() {

    private val items = ArrayList<AuditLogEntry>(100)
    private val expandedIds = HashSet<Long>()
    private val inflater = LayoutInflater.from(context)

    fun updatePalette(newPalette: ThemePalette) {
        if (palette === newPalette) return
        palette = newPalette
        notifyDataSetChanged()
    }

    fun submitList(newItems: List<AuditLogEntry>) {
        if (items.size == newItems.size) {
            var same = true
            for (i in items.indices) {
                if (items[i] != newItems[i]) {
                    same = false
                    break
                }
            }
            if (same) return
        }
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    override fun getCount(): Int = items.size

    override fun getItem(position: Int): AuditLogEntry = items[position]

    override fun getItemId(position: Int): Long = items[position].id

    override fun hasStableIds(): Boolean = true

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view: View
        val holder: ViewHolder
        if (convertView == null) {
            view = inflater.inflate(R.layout.item_audit_log, parent, false)
            val newHolder = ViewHolder(
                cardRoot = view.findViewById(R.id.card_audit_item),
                accentBar = view.findViewById(R.id.view_log_accent_bar),
                tvHeader = view.findViewById(R.id.tv_log_header),
                tvBadge = view.findViewById(R.id.tv_log_badge),
                tvPreview = view.findViewById(R.id.tv_log_preview),
                expandContainer = view.findViewById(R.id.log_expand_container),
                tvDetails = view.findViewById(R.id.tv_log_details),
                btnRetry = view.findViewById(R.id.btn_log_retry)
            )
            newHolder.tvHeader.typeface = UiHelpers.fontUi(context, 600)
            newHolder.tvBadge.typeface = UiHelpers.fontMono(context, 700)
            newHolder.tvPreview.typeface = UiHelpers.fontUi(context, 400)
            newHolder.tvDetails.typeface = UiHelpers.fontMono(context, 400)
            newHolder.btnRetry.typeface = UiHelpers.fontUi(context, 600)
            newHolder.cardRoot.setOnClickListener { v ->
                val id = newHolder.boundEntryId
                if (id >= 0L) {
                    UiHelpers.performKeypadTick(v)
                    if (!expandedIds.remove(id)) expandedIds.add(id)
                    notifyDataSetChanged()
                }
            }
            newHolder.btnRetry.setOnClickListener { v ->
                val refId = newHolder.boundRefId
                if (refId >= 0L) {
                    UiHelpers.performKeypadTick(v)
                    onRetryClick(refId)
                }
            }
            view.tag = newHolder
            holder = newHolder
        } else {
            view = convertView
            holder = view.tag as ViewHolder
        }

        val entry = items[position]
        holder.boundEntryId = entry.id
        holder.boundRefId = entry.refId

        val paletteChanged = holder.boundPalette !== palette
        if (paletteChanged) {
            holder.boundPalette = palette
            holder.cardRoot.background = UiHelpers.makeRippleCardDrawable(context, palette, 14)
            holder.tvHeader.setTextColor(palette.textPrimary)
            holder.tvPreview.setTextColor(palette.textSecondary)
            holder.tvDetails.setTextColor(palette.textSecondary)
            holder.tvDetails.background = UiHelpers.makeSurfaceDrawable(context, palette, 10)
            holder.btnRetry.background = UiHelpers.makeSecondaryButtonDrawable(context, palette, 10)
            holder.btnRetry.setTextColor(palette.accentBlueText)
            holder.boundTone = -1
        }

        val hdrKey = "hdr_${entry.id}_${entry.timestampMs}_${entry.state.code}"
        if (holder.boundHeaderKey != hdrKey) {
            holder.boundHeaderKey = hdrKey
            val timeStr = TIME_FMT.format(Instant.ofEpochMilli(entry.timestampMs))
            val safeSender = UiHelpers.bidiSafeSingleLine(entry.sender)
            val simLabel = if (entry.simSlot in 1..2) "SIM${entry.simSlot}" else "SYS"
            val otpTag = if (entry.isOtp) " • OTP" else ""
            val headerStr = "#${entry.refId}  $safeSender  •  $simLabel$otpTag  •  $timeStr"
            holder.tvHeader.tag = hdrKey
            UiHelpers.bindPrecomputedAsync(holder.tvHeader, hdrKey, headerStr)
        }

        val prevKey = "prv_${entry.id}_${entry.preview.hashCode()}"
        if (holder.boundPreviewKey != prevKey) {
            holder.boundPreviewKey = prevKey
            holder.tvPreview.tag = prevKey
            UiHelpers.bindPrecomputedAsync(holder.tvPreview, prevKey, entry.preview)
        }

        val tone = when (entry.state) {
            JobState.SENT -> 0
            JobState.QUEUED, JobState.IN_FLIGHT, JobState.RETRY_WAIT -> 1
            JobState.PERMANENT_FAIL, JobState.EXPIRED -> 2
        }
        if (holder.boundTone != tone) {
            holder.boundTone = tone
            val barColor: Int
            val badgeFill: Int
            val badgeStroke: Int
            val badgeTextColor: Int
            when (tone) {
                0 -> {
                    barColor = palette.accentEmerald
                    badgeFill = palette.accentEmeraldDim
                    badgeStroke = palette.accentEmeraldBorder
                    badgeTextColor = palette.accentEmeraldText
                }
                1 -> {
                    barColor = palette.accentAmber
                    badgeFill = palette.accentAmberDim
                    badgeStroke = palette.accentAmberBorder
                    badgeTextColor = palette.accentAmberText
                }
                else -> {
                    barColor = palette.accentCrimson
                    badgeFill = palette.accentCrimsonDim
                    badgeStroke = palette.accentCrimsonBorder
                    badgeTextColor = palette.accentCrimsonText
                }
            }
            val existingBadge = holder.badgeDrawable
            if (existingBadge != null) {
                existingBadge.setColor(badgeFill)
                existingBadge.setStroke(UiHelpers.dp(context, 1), badgeStroke)
            } else {
                val created = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(badgeFill)
                    setStroke(UiHelpers.dp(context, 1), badgeStroke)
                    cornerRadius = UiHelpers.dp(context, 999).toFloat()
                }
                holder.badgeDrawable = created
                holder.tvBadge.background = created
            }
            holder.tvBadge.setTextColor(badgeTextColor)

            val barBg = holder.accentBarDrawable
            if (barBg != null) {
                barBg.setColor(barColor)
            } else {
                val created = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    setColor(barColor)
                    cornerRadius = UiHelpers.dp(context, 4).toFloat()
                }
                holder.accentBarDrawable = created
                holder.accentBar.background = created
            }
        }
        val badgeText = when (entry.state) {
            JobState.SENT -> "● OK"
            JobState.RETRY_WAIT -> "● RETRY"
            JobState.QUEUED, JobState.IN_FLIGHT -> "● QUEUED"
            JobState.EXPIRED -> "● EXPIRED"
            JobState.PERMANENT_FAIL -> "● FAIL"
        }
        if (holder.boundBadgeText != badgeText) {
            holder.boundBadgeText = badgeText
            holder.tvBadge.text = badgeText
        }

        val isExpanded = expandedIds.contains(entry.id)
        if (holder.boundExpanded != isExpanded) {
            holder.boundExpanded = isExpanded
            holder.expandContainer.visibility = if (isExpanded) View.VISIBLE else View.GONE
        }
        if (isExpanded) {
            val detailKey = "${entry.id}_${entry.attempts}_${entry.latencyMs}_${entry.bytesSent}_${entry.errorSummary.hashCode()}_${entry.state.code}"
            if (holder.boundDetailKey != detailKey) {
                holder.boundDetailKey = detailKey
                val errPart = if (entry.errorSummary.isNotBlank()) "\nError: ${entry.errorSummary}" else ""
                holder.tvDetails.text =
                    "Ch: ${entry.channel}  |  Try: ${entry.attempts}  |  ${entry.latencyMs}ms  |  ${entry.bytesSent}B$errPart"
                val canRetry = !entry.isCommand && entry.state != JobState.SENT
                holder.btnRetry.visibility = if (canRetry) View.VISIBLE else View.GONE
            }
        }

        return view
    }

    private class ViewHolder(
        val cardRoot: View,
        val accentBar: View,
        val tvHeader: TextView,
        val tvBadge: TextView,
        val tvPreview: TextView,
        val expandContainer: LinearLayout,
        val tvDetails: TextView,
        val btnRetry: TextView,
        var boundEntryId: Long = -1L,
        var boundRefId: Long = -1L,
        var boundPalette: ThemePalette? = null,
        var boundTone: Int = -1,
        var boundHeaderKey: String = "",
        var boundPreviewKey: String = "",
        var boundDetailKey: String = "",
        var boundBadgeText: String = "",
        var boundExpanded: Boolean = false,
        var accentBarDrawable: GradientDrawable? = null,
        var badgeDrawable: GradientDrawable? = null
    )

    companion object {
        private val TIME_FMT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())
    }
}
