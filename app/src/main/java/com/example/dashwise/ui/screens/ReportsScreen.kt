package com.example.dashwise.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.dashwise.data.db.EarningsAdjustmentEntity
import com.example.dashwise.earnings.EarningsSummaryReport
import com.example.dashwise.intelligence.DaiInsightsSnapshot
import com.example.dashwise.model.DashWiseSettings
import com.example.dashwise.model.ReportDateRange
import com.example.dashwise.ui.components.MetricPill
import com.example.dashwise.ui.components.MidnightCard
import com.example.dashwise.ui.components.StatusPill
import com.example.ui.theme.DashCyan
import com.example.ui.theme.DashGreen
import com.example.ui.theme.DashOrange
import com.example.ui.theme.DashRed
import com.example.ui.theme.DashYellow
import androidx.compose.material3.Surface
import androidx.compose.ui.graphics.Color
import com.example.dashwise.ui.components.IosActionButton
import com.example.dashwise.ui.components.IosMetricRow
import com.example.dashwise.ui.components.IosRowCard
import com.example.dashwise.ui.components.IosSectionHeader
import com.example.dashwise.ui.components.iosSwitchColors
import com.example.ui.theme.IosActionSlate
import com.example.ui.theme.IosCardSurface
import com.example.ui.theme.IosRowBorder
import com.example.ui.theme.IosSegmentedTrack
import com.example.ui.theme.MidnightBackground
import com.example.ui.theme.MidnightCard
import com.example.ui.theme.MidnightCardElevated
import com.example.ui.theme.MidnightOutline
import com.example.ui.theme.MidnightTextPrimary
import com.example.ui.theme.MidnightTextSecondary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ReportsScreen(
    selectedRange: ReportDateRange,
    report: EarningsSummaryReport,
    todaySummary: EarningsSummaryReport,
    adjustments: List<EarningsAdjustmentEntity>,
    daiInsights: DaiInsightsSnapshot,
    settings: DashWiseSettings,
    onSelectDateRange: (ReportDateRange) -> Unit,
    onSetCustomDaysBack: (Int) -> Unit,
    onAddManualAdjustment: (Double, String?, String) -> Unit,
    onDeleteAdjustment: (String) -> Unit,
    onExportCsv: () -> Unit,
    onEraseTodayTotals: () -> Unit,
    onEraseLiveOrderHistory: () -> Unit,
    onClearOrderCards: () -> Unit = {},
    onUpdateSettings: ((DashWiseSettings) -> DashWiseSettings) -> Unit
) {
    var activeSubTab by remember { mutableIntStateOf(0) } // 0 = Financial Ledger, 1 = DAI Intelligence
    var showAdjustmentDialog by remember { mutableStateOf(false) }
    var showCustomRangeDialog by remember { mutableStateOf(false) }
    var showEraseTodayDialog by remember { mutableStateOf(false) }
    var showEraseAllDialog by remember { mutableStateOf(false) }

    var adjAmount by remember { mutableStateOf("") }
    var adjMerchant by remember { mutableStateOf("") }
    var adjReason by remember { mutableStateOf("") }
    var customDaysInput by remember { mutableStateOf("14") }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MidnightBackground)
            .testTag("reports_screen_list"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Sub-tab switcher: Financial Ledger vs DashWise Adaptive Intelligence (DAI)
        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = IosSegmentedTrack,
                border = BorderStroke(1.dp, IosRowBorder)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Button(
                        onClick = { activeSubTab = 0 },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("subtab_ledger"),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (activeSubTab == 0) IosActionSlate else Color.Transparent,
                            contentColor = if (activeSubTab == 0) DashGreen else MidnightTextSecondary
                        ),
                        elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp)
                    ) {
                        Icon(Icons.Filled.ReceiptLong, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Financial Ledger", fontWeight = if (activeSubTab == 0) FontWeight.Bold else FontWeight.Medium, textAlign = TextAlign.Center, maxLines = 2)
                    }
                    Button(
                        onClick = { activeSubTab = 1 },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("subtab_dai"),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (activeSubTab == 1) IosActionSlate else Color.Transparent,
                            contentColor = if (activeSubTab == 1) DashCyan else MidnightTextSecondary
                        ),
                        elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp)
                    ) {
                        Icon(Icons.Filled.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Adaptive AI (DAI)", fontWeight = if (activeSubTab == 1) FontWeight.Bold else FontWeight.Medium, textAlign = TextAlign.Center, maxLines = 2)
                    }
                }
            }
        }

        if (activeSubTab == 0) {
            // Date Range Selector
            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(ReportDateRange.entries) { range ->
                        val isSelected = selectedRange == range
                        FilterChip(
                            selected = isSelected,
                            onClick = {
                                if (range == ReportDateRange.CUSTOM) showCustomRangeDialog = true
                                else onSelectDateRange(range)
                            },
                            label = { Text(range.label) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = DashGreen.copy(alpha = 0.2f),
                                selectedLabelColor = DashGreen,
                                containerColor = MidnightCard,
                                labelColor = MidnightTextSecondary
                            )
                        )
                    }
                }
            }

            // Gross vs Estimated Expenses vs Estimated Net stacked hero cards
            item {
                Column(
                    modifier = Modifier.fillMaxWidth().testTag("reports_summary_card"),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    IosRowCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Gross Earnings", style = MaterialTheme.typography.bodyMedium, color = MidnightTextSecondary)
                                StatusPill(text = selectedRange.label, color = DashCyan)
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = String.format(Locale.US, "$%.2f", report.grossEarnings),
                                style = MaterialTheme.typography.displayMedium,
                                color = MidnightTextPrimary,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    IosRowCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 16.dp)) {
                            Text("Est. Net Earnings", style = MaterialTheme.typography.bodyMedium, color = MidnightTextSecondary)
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = String.format(Locale.US, "$%.2f", report.estimatedNetEarnings),
                                style = MaterialTheme.typography.displayMedium,
                                color = DashGreen,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    IosMetricRow("Verified Final", String.format(Locale.US, "$%.2f", report.verifiedFinalEarnings), valueColor = DashGreen)
                    IosMetricRow("Est. Expenses", String.format(Locale.US, "-$%.2f", report.estimatedVehicleExpenses), valueColor = DashOrange)
                    IosMetricRow("Total Miles", String.format(Locale.US, "%.1f mi", report.totalMileage))
                    IosMetricRow("Avg $/Mile", String.format(Locale.US, "$%.2f", report.averageDollarsPerMile))
                    IosMetricRow("Actual $/Hr", String.format(Locale.US, "$%.2f", report.actualHourlyEarnings), valueColor = DashGreen)
                    IosMetricRow("Completed", "${report.completedDeliveries}", valueColor = DashGreen)
                    IosMetricRow("Avg Payout", String.format(Locale.US, "$%.2f", report.averagePayout))
                    IosMetricRow("Extra Tips", String.format(Locale.US, "$%.2f", report.additionalTipsTotal), valueColor = DashYellow)
                    IosMetricRow("Accepted / Declined", "${report.acceptedOrders} / ${report.declinedOrders}")
                    IosMetricRow("Canceled / Unverified", "${report.canceledOrders} / ${report.unverifiedOutcomes}")
                }
            }

            // Full-width slate action pills matching 5-reports reference
            item {
                Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosActionButton(
                        text = "Manual Entry",
                        onClick = {
                            adjAmount = ""
                            adjMerchant = ""
                            adjReason = ""
                            showAdjustmentDialog = true
                        },
                        containerColor = IosActionSlate,
                        contentColor = DashGreen,
                        leadingIcon = Icons.Filled.Add,
                        modifier = Modifier.testTag("btn_add_adjustment")
                    )
                    IosActionButton(
                        text = "Export CSV",
                        onClick = onExportCsv,
                        containerColor = IosActionSlate,
                        contentColor = MidnightTextPrimary,
                        leadingIcon = Icons.Filled.FileDownload,
                        modifier = Modifier.testTag("btn_export_csv")
                    )
                    IosActionButton(
                        text = "Erase Day Totals",
                        onClick = { showEraseTodayDialog = true },
                        containerColor = IosActionSlate,
                        contentColor = DashOrange,
                        leadingIcon = Icons.Filled.DeleteSweep,
                        modifier = Modifier.testTag("btn_reports_erase_today")
                    )
                    IosActionButton(
                        text = "Clear Order Cards",
                        onClick = { showEraseAllDialog = true },
                        containerColor = IosActionSlate,
                        contentColor = MidnightTextSecondary,
                        leadingIcon = Icons.Filled.Delete,
                        modifier = Modifier.testTag("btn_reports_erase_all")
                    )
                }
            }

            // Separate Manual Earnings Adjustment Ledger
            item {
                IosSectionHeader(text = "Manual Adjustment Ledger (${adjustments.size})")
            }

            if (adjustments.isEmpty()) {
                item {
                    MidnightCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "No manual earnings adjustments recorded. Manual adjustments are kept separate from captured orders and never overwrite original order data.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MidnightTextSecondary,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            } else {
                items(adjustments, key = { it.id }) { adj ->
                    val fmt = SimpleDateFormat("MMM d, yyyy", Locale.US)
                    MidnightCard(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = adj.merchantName ?: "Manual Earnings Entry",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MidnightTextPrimary
                                )
                                Text(
                                    text = "${adj.reason} • ${fmt.format(Date(adj.dateEpochMillis))}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MidnightTextSecondary
                                )
                                if (adj.reconciledOfferId != null) {
                                    Text(
                                        text = "Reconciled to captured order (no double-count)",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = DashCyan
                                    )
                                }
                            }
                            Text(
                                text = String.format(Locale.US, "%s$%.2f", if (adj.amount >= 0) "+" else "", adj.amount),
                                style = MaterialTheme.typography.titleMedium,
                                color = if (adj.amount >= 0) DashGreen else DashRed,
                                fontWeight = FontWeight.Bold
                            )
                            IconButton(onClick = { onDeleteAdjustment(adj.id) }) {
                                Icon(Icons.Filled.Delete, contentDescription = "Delete adjustment", tint = DashRed, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        } else {
            // DASHWISE ADAPTIVE INTELLIGENCE (DAI) TAB
            item {
                MidnightCard(
                    modifier = Modifier.fillMaxWidth(),
                    borderColor = DashCyan.copy(alpha = 0.45f)
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "DASHWISE ADAPTIVE INTELLIGENCE",
                                style = MaterialTheme.typography.labelMedium,
                                color = DashCyan,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            StatusPill(
                                text = if (settings.daiAdaptiveRatingEnabled && daiInsights.adaptiveRatingEligible) "ADAPTIVE ON" else "OBSERVATION",
                                color = if (settings.daiAdaptiveRatingEnabled && daiInsights.adaptiveRatingEligible) DashGreen else DashYellow
                            )
                        }
                        Text(
                            text = "100% local on-device learning from real completed orders. Verified observations: ${daiInsights.totalVerifiedObservations}/${daiInsights.minObservationsForAdaptive} required for Adaptive Rating.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MidnightTextSecondary
                        )

                        DaiToggleRow(
                            title = "Observation Mode (Merchant Stopwatch)",
                            subtitle = "Automatically learns merchant wait times & actual hourly rates without changing rules",
                            checked = settings.daiObservationEnabled,
                            enabled = true,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(daiObservationEnabled = v) } }
                        )
                        DaiToggleRow(
                            title = "Adaptive Smart Rating Mode",
                            subtitle = if (daiInsights.adaptiveRatingEligible) {
                                "Adjusts expected duration from historical bias (never overrides hard limits)"
                            } else {
                                "Unlocks automatically after ${daiInsights.minObservationsForAdaptive} verified completed orders"
                            },
                            checked = settings.daiAdaptiveRatingEnabled && daiInsights.adaptiveRatingEligible,
                            enabled = daiInsights.adaptiveRatingEligible,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(daiAdaptiveRatingEnabled = v) } }
                        )
                        DaiToggleRow(
                            title = "Strategy Recommendations",
                            subtitle = "Show sample-size & confidence-backed insights (never fabricates predictions)",
                            checked = settings.daiPredictiveInsightsEnabled,
                            enabled = true,
                            onCheckedChange = { v -> onUpdateSettings { it.copy(daiPredictiveInsightsEnabled = v) } }
                        )
                    }
                }
            }

            // Daily & Weekly Goal Tracking
            item {
                MidnightCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("GOAL TRACKING", style = MaterialTheme.typography.labelMedium, color = DashGreen)
                        val dailyPct = (todaySummary.grossEarnings / settings.dailyEarningsGoal.coerceAtLeast(1.0)).toFloat().coerceIn(0f, 1f)
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Daily Goal", style = MaterialTheme.typography.bodyMedium, color = MidnightTextPrimary)
                            Text(
                                String.format(Locale.US, "$%.2f / $%.0f", todaySummary.grossEarnings, settings.dailyEarningsGoal),
                                style = MaterialTheme.typography.labelMedium,
                                color = DashGreen
                            )
                        }
                        LinearProgressIndicator(
                            progress = { dailyPct },
                            modifier = Modifier.fillMaxWidth().height(8.dp),
                            color = DashGreen,
                            trackColor = MidnightCardElevated
                        )
                    }
                }
            }

            // Expected vs Actual Hourly & Efficiency
            item {
                MidnightCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("PERFORMANCE & EFFICIENCY", style = MaterialTheme.typography.labelMedium, color = MidnightTextSecondary)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MetricPill("Expected $/Hr", String.format(Locale.US, "$%.2f", daiInsights.expectedOverallHourly), modifier = Modifier.weight(1f))
                            MetricPill("Actual $/Hr", String.format(Locale.US, "$%.2f", daiInsights.actualOverallHourly), DashGreen, modifier = Modifier.weight(1f))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MetricPill("Delivery $/Hr", String.format(Locale.US, "$%.2f", daiInsights.deliveryEfficiencyHourly), modifier = Modifier.weight(1f))
                            MetricPill("Shopping $/Hr", String.format(Locale.US, "$%.2f", daiInsights.shoppingEfficiencyHourly), DashCyan, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }

            // Evidence-Backed Recommendations
            item {
                Text("STRATEGY RECOMMENDATIONS", style = MaterialTheme.typography.labelMedium, color = MidnightTextSecondary)
            }
            if (daiInsights.recommendations.isEmpty()) {
                item {
                    MidnightCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = if (!settings.daiPredictiveInsightsEnabled) {
                                "Predictive insights are turned off."
                            } else {
                                "Insufficient verified history (${daiInsights.totalVerifiedObservations}/${daiInsights.minObservationsForAdaptive} orders). DashWise will not fabricate demand predictions until real observations are recorded."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MidnightTextSecondary,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            } else {
                items(daiInsights.recommendations) { rec ->
                    MidnightCard(modifier = Modifier.fillMaxWidth(), borderColor = DashCyan.copy(alpha = 0.35f)) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(rec.title, style = MaterialTheme.typography.titleSmall, color = MidnightTextPrimary, modifier = Modifier.weight(1f))
                                StatusPill(text = "n=${rec.sampleCount} • ${rec.confidencePercent}%", color = DashCyan)
                            }
                            Text(rec.detail, style = MaterialTheme.typography.bodySmall, color = MidnightTextSecondary)
                        }
                    }
                }
            }

            // Merchant Profitability Rankings
            if (daiInsights.merchantRankings.isNotEmpty()) {
                item {
                    Text("MERCHANT PROFITABILITY RANKING", style = MaterialTheme.typography.labelMedium, color = MidnightTextSecondary)
                }
                items(daiInsights.merchantRankings, key = { it.merchantLocationId }) { stat ->
                    MidnightCard(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("#${stat.profitabilityRank} ${stat.merchantName}", style = MaterialTheme.typography.titleSmall, color = MidnightTextPrimary)
                                Text(
                                    text = String.format(
                                        Locale.US,
                                        "Avg wait %.1f min • n=%d • %d%% conf",
                                        stat.averageWaitMinutes,
                                        stat.sampleCount,
                                        (stat.confidence * 100).toInt()
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MidnightTextSecondary
                                )
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(
                                    text = String.format(Locale.US, "$%.2f/hr", stat.actualHourly),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = DashGreen,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = String.format(Locale.US, "est $%.2f/hr", stat.expectedHourly),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MidnightTextSecondary
                                )
                            }
                        }
                    }
                }
            }

            // Best Time Windows
            if (daiInsights.bestTimeWindows.isNotEmpty()) {
                item {
                    Text("BEST PERFORMING TIME WINDOWS", style = MaterialTheme.typography.labelMedium, color = MidnightTextSecondary)
                }
                items(daiInsights.bestTimeWindows) { win ->
                    MidnightCard(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(win.label, style = MaterialTheme.typography.titleSmall, color = MidnightTextPrimary)
                                Text("${win.sampleCount} orders • avg $${String.format(Locale.US, "%.2f", win.averagePayout)}", style = MaterialTheme.typography.bodySmall, color = MidnightTextSecondary)
                            }
                            Text(String.format(Locale.US, "$%.2f/hr", win.actualHourly), style = MaterialTheme.typography.titleMedium, color = DashGreen, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        item { Spacer(modifier = Modifier.height(16.dp)) }
    }

    if (showAdjustmentDialog) {
        AlertDialog(
            onDismissRequest = { showAdjustmentDialog = false },
            containerColor = MidnightCard,
            title = { Text("Manual Earnings Entry", color = MidnightTextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = adjAmount,
                        onValueChange = { adjAmount = it },
                        label = { Text("Amount ($ e.g. 14.50 or -2.00)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = adjMerchant,
                        onValueChange = { adjMerchant = it },
                        label = { Text("Merchant (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = adjReason,
                        onValueChange = { adjReason = it },
                        label = { Text("Reason (e.g. Unrecognized offer / Promo)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        adjAmount.toDoubleOrNull()?.let { amt ->
                            onAddManualAdjustment(amt, adjMerchant.ifBlank { null }, adjReason.ifBlank { "Manual earnings adjustment" })
                            showAdjustmentDialog = false
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = DashGreen, contentColor = MidnightBackground)
                ) { Text("Save Entry") }
            },
            dismissButton = {
                TextButton(onClick = { showAdjustmentDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showCustomRangeDialog) {
        AlertDialog(
            onDismissRequest = { showCustomRangeDialog = false },
            containerColor = MidnightCard,
            title = { Text("Custom Date Range", color = MidnightTextPrimary) },
            text = {
                OutlinedTextField(
                    value = customDaysInput,
                    onValueChange = { customDaysInput = it },
                    label = { Text("Past N days (e.g. 14, 30, 90)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val days = customDaysInput.toIntOrNull()?.coerceIn(1, 365) ?: 14
                        onSetCustomDaysBack(days)
                        showCustomRangeDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = DashGreen, contentColor = MidnightBackground)
                ) { Text("Apply") }
            },
            dismissButton = {
                TextButton(onClick = { showCustomRangeDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showEraseTodayDialog) {
        AlertDialog(
            onDismissRequest = { showEraseTodayDialog = false },
            containerColor = MidnightCard,
            title = { Text("Erase Today's Totals?", color = MidnightTextPrimary) },
            text = {
                Text(
                    "Permanently delete today's live orders and manual earnings adjustments to reset today's totals to $0.00? Earlier days, rule profiles, and settings remain intact.",
                    color = MidnightTextSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onEraseTodayTotals()
                        showEraseTodayDialog = false
                    },
                    modifier = Modifier.testTag("confirm_reports_erase_today"),
                    colors = ButtonDefaults.buttonColors(containerColor = DashOrange, contentColor = MidnightBackground)
                ) { Text("Erase Today", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { showEraseTodayDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showEraseAllDialog) {
        AlertDialog(
            onDismissRequest = { showEraseAllDialog = false },
            containerColor = MidnightCard,
            title = { Text("Clear Order Cards or Delete Tax Data", color = MidnightTextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Clearing order cards removes them from History & Offers while keeping ALL earnings, mileage, tips, adjustments, Reports, CSV exports, and backups intact for taxes.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MidnightTextSecondary
                    )
                    Button(
                        onClick = {
                            onClearOrderCards()
                            showEraseAllDialog = false
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("confirm_reports_clear_cards"),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = DashGreen, contentColor = MidnightBackground)
                    ) {
                        Text(
                            "Clear Order Cards Only (Keep Tax History)",
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center,
                            maxLines = 2
                        )
                    }
                    Text(
                        "Only use the option below to permanently wipe ALL financial totals (a safety backup is saved automatically first).",
                        style = MaterialTheme.typography.labelSmall,
                        color = DashRed.copy(alpha = 0.9f)
                    )
                    OutlinedButton(
                        onClick = {
                            onEraseLiveOrderHistory()
                            showEraseAllDialog = false
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("confirm_reports_erase_all"),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, DashRed.copy(alpha = 0.7f))
                    ) {
                        Text(
                            "Permanently Wipe All Orders (Save Safety Backup)",
                            color = DashRed,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center,
                            maxLines = 2
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showEraseAllDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun DaiToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .clickable(enabled = enabled) { onCheckedChange(!checked) }
                .padding(end = 10.dp, top = 4.dp, bottom = 4.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = if (enabled) MidnightTextPrimary else MidnightTextSecondary)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MidnightTextSecondary)
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
            colors = iosSwitchColors(checkedTrackColor = DashGreen)
        )
    }
}
