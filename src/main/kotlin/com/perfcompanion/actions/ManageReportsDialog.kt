package com.perfcompanion.actions

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBScrollPane
import com.perfcompanion.instrumentation.InstrumentationStateService
import java.awt.*
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.format.DateTimeFormatter
import javax.swing.*
import javax.swing.border.EmptyBorder

/**
 * "Manage Reports" dialog — shows every report cached in the current session and lets the
 * user remove individual entries before generating the final PDF.
 *
 * Layout: a scrollable list of report cards, one per cached item. Each card shows:
 *   - An icon + type label (Static Analysis, Recomposition Counts, Overdraw Capture)
 *   - The composable name / root composable
 *   - Key metadata (timestamp, device, grade, finding counts)
 *   - A "Remove" button that appears on hover and requires a confirmation dialog
 *
 * Removing a card calls the granular remove method on InstrumentationStateService — it does
 * not wipe the whole session. The dialog refreshes in-place after each removal.
 *
 * The dialog is non-modal (DialogWrapper with OK button only) so the user can keep it open
 * while reviewing code if needed.
 */
class ManageReportsDialog(
    private val project: Project,
    private val state: InstrumentationStateService
) : DialogWrapper(project, true) {

    // ── Colours & dimensions ──────────────────────────────────────────────────────────

    private val BG_WINDOW    = Color(0x1E1F22)   // IDE dark background
    private val BG_CARD      = Color(0x2B2D30)   // card surface
    private val BG_CARD_HOV  = Color(0x323438)   // card hovered
    private val BG_TAG_BLUE  = Color(0x1A3A52)
    private val BG_TAG_PURP  = Color(0x2E1A52)
    private val BG_TAG_GREEN = Color(0x1A3A2A)
    private val FG_PRIMARY   = Color(0xDFE1E5)
    private val FG_SECONDARY = Color(0x9DA0A8)
    private val FG_ACCENT    = Color(0x6B9FE4)
    private val CLR_REMOVE   = Color(0xC75F5F)
    private val CLR_REMOVE_H = Color(0xE07070)
    private val BORDER_CARD  = Color(0x3D3F43)

    private val CARD_RADIUS  = 10
    private val CARD_PAD     = 16
    private val CARD_GAP     = 10

    // ── State ─────────────────────────────────────────────────────────────────────────

    /** Mutable list of card descriptors — rebuilt from service state, mutated on remove. */
    private val cards = mutableListOf<ReportCard>()
    private lateinit var listPanel: JPanel
    private lateinit var emptyLabel: JLabel

    // ── Card model ────────────────────────────────────────────────────────────────────

    sealed class ReportCard {
        abstract val id: String
        abstract val icon: String
        abstract val typeLabel: String
        abstract val title: String
        abstract val subtitle: String
        abstract val meta: String
        abstract val tagText: String
        abstract val tagBg: Color

        /** Whether this card can be individually removed (everything can). */
        open val removable: Boolean get() = true

        data class StaticAnalysis(
            val rootComposable: String,
            val highCount: Int,
            val mediumCount: Int,
            val scannedCount: Int,
            override val tagBg: Color
        ) : ReportCard() {
            override val id        = "static"
            override val icon      = "🔬"
            override val typeLabel = "Static Analysis"
            override val title     = rootComposable
            override val subtitle  = "$scannedCount composables scanned"
            override val meta      = "🔴 $highCount high  🟠 $mediumCount medium"
            override val tagText   = "STATIC"
        }

        data class RecompositionCounts(
            val composableCount: Int,
            val totalCount: Int,
            val peakCount: Int,
            override val tagBg: Color
        ) : ReportCard() {
            override val id        = "recomp"
            override val icon      = "⚡"
            override val typeLabel = "Recomposition Counts"
            override val title     = "$composableCount composable(s) measured"
            override val subtitle  = "Peak: $peakCount  ·  Total: $totalCount recompositions"
            override val meta      = if (peakCount >= 50) "🔴 High recomposition detected"
            else if (peakCount >= 10) "🟡 Moderate recomposition"
            else "✅ Low recomposition"
            override val tagText   = "RECOMP"
        }

        data class OverdrawCapture(
            val index: Int,         // index into overdrawCaptureReports list
            val composableName: String,
            val grade: String,
            val score: Double,
            val deviceSerial: String?,
            val packageName: String,
            val capturedAt: String,
            val findingCount: Int,
            val layerDepth: Int?,
            override val tagBg: Color
        ) : ReportCard() {
            override val id        = "overdraw_$index"
            override val icon      = "📸"
            override val typeLabel = "Overdraw Capture"
            override val title     = composableName
            override val subtitle  = "Device: ${deviceSerial ?: "unknown"}  ·  $capturedAt"
            override val meta      = "Grade: $grade (score ${"%.3f".format(score)})${
                if (findingCount > 0) "  ·  $findingCount static finding(s)" else ""
            }${
                if (layerDepth != null) "  ·  layer depth $layerDepth" else ""
            }"
            override val tagText   = grade.uppercase()
        }

        data class StaticRecompositionAnalysis(
            val index: Int,
            val rootComposable: String,
            val highCount: Int,
            val mediumCount: Int,
            val scannedCount: Int,
            val analyzedAt: String,
            override val tagBg: Color
        ) : ReportCard() {
            override val id        = "static_recomp_$index"
            override val icon      = "🔬"
            override val typeLabel = "Static Recomp. Analysis"
            override val title     = rootComposable
            override val subtitle  = "$scannedCount composables scanned · $analyzedAt"
            override val meta      = "🔴 $highCount high  🟠 $mediumCount medium"
            override val tagText   = "STATIC"
        }

        data class OverdrawRiskAnalysis(
            val index: Int,
            val rootComposable: String,
            val highCount: Int,
            val mediumCount: Int,
            val scannedCount: Int,
            val analyzedAt: String,
            override val tagBg: Color
        ) : ReportCard() {
            override val id        = "overdraw_risk_$index"
            override val icon      = "🎨"
            override val typeLabel = "Overdraw Risk Analysis"
            override val title     = rootComposable
            override val subtitle  = "$scannedCount composables scanned · $analyzedAt"
            override val meta      = "🔴 $highCount high  🟠 $mediumCount medium"
            override val tagText   = "RISK"
        }
    }

    // ── Init ──────────────────────────────────────────────────────────────────────────

    init {
        title = "Manage Cached Reports"
        setSize(620, 500)
        isResizable = true
        init()
        rebuildCards()
    }

    // ── DialogWrapper ─────────────────────────────────────────────────────────────────

    override fun createCenterPanel(): JComponent {
        val root = JPanel(BorderLayout()).apply {
            background = BG_WINDOW
            preferredSize = Dimension(620, 460)
        }

        // ── Header ──────────────────────────────────────────────────────────────────
        val header = JPanel(BorderLayout()).apply {
            background = BG_WINDOW
            border = EmptyBorder(16, 20, 8, 20)
        }
        header.add(JLabel("Reports included in final PDF").apply {
            font = Font("Segoe UI", Font.BOLD, 14)
            foreground = FG_PRIMARY
        }, BorderLayout.WEST)
        header.add(JLabel("Hover a report and click Remove to exclude it").apply {
            font = Font("Segoe UI", Font.PLAIN, 12)
            foreground = FG_SECONDARY
        }, BorderLayout.EAST)
        root.add(header, BorderLayout.NORTH)

        // ── Card list ────────────────────────────────────────────────────────────────
        listPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = BG_WINDOW
            border = EmptyBorder(0, 16, 16, 16)
        }

        emptyLabel = JLabel("No reports cached in this session.").apply {
            font = Font("Segoe UI", Font.PLAIN, 13)
            foreground = FG_SECONDARY
            alignmentX = Component.CENTER_ALIGNMENT
            border = EmptyBorder(40, 0, 0, 0)
        }

        val scroll = JBScrollPane(listPanel).apply {
            border = null
            background = BG_WINDOW
            viewport.background = BG_WINDOW
            verticalScrollBar.unitIncrement = 16
        }
        root.add(scroll, BorderLayout.CENTER)

        return root
    }

    override fun createActions() = arrayOf(buildRemoveAllAction(), okAction)

    private fun buildRemoveAllAction(): Action {
        return object : AbstractAction("Remove All") {
            override fun actionPerformed(e: java.awt.event.ActionEvent?) {
                if (cards.isEmpty()) return
                val choice = Messages.showOkCancelDialog(
                    project,
                    "Remove all ${cards.size} cached report(s) from this session?\n\n" +
                            "This clears every static analysis, overdraw risk, recomposition counts, " +
                            "and overdraw capture report.\n\n" +
                            "This only affects the current session — no files are deleted and your code is not modified.",
                    "Remove all reports",
                    "Remove All",
                    "Cancel",
                    Messages.getWarningIcon()
                )
                if (choice != Messages.OK) return
                state.clear()
                rebuildCards()
            }
        }
    }

    private fun rebuildCards() {
        cards.clear()

        // ── Static Recomposition Analysis (from Analyze Composable Perf) ─────────────
        state.currentStaticRecompositionReports().forEachIndexed { idx, entry ->
            cards += ReportCard.StaticRecompositionAnalysis(
                index          = idx,
                rootComposable = entry.report.rootComposable,
                highCount      = entry.report.highCount,
                mediumCount    = entry.report.mediumCount,
                scannedCount   = entry.report.composablesScanned.size,
                analyzedAt     = entry.analyzedAt.format(DateTimeFormatter.ofPattern("dd MMM HH:mm:ss")),
                tagBg          = BG_TAG_BLUE
            )
        }

        // ── Overdraw Risk Analysis (from Analyze Overdraw Risks) ─────────────────────
        state.currentOverdrawRiskReports().forEachIndexed { idx, entry ->
            val color = when {
                entry.highCount == 0 && entry.mediumCount == 0 -> BG_TAG_GREEN
                entry.highCount > 0 -> BG_TAG_PURP
                else -> BG_TAG_BLUE
            }
            cards += ReportCard.OverdrawRiskAnalysis(
                index          = idx,
                rootComposable = entry.rootComposable,
                highCount      = entry.highCount,
                mediumCount    = entry.mediumCount,
                scannedCount   = entry.scannedComposables.size,
                analyzedAt     = entry.analyzedAt.format(DateTimeFormatter.ofPattern("dd MMM HH:mm:ss")),
                tagBg          = color
            )
        }

        // ── Inject static analysis (from Inject Recomposition Tracking) ──────────────
        val staticReport = state.currentStaticReport()
        if (staticReport != null) {
            cards += ReportCard.StaticAnalysis(
                rootComposable = staticReport.rootComposable,
                highCount      = staticReport.highCount,
                mediumCount    = staticReport.mediumCount,
                scannedCount   = staticReport.composablesScanned.size,
                tagBg          = BG_TAG_BLUE
            )
        }

        val counts = state.currentCounts()
        if (counts.isNotEmpty()) {
            cards += ReportCard.RecompositionCounts(
                composableCount = state.currentInstrumented().size,
                totalCount      = counts.values.sum(),
                peakCount       = counts.values.maxOrNull() ?: 0,
                tagBg           = BG_TAG_PURP
            )
        }

        // ── Overdraw Screenshot Captures ─────────────────────────────────────────────
        state.currentOverdrawCaptureReports().forEachIndexed { idx, capture ->
            val gradeColor = when (capture.pixelAnalysis.grade) {
                "Excellent", "Good" -> BG_TAG_GREEN
                else                -> BG_TAG_PURP
            }
            cards += ReportCard.OverdrawCapture(
                index          = idx,
                composableName = capture.composableName,
                grade          = capture.pixelAnalysis.grade,
                score          = capture.pixelAnalysis.weightedScore,
                deviceSerial   = capture.deviceSerial,
                packageName    = capture.packageName,
                capturedAt     = capture.capturedAt.format(
                    DateTimeFormatter.ofPattern("dd MMM HH:mm:ss")
                ),
                findingCount   = capture.staticFindings.size,
                layerDepth     = capture.layerAnalysis?.maxDepth,
                tagBg          = gradeColor
            )
        }

        refreshListPanel()
    }

    private fun refreshListPanel() {
        listPanel.removeAll()

        if (cards.isEmpty()) {
            listPanel.add(emptyLabel)
        } else {
            cards.forEachIndexed { idx, card ->
                listPanel.add(buildCardRow(card, idx))
                if (idx < cards.size - 1) {
                    listPanel.add(Box.createVerticalStrut(CARD_GAP))
                }
            }
        }
        listPanel.revalidate()
        listPanel.repaint()
    }

    // ── Card row UI ───────────────────────────────────────────────────────────────────

    private fun buildCardRow(card: ReportCard, cardIndex: Int): JPanel {
        // Outer panel — acts as the hover target and rounded card surface
        val row = object : JPanel(BorderLayout(12, 0)) {
            override fun paintComponent(g: Graphics) {
                val g2 = g as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = background
                g2.fillRoundRect(0, 0, width, height, CARD_RADIUS, CARD_RADIUS)
            }
            override fun paintBorder(g: Graphics) {
                val g2 = g as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = BORDER_CARD
                g2.drawRoundRect(0, 0, width - 1, height - 1, CARD_RADIUS, CARD_RADIUS)
            }
            override fun isOpaque() = false
        }.apply {
            background = BG_CARD
            border = EmptyBorder(CARD_PAD, CARD_PAD, CARD_PAD, CARD_PAD)
            maximumSize = Dimension(Int.MAX_VALUE, 90)
            minimumSize = Dimension(0, 72)
            alignmentX = Component.LEFT_ALIGNMENT
        }

        // ── Left: icon + type tag ─────────────────────────────────────────────────
        val iconLabel = JLabel(card.icon).apply {
            font = Font("Segoe UI Emoji", Font.PLAIN, 22)
            foreground = FG_PRIMARY
        }

        val typeTag = buildTag(card.typeLabel, card.tagBg)

        val leftPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            preferredSize = Dimension(130, 0)
            minimumSize = Dimension(130, 0)
            maximumSize = Dimension(130, Int.MAX_VALUE)
        }
        leftPanel.add(iconLabel)
        leftPanel.add(Box.createVerticalStrut(6))
        leftPanel.add(typeTag)

        // ── Centre: title + subtitle + meta ──────────────────────────────────────
        val titleLabel = JLabel(card.title).apply {
            font = Font("Segoe UI", Font.BOLD, 13)
            foreground = FG_PRIMARY
        }
        val subtitleLabel = JLabel(card.subtitle).apply {
            font = Font("Segoe UI", Font.PLAIN, 12)
            foreground = FG_SECONDARY
        }
        val metaLabel = JLabel(card.meta).apply {
            font = Font("Segoe UI", Font.PLAIN, 11)
            foreground = FG_ACCENT
        }

        val centrePanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
        }
        centrePanel.add(titleLabel)
        centrePanel.add(Box.createVerticalStrut(3))
        centrePanel.add(subtitleLabel)
        centrePanel.add(Box.createVerticalStrut(3))
        centrePanel.add(metaLabel)

        // ── Right: Remove button (hidden until hover) ─────────────────────────────
        val removeBtn = buildRemoveButton(card, cardIndex)
        removeBtn.isVisible = false   // hidden by default, shown on hover

        row.add(leftPanel,   BorderLayout.WEST)
        row.add(centrePanel, BorderLayout.CENTER)
        row.add(removeBtn,   BorderLayout.EAST)

        // Hover: reveal Remove button + lighten card background
        val hoverAdapter = object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) {
                row.background = BG_CARD_HOV
                removeBtn.isVisible = true
                row.repaint()
            }
            override fun mouseExited(e: MouseEvent) {
                // Only hide if the mouse actually left the card (not entered the button)
                val rel = SwingUtilities.convertPoint(e.component, e.point, row)
                if (!row.contains(rel)) {
                    row.background = BG_CARD
                    removeBtn.isVisible = false
                    row.repaint()
                }
            }
        }
        row.addMouseListener(hoverAdapter)
        // Propagate hover from child panels so the button doesn't flicker
        for (comp in listOf(leftPanel, centrePanel, titleLabel, subtitleLabel, metaLabel, iconLabel, typeTag)) {
            comp.addMouseListener(hoverAdapter)
        }

        return row
    }

    // ── Remove button ─────────────────────────────────────────────────────────────────

    private fun buildRemoveButton(card: ReportCard, cardIndex: Int): JButton {
        return object : JButton("Remove") {
            override fun paintComponent(g: Graphics) {
                val g2 = g as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = if (model.isRollover) CLR_REMOVE_H else CLR_REMOVE
                g2.fillRoundRect(0, 0, width, height, 8, 8)
                g2.color = Color.WHITE
                g2.font = Font("Segoe UI", Font.BOLD, 12)
                val fm = g2.fontMetrics
                val x = (width - fm.stringWidth(text)) / 2
                val y = (height + fm.ascent - fm.descent) / 2
                g2.drawString(text, x, y)
            }
            override fun isOpaque() = false
            override fun isBorderPainted() = false
            override fun isContentAreaFilled() = false
        }.apply {
            preferredSize = Dimension(74, 32)
            minimumSize   = Dimension(74, 32)
            maximumSize   = Dimension(74, 32)
            isFocusPainted = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addActionListener { onRemoveClicked(card, cardIndex) }
        }
    }

    // ── Remove logic ──────────────────────────────────────────────────────────────────

    private fun onRemoveClicked(card: ReportCard, cardIndex: Int) {
        val (typeDesc, consequence) = when (card) {
            is ReportCard.StaticRecompositionAnalysis -> Pair(
                "Static Recomposition Analysis for '${card.rootComposable}' (${card.analyzedAt})",
                "The static recomposition findings, risk ranking chart, and fix suggestions\n" +
                        "for this analysis run will not appear in the final PDF."
            )
            is ReportCard.OverdrawRiskAnalysis -> Pair(
                "Overdraw Risk Analysis for '${card.rootComposable}' (${card.analyzedAt})",
                "The overdraw risk gauge, findings table, and fix suggestions\n" +
                        "for this analysis run will not appear in the final PDF."
            )
            is ReportCard.StaticAnalysis -> Pair(
                "Inject Static Analysis report for '${card.rootComposable}'",
                "The static findings table, risk score chart, and per-composable fix suggestions\n" +
                        "will not appear in the final PDF.\n\n" +
                        "Note: recomposition counts data will also be removed, as it is tied to this report."
            )
            is ReportCard.RecompositionCounts -> Pair(
                "Recomposition Counts report (${card.composableCount} composables)",
                "The recomposition bar chart and count measurements will not appear in the final PDF.\n\n" +
                        "The static analysis findings will remain."
            )
            is ReportCard.OverdrawCapture -> Pair(
                "Overdraw Capture for '${card.composableName}' (${card.capturedAt})",
                "The overdraw screenshot, pixel distribution, HWUI layer data, and correlated\n" +
                        "static overdraw findings for this capture will not appear in the final PDF."
            )
        }

        val choice = Messages.showOkCancelDialog(
            project,
            "Remove this report from the final PDF?\n\n" +
                    "Report: $typeDesc\n\n" +
                    "Effect:\n$consequence\n\n" +
                    "This only removes it from the session — it does not delete any files or modify your code.",
            "Remove report",
            "Remove",
            "Keep",
            Messages.getWarningIcon()
        )
        if (choice != Messages.OK) return

        // ── Apply the removal to the state service ────────────────────────────────
        when (card) {
            is ReportCard.StaticRecompositionAnalysis -> state.removeStaticRecompositionReport(card.index)
            is ReportCard.OverdrawRiskAnalysis        -> state.removeOverdrawRiskReport(card.index)
            is ReportCard.StaticAnalysis              -> state.clearStaticReport()
            is ReportCard.RecompositionCounts         -> state.clearRecompositionCounts()
            is ReportCard.OverdrawCapture             -> state.removeOverdrawCaptureReport(card.index)
        }

        // Rebuild card list from updated state — overdraw indices may have shifted
        rebuildCards()
    }

    // ── Helpers ───────────────────────────────────────────────────────────────────────

    private fun buildTag(text: String, bg: Color): JLabel {
        return JLabel(text).apply {
            font = Font("Segoe UI", Font.BOLD, 10)
            foreground = FG_PRIMARY
            background = bg
            isOpaque = false
            border = EmptyBorder(2, 7, 2, 7)
            // Custom paint for rounded tag background
            val lbl = this
            object : JPanel() {}.also { }
            // Paint via a wrapper
        }.let { label ->
            // Wrap in a custom painter
            object : JLabel(text) {
                override fun paintComponent(g: Graphics) {
                    val g2 = g as Graphics2D
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    g2.color = bg
                    g2.fillRoundRect(0, 0, width, height, 6, 6)
                    g2.color = FG_PRIMARY
                    g2.font = Font("Segoe UI", Font.BOLD, 10)
                    val fm = g2.fontMetrics
                    g2.drawString(text, (width - fm.stringWidth(text)) / 2, (height + fm.ascent - fm.descent) / 2)
                }
                override fun isOpaque() = false
            }.apply {
                preferredSize = Dimension(
                    label.getFontMetrics(Font("Segoe UI", Font.BOLD, 10)).stringWidth(text) + 14,
                    20
                )
                maximumSize = preferredSize
                alignmentX = Component.LEFT_ALIGNMENT
            }
        }
    }
}
