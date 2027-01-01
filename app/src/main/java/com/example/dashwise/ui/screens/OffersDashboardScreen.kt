package com.example.dashwise.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.LocalShipping
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.dashwise.data.db.DeliveryStopEntity
import com.example.dashwise.data.db.OfferEntity
import com.example.dashwise.data.db.RuleProfileEntity
import com.example.dashwise.earnings.EarningsSummaryReport
import com.example.dashwise.lifecycle.CompletionEvidenceKind
import com.example.dashwise.model.AutomationMode
import com.example.dashwise.model.DashWiseSettings
import com.example.dashwise.model.DeliveryPlatform
import com.example.dashwise.model.DeliveryWorkflowType
import com.example.dashwise.model.OfferStatus
import com.example.dashwise.model.StopStatus
import com.example.dashwise.ui.components.CompactOfferRow
import com.example.dashwise.ui.components.MetricPill
import com.example.dashwise.ui.components.MidnightCard
import com.example.dashwise.ui.components.SmartRatingBadge
import com.example.dashwise.ui.components.StatusPill
import com.example.ui.theme.DashCyan
import com.example.ui.theme.DashGreen
import com.example.ui.theme.DashOrange
import com.example.ui.theme.DashRed
import com.example.ui.theme.DashYellow
import com.example.ui.theme.MidnightBackground
import com.example.ui.theme.MidnightCard
import com.example.ui.theme.MidnightCardElevated
import com.example.ui.theme.MidnightOutline
import com.example.ui.theme.MidnightTextPrimary
import com.example.ui.theme.MidnightTextSecondary
import com.example.ui.theme.offerStatusColor
import com.example.ui.theme.ratingColor
import java.util.Locale

import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import com.example.dashwise.rating.SmartRatingResult
import com.example.dashwise.ui.components.OfferProfitabilityBreakdownSection
import com.example.dashwise.ui.components.decisionBadgeColor

@Composable
fun OffersDashboardScreen(
    todaySummary: EarningsSummaryReport,
    settings: DashWiseSettings,
    selectedProfile: RuleProfileEntity,
    activeSession: OfferEntity?,
    activeStops: List<DeliveryStopEntity>,
    recentOffers: List<OfferEntity>,
    isScanningOcr: Boolean,
    evaluateBreakdown: (OfferEntity) -> SmartRatingResult,
    onTogglePause: () -> Unit,
    onScanOfferScreenshot: () -> Unit,
    onEraseTodayTotals: () -> Unit,
    onAdvanceDeliveryStatus: (OfferStatus) -> Unit,
    onVerifyStopCompleted: (String, CompletionEvidenceKind, Boolean, Boolean, Boolean, Boolean) -> Unit,
    onCancelStop: (String) -> Unit,
    onResetStaleDelivery: () -> Unit,
    onMergeIntoActiveStack: (String) -> Unit = {},
    onConfirmManualAccept: (String) -> Unit = {},
    onPauseCompanionPlatform: (DeliveryPlatform, String) -> Unit = { _, _ -> },
    onRestoreBackup: (() -> Unit)? = null,
    onOfferClick: (OfferEntity) -> Unit
) {
    val latestOffer = recentOffers.firstOrNull()
    var showEraseTodayDialog by remember { mutableStateOf(false) }
    var dismissedRestoreHint by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MidnightBackground)
            .testTag("offers_dashboard_list"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Today's Financial Hero Card
        item {
            TodayEarningsHeroCard(
                summary = todaySummary,
                onRequestEraseToday = { showEraseTodayDialog = true }
            )
        }

        // 2. Automation Status & Profile Strip with Quick Pause
        item {
            AutomationStatusCard(
                mode = settings.effectiveAutomationMode,
                profileName = selectedProfile.name,
                useCustomRules = selectedProfile.customRatingBalanceEnabled,
                autoAcceptEnabled = selectedProfile.autoAcceptEnabled,
                autoDeclineEnabled = selectedProfile.autoDeclineEnabled,
                isPaused = settings.isPaused,
                onTogglePause = onTogglePause
            )
        }

        // 2b. Fresh-install 1-tap Restore Backup hint
        if (onRestoreBackup != null &&
            !dismissedRestoreHint &&
            recentOffers.isEmpty() &&
            activeSession == null &&
            todaySummary.grossEarnings == 0.0
        ) {
            item {
                MidnightCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("restore_backup_prompt_card"),
                    borderColor = DashCyan.copy(alpha = 0.45f)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "RESTORE PREVIOUS DATA",
                            style = MaterialTheme.typography.labelMedium,
                            color = DashCyan
                        )
                        Text(
                            text = "Installed a fresh build? Restore your saved rules, profiles, settings, and earnings from Downloads/DashWise/dashwise_auto_backup.json.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MidnightTextSecondary
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = onRestoreBackup,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("btn_offers_restore_backup"),
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = DashCyan,
                                    contentColor = MidnightBackground
                                )
                            ) {
                                Text("Restore Backup", fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 2)
                            }
                            OutlinedButton(
                                onClick = { dismissedRestoreHint = true },
                                modifier = Modifier.heightIn(min = 48.dp),
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                border = BorderStroke(1.dp, MidnightOutline)
                            ) {
                                Text("Dismiss", color = MidnightTextSecondary, textAlign = TextAlign.Center, maxLines = 2)
                            }
                        }
                    }
                }
            }
        }

        // 3. Quick On-Device OCR Capture Action
        item {
            Button(
                onClick = onScanOfferScreenshot,
                enabled = !isScanningOcr,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 50.dp)
                    .testTag("scan_ocr_offer_button"),
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = DashGreen,
                    contentColor = MidnightBackground
                )
            ) {
                if (isScanningOcr) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = MidnightBackground,
                        strokeWidth = 2.dp
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.DocumentScanner,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (isScanningOcr) "Scanning OCR..." else "Scan Offer Screenshot (OCR)",
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    maxLines = 2
                )
            }
        }

        // 4. Active Delivery Progress Card (with individual stacked stops & merchant wait stopwatch)
        if (activeSession != null) {
            item {
                ActiveDeliveryCard(
                    session = activeSession,
                    stops = activeStops,
                    onAdvanceStatus = onAdvanceDeliveryStatus,
                    onVerifyStop = onVerifyStopCompleted,
                    onCancelStop = onCancelStop,
                    onResetStale = onResetStaleDelivery,
                    onPauseCompanionPlatform = { onPauseCompanionPlatform(activeSession.platform, activeSession.id) },
                    onClick = { onOfferClick(activeSession) }
                )
            }
        }

        // 5. Latest Incoming Offer Large Card
        item {
            Text(
                text = "LATEST OFFER",
                style = MaterialTheme.typography.labelMedium,
                color = MidnightTextSecondary,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        item {
            if (latestOffer != null) {
                val breakdown = remember(latestOffer, selectedProfile) {
                    evaluateBreakdown(latestOffer)
                }
                val canMergeIntoActive = activeSession != null &&
                    latestOffer.id != activeSession.id &&
                    latestOffer.platform == activeSession.platform &&
                    latestOffer.parentSessionId == null &&
                    latestOffer.status in setOf(OfferStatus.OFFER_RECEIVED, OfferStatus.OFFER_VERIFIED, OfferStatus.NEEDS_REVIEW)
                val canConfirmManualAccept = latestOffer.platform != DeliveryPlatform.SHIPT &&
                    latestOffer.id != activeSession?.id &&
                    !latestOffer.status.isActiveDelivery() &&
                    !latestOffer.status.isCompletedOrReconciled() &&
                    latestOffer.status != OfferStatus.CANCELED
                LatestOfferLargeCard(
                    offer = latestOffer,
                    breakdown = breakdown,
                    autoAcceptMinScore = selectedProfile.autoAcceptMinScore,
                    autoDeclineBelowScore = selectedProfile.autoDeclineBelowScore,
                    canMergeIntoActiveStack = canMergeIntoActive,
                    onMergeIntoActiveStack = { onMergeIntoActiveStack(latestOffer.id) },
                    canConfirmManualAccept = canConfirmManualAccept,
                    onConfirmManualAccept = { onConfirmManualAccept(latestOffer.id) },
                    onClick = { onOfferClick(latestOffer) }
                )
            } else {
                MidnightCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            imageVector = Icons.Filled.DocumentScanner,
                            contentDescription = null,
                            tint = DashGreen,
                            modifier = Modifier.size(34.dp)
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "Ready to evaluate offers",
                            style = MaterialTheme.typography.titleMedium,
                            color = MidnightTextPrimary
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Live DoorDash and Shipt offers appear automatically when capture is enabled, or tap Scan Offer Screenshot above.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MidnightTextSecondary
                        )
                    }
                }
            }
        }

        // 6. Recent Offers Compact List
        if (recentOffers.size > 1) {
            item {
                Text(
                    text = "RECENT OFFERS",
                    style = MaterialTheme.typography.labelMedium,
                    color = MidnightTextSecondary,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            items(recentOffers.drop(1).take(12), key = { it.id }) { offer ->
                CompactOfferRow(
                    offer = offer,
                    onClick = { onOfferClick(offer) }
                )
            }
        }

        item { Spacer(modifier = Modifier.height(16.dp)) }
    }

    if (showEraseTodayDialog) {
        AlertDialog(
            onDismissRequest = { showEraseTodayDialog = false },
            containerColor = MidnightCard,
            title = { Text("Erase Today's Totals?", color = MidnightTextPrimary) },
            text = {
                Text(
                    "This permanently erases all orders and earnings adjustments recorded today, resetting today's totals to $0.00. Earlier days, saved rule profiles, and settings will stay intact.",
                    color = MidnightTextSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onEraseTodayTotals()
                        showEraseTodayDialog = false
                    },
                    modifier = Modifier.testTag("confirm_erase_today_dashboard"),
                    colors = ButtonDefaults.buttonColors(containerColor = DashRed, contentColor = MidnightBackground)
                ) { Text("Erase Today", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { showEraseTodayDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun TodayEarningsHeroCard(
    summary: EarningsSummaryReport,
    onRequestEraseToday: () -> Unit
) {
    val hours = summary.activeWorkingMinutes / 60
    val mins = summary.activeWorkingMinutes % 60
    val activeTimeText = if (hours > 0) "${hours}h ${mins}m" else "${mins}m"

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("today_earnings_card"),
        shape = RoundedCornerShape(22.dp),
        color = MidnightCard,
        border = BorderStroke(1.dp, DashGreen.copy(alpha = 0.28f))
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            DashGreen.copy(alpha = 0.11f),
                            MidnightCard
                        )
                    )
                )
                .padding(18.dp)
        ) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "TODAY'S EARNINGS",
                        style = MaterialTheme.typography.labelMedium,
                        color = MidnightTextSecondary,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        StatusPill(
                            text = String.format(Locale.US, "Net ~$%.2f", summary.estimatedNetEarnings),
                            color = DashGreen
                        )
                        IconButton(
                            onClick = onRequestEraseToday,
                            modifier = Modifier.testTag("btn_reset_today_totals")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.DeleteSweep,
                                contentDescription = stringResource(R.string.desc_reset_day_totals),
                                tint = MidnightTextSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = String.format(Locale.US, "$%.2f", summary.grossEarnings),
                    style = MaterialTheme.typography.displayLarge,
                    color = MidnightTextPrimary,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(14.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MetricPill(
                        label = "Actual / Hr",
                        value = String.format(Locale.US, "$%.2f", summary.actualHourlyEarnings),
                        valueColor = DashGreen,
                        modifier = Modifier.weight(1f)
                    )
                    MetricPill(
                        label = "Deliveries",
                        value = "${summary.completedDeliveries}",
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MetricPill(
                        label = "Earnings / Mi",
                        value = String.format(Locale.US, "$%.2f", summary.averageDollarsPerMile),
                        modifier = Modifier.weight(1f)
                    )
                    MetricPill(
                        label = "Active Time",
                        value = activeTimeText,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun AutomationStatusCard(
    mode: AutomationMode,
    profileName: String,
    useCustomRules: Boolean,
    autoAcceptEnabled: Boolean,
    autoDeclineEnabled: Boolean,
    isPaused: Boolean,
    onTogglePause: () -> Unit
) {
    val accent = when (mode) {
        AutomationMode.FULL_AUTOMATION -> DashGreen
        AutomationMode.AUTO_ACCEPT -> DashCyan
        AutomationMode.AUTO_DECLINE -> DashOrange
        AutomationMode.MONITORING_ONLY -> DashYellow
        AutomationMode.PAUSED -> DashRed
    }
    val activeActionsText = when (mode) {
        AutomationMode.PAUSED -> "Paused"
        AutomationMode.MONITORING_ONLY -> "Monitor Only"
        AutomationMode.AUTO_ACCEPT -> if (autoAcceptEnabled) "Accept ON" else "Accept Off in Profile"
        AutomationMode.AUTO_DECLINE -> if (autoDeclineEnabled) "Decline ON" else "Decline Off in Profile"
        AutomationMode.FULL_AUTOMATION -> when {
            autoAcceptEnabled && autoDeclineEnabled -> "Accept & Decline ON"
            autoAcceptEnabled -> "Accept ON"
            autoDeclineEnabled -> "Decline ON"
            else -> "Auto Off in Profile"
        }
    }

    MidnightCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("automation_status_card"),
        borderColor = accent.copy(alpha = 0.4f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(12.dp)
                    .clip(CircleShape)
                    .background(accent)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = mode.label,
                    style = MaterialTheme.typography.titleMedium,
                    color = accent,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "$profileName • $activeActionsText • ${if (useCustomRules) "Custom" else "Smart"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MidnightTextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Button(
                onClick = onTogglePause,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("quick_pause_button"),
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isPaused) DashGreen else MidnightCardElevated,
                    contentColor = if (isPaused) MidnightBackground else MidnightTextPrimary
                )
            ) {
                Icon(
                    imageVector = if (isPaused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                    contentDescription = if (isPaused) "Resume automation" else "Pause automation",
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(if (isPaused) "Resume" else "Pause", fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, maxLines = 2)
            }
        }
    }
}

@Composable
private fun ActiveDeliveryCard(
    session: OfferEntity,
    stops: List<DeliveryStopEntity>,
    onAdvanceStatus: (OfferStatus) -> Unit,
    onVerifyStop: (String, CompletionEvidenceKind, Boolean, Boolean, Boolean, Boolean) -> Unit,
    onCancelStop: (String) -> Unit,
    onResetStale: () -> Unit,
    onPauseCompanionPlatform: () -> Unit = {},
    onClick: () -> Unit
) {
    val deliveredCount = stops.count { it.status == StopStatus.DELIVERED }
    val totalStops = stops.size.coerceAtLeast(1)

    MidnightCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("active_delivery_card"),
        borderColor = DashGreen.copy(alpha = 0.65f),
        onClick = onClick
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Filled.LocalShipping,
                        contentDescription = null,
                        tint = DashGreen,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (totalStops > 1) "ACTIVE STACK ($deliveredCount/$totalStops)" else "ACTIVE DELIVERY",
                        style = MaterialTheme.typography.labelMedium,
                        color = DashGreen,
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                StatusPill(text = session.status.label, color = DashGreen)
            }

            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = session.merchantName,
                        style = MaterialTheme.typography.titleLarge,
                        color = MidnightTextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = String.format(
                            Locale.US,
                            "$%.2f • %.1f mi • %s",
                            session.effectivePayout,
                            session.effectiveMileage,
                            session.workflowType.label
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MidnightTextSecondary
                    )
                }
                if (session.arrivedAtMerchantAt != null && session.pickedUpAt == null) {
                    Spacer(modifier = Modifier.width(8.dp))
                    StatusPill(text = "WAIT TIMER ON", color = DashYellow)
                } else if (session.merchantWaitSeconds != null) {
                    Spacer(modifier = Modifier.width(8.dp))
                    StatusPill(text = "Wait ${session.merchantWaitSeconds / 60}m", color = DashCyan)
                }
            }

            // Lifecycle progression buttons
            Spacer(modifier = Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (session.arrivedAtMerchantAt == null) {
                    OutlinedButton(
                        onClick = { onAdvanceStatus(OfferStatus.ARRIVED_AT_MERCHANT) },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("btn_arrived_merchant"),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        border = BorderStroke(1.dp, DashYellow)
                    ) {
                        Icon(Icons.Filled.Timer, contentDescription = null, tint = DashYellow, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Arrived Store", color = DashYellow, textAlign = TextAlign.Center, maxLines = 2)
                    }
                } else if (session.pickedUpAt == null) {
                    Button(
                        onClick = { onAdvanceStatus(OfferStatus.PICKUP_COMPLETED) },
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("btn_pickup_verified"),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = DashCyan, contentColor = MidnightBackground)
                    ) {
                        Icon(Icons.Filled.CheckCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Pickup Verified", fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 2)
                    }
                }

                OutlinedButton(
                    onClick = onResetStale,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("btn_reset_stale_delivery"),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    border = BorderStroke(1.dp, MidnightOutline)
                ) {
                    Icon(Icons.Filled.Refresh, contentDescription = "Reset stale delivery", tint = MidnightTextSecondary, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Reset", color = MidnightTextSecondary, textAlign = TextAlign.Center, maxLines = 2)
                }
            }

            val companionActionLabel: String? = when (session.platform) {
                DeliveryPlatform.DOORDASH -> "Remind: Pause Uber Driver"
                DeliveryPlatform.UBER_EATS -> "Remind: Pause DoorDash"
                DeliveryPlatform.SHIPT -> null
            }
            if (companionActionLabel != null) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onPauseCompanionPlatform,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("btn_pause_companion_platform"),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    border = BorderStroke(1.dp, DashOrange.copy(alpha = 0.7f))
                ) {
                    Icon(
                        imageVector = Icons.Filled.Pause,
                        contentDescription = companionActionLabel,
                        tint = DashOrange,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = companionActionLabel,
                        color = DashOrange,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        maxLines = 2
                    )
                }
            }

            // Individual customer stops
            if (stops.isNotEmpty()) {
                Spacer(modifier = Modifier.height(12.dp))
                HorizontalDivider(color = MidnightOutline)
                Spacer(modifier = Modifier.height(10.dp))
                if (totalStops > 1) {
                    Text(
                        text = "Deliver each order individually to complete stack ($deliveredCount/$totalStops)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MidnightTextSecondary,
                        modifier = Modifier.padding(bottom = 6.dp)
                    )
                }
                stops.forEach { stop ->
                    val stopColor = when (stop.status) {
                        StopStatus.DELIVERED -> DashGreen
                        StopStatus.IN_PROGRESS -> DashYellow
                        StopStatus.CANCELED -> DashRed
                        StopStatus.NEEDS_REVIEW -> DashOrange
                        StopStatus.PENDING -> MidnightTextSecondary
                    }
                    val isAddOnStop = stop.sourceOfferId != null && stop.sourceOfferId != session.id
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = MidnightCardElevated,
                        border = BorderStroke(1.dp, stopColor.copy(alpha = 0.25f))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = "${stop.customerLabel} • ${stop.merchantName}",
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MidnightTextPrimary,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        if (isAddOnStop) {
                                            StatusPill(text = "ADD-ON", color = DashCyan)
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = "${stop.workflowType.label} • ${stop.status.label}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = stopColor
                                    )
                                }
                                if (stop.status.isTerminal()) {
                                    Spacer(modifier = Modifier.width(8.dp))
                                    StatusPill(text = stop.status.label, color = stopColor)
                                }
                            }
                            if (!stop.status.isTerminal()) {
                                val evidenceKind = when (stop.workflowType) {
                                    DeliveryWorkflowType.PHOTO_DELIVERY -> CompletionEvidenceKind.DROPOFF_PHOTO_CORROBORATED
                                    DeliveryWorkflowType.HANDOFF_DELIVERY -> CompletionEvidenceKind.HANDOFF_CONFIRMED
                                    DeliveryWorkflowType.PIN_DELIVERY -> CompletionEvidenceKind.CUSTOMER_PIN_VERIFIED
                                    DeliveryWorkflowType.SIGNATURE_DELIVERY -> CompletionEvidenceKind.CUSTOMER_SIGNATURE_VERIFIED
                                    else -> CompletionEvidenceKind.EARNINGS_RECEIPT_CONFIRMED
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = {
                                            onVerifyStop(
                                                stop.id,
                                                evidenceKind,
                                                true,
                                                stop.workflowType == DeliveryWorkflowType.PIN_DELIVERY,
                                                stop.workflowType == DeliveryWorkflowType.SIGNATURE_DELIVERY,
                                                stop.workflowType == DeliveryWorkflowType.SIGNATURE_DELIVERY
                                            )
                                        },
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                            .testTag("btn_complete_stop_${stop.stopIndex}"),
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = DashGreen, contentColor = MidnightBackground)
                                    ) {
                                        Text("Complete Stop", fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 2)
                                    }
                                    OutlinedButton(
                                        onClick = { onCancelStop(stop.id) },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                        shape = RoundedCornerShape(10.dp),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                                        border = BorderStroke(1.dp, DashRed.copy(alpha = 0.6f))
                                    ) {
                                        Text("Cancel", color = DashRed, textAlign = TextAlign.Center, maxLines = 2)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LatestOfferLargeCard(
    offer: OfferEntity,
    breakdown: SmartRatingResult,
    autoAcceptMinScore: Int,
    autoDeclineBelowScore: Int,
    canMergeIntoActiveStack: Boolean = false,
    onMergeIntoActiveStack: () -> Unit = {},
    canConfirmManualAccept: Boolean = false,
    onConfirmManualAccept: () -> Unit = {},
    onClick: () -> Unit
) {
    var expanded by remember(offer.id) { mutableStateOf(false) }
    val displayScore = if (breakdown.isRatingWithheld) offer.smartRating else breakdown.score
    val accent = if (breakdown.isRatingWithheld) DashYellow else ratingColor(displayScore)
    val statusColor = offerStatusColor(offer.status)
    val decisionLabel = when {
        breakdown.isRatingWithheld -> "Hold — Verify"
        breakdown.passesSmartRules && displayScore >= autoAcceptMinScore -> "Accept"
        displayScore < autoDeclineBelowScore || breakdown.exceededMaxShoppingDuration -> "Reject"
        else -> "Manual Review"
    }

    MidnightCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("latest_offer_card"),
        borderColor = accent.copy(alpha = 0.45f),
        onClick = onClick
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = if (offer.isShopping) Icons.Filled.ShoppingCart else Icons.Filled.LocalShipping,
                            contentDescription = null,
                            tint = accent,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = buildString {
                                append(offer.platform.displayName)
                                append(" • ")
                                append(if (offer.isShopping) "Shopping" else "Delivery")
                                if (offer.isStacked) {
                                    append(" • ${offer.dropoffCount.coerceAtLeast(2)}x Stack")
                                }
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MidnightTextSecondary
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = offer.merchantName,
                        style = MaterialTheme.typography.titleLarge,
                        color = MidnightTextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                SmartRatingBadge(
                    score = displayScore,
                    isWithheld = breakdown.isRatingWithheld
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                itemVerticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = String.format(Locale.US, "$%.2f", offer.effectivePayout),
                    style = MaterialTheme.typography.displayMedium,
                    color = accent,
                    fontWeight = FontWeight.Bold
                )
                StatusPill(text = decisionLabel, color = decisionBadgeColor(decisionLabel))
                StatusPill(text = offer.status.label, color = statusColor)
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MetricPill(
                    label = "Listed Mi",
                    value = String.format(Locale.US, "%.1f mi", offer.effectiveMileage),
                    modifier = Modifier.weight(1f)
                )
                MetricPill(
                    label = "Listed Time",
                    value = "${offer.estimatedMinutes} min",
                    modifier = Modifier.weight(1f)
                )
                MetricPill(
                    label = "Eff. $/Mi",
                    value = if (breakdown.isRatingWithheld) "--" else String.format(Locale.US, "$%.2f", breakdown.dollarsPerMile),
                    valueColor = accent,
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MetricPill(
                    label = "Eff. Hourly",
                    value = if (breakdown.isRatingWithheld) "--" else String.format(Locale.US, "$%.2f/hr", breakdown.estimatedHourly),
                    valueColor = accent,
                    modifier = Modifier.weight(1f)
                )
                MetricPill(
                    label = "After-Fuel",
                    value = if (breakdown.isRatingWithheld) "--" else String.format(Locale.US, "$%.2f/hr", breakdown.effectiveHourlyAfterFuel),
                    modifier = Modifier.weight(1f)
                )
                MetricPill(
                    label = if (offer.isShopping) "Items" else "Rating",
                    value = if (offer.isShopping) {
                        if (offer.shoppingItemCount > 0) "${offer.shoppingItemCount} items" else "Unlisted"
                    } else {
                        breakdown.category.label
                    },
                    modifier = Modifier.weight(1f)
                )
            }

            if (canConfirmManualAccept) {
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onConfirmManualAccept,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("btn_i_accepted_this"),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    border = BorderStroke(1.dp, DashGreen)
                ) {
                    Text(
                        text = "I accepted this",
                        color = DashGreen,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        maxLines = 2
                    )
                }
            }

            if (canMergeIntoActiveStack) {
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onMergeIntoActiveStack,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("btn_merge_into_active_stack"),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    border = BorderStroke(1.dp, DashCyan)
                ) {
                    Text(
                        text = "Add to Active Stack",
                        color = DashCyan,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        maxLines = 2
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            TextButton(
                onClick = { expanded = !expanded },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("btn_toggle_offer_breakdown")
            ) {
                Text(
                    text = if (expanded) "Hide Profitability Breakdown" else "Show Profitability Breakdown",
                    color = DashCyan,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.width(6.dp))
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = if (expanded) "Hide breakdown" else "Show breakdown",
                    tint = DashCyan,
                    modifier = Modifier.size(18.dp)
                )
            }

            if (expanded) {
                Spacer(modifier = Modifier.height(4.dp))
                OfferProfitabilityBreakdownSection(
                    rating = breakdown,
                    decisionLabel = decisionLabel
                )
            }
        }
    }
}
