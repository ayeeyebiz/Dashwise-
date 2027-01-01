package com.example.dashwise.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.LocalShipping
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.dashwise.data.db.OfferEntity
import com.example.dashwise.model.AutomationDecisionAction
import com.example.dashwise.rating.SmartRatingResult
import com.example.dashwise.ui.LiveOfferOverlayState
import com.example.ui.theme.DashCyan
import com.example.ui.theme.DashGreen
import com.example.ui.theme.DashOrange
import com.example.ui.theme.DashRed
import com.example.ui.theme.DashYellow
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.ui.unit.sp
import com.example.ui.theme.IosActionSlate
import com.example.ui.theme.IosCardSurface
import com.example.ui.theme.IosRowBorder
import com.example.ui.theme.IosSwitchOffTrack
import com.example.ui.theme.MidnightBackground
import com.example.ui.theme.MidnightCard
import com.example.ui.theme.MidnightCardElevated
import com.example.ui.theme.MidnightOutline
import com.example.ui.theme.MidnightTextPrimary
import com.example.ui.theme.MidnightTextSecondary
import com.example.ui.theme.offerStatusColor
import com.example.ui.theme.ratingColor
import com.example.ui.theme.ratingContainerColor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun MidnightCard(
    modifier: Modifier = Modifier,
    borderColor: Color = IosRowBorder,
    containerColor: Color = IosCardSurface,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    val cardModifier = if (onClick != null) {
        modifier.clickable(onClick = onClick)
    } else {
        modifier
    }
    Card(
        modifier = cardModifier,
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(1.dp, borderColor)
    ) {
        content()
    }
}

@Composable
fun IosSectionHeader(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MidnightTextSecondary
) {
    Text(
        text = text.uppercase(Locale.US),
        style = MaterialTheme.typography.labelMedium.copy(
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.8.sp
        ),
        color = color,
        modifier = modifier.padding(start = 4.dp, top = 6.dp, bottom = 2.dp)
    )
}

@Composable
fun IosRowCard(
    modifier: Modifier = Modifier,
    borderColor: Color = IosRowBorder,
    containerColor: Color = IosCardSurface,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit
) {
    val baseModifier = modifier
        .fillMaxWidth()
        .heightIn(min = 52.dp)
    Surface(
        modifier = if (onClick != null) baseModifier.clickable(onClick = onClick) else baseModifier,
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        content()
    }
}

@Composable
fun IosMetricRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = MidnightTextSecondary,
    onClick: (() -> Unit)? = null
) {
    IosRowCard(
        modifier = modifier,
        onClick = onClick
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                color = MidnightTextPrimary,
                modifier = Modifier.weight(1f).padding(end = 12.dp)
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                color = valueColor,
                textAlign = TextAlign.End
            )
        }
    }
}

@Composable
fun IosActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = IosActionSlate,
    contentColor: Color = MidnightTextPrimary,
    enabled: Boolean = true,
    leadingIcon: androidx.compose.ui.graphics.vector.ImageVector? = null
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp),
        shape = RoundedCornerShape(16.dp),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = IosCardSurface,
            disabledContentColor = MidnightTextSecondary.copy(alpha = 0.5f)
        ),
        elevation = ButtonDefaults.buttonElevation(
            defaultElevation = 0.dp,
            pressedElevation = 0.dp
        )
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun iosSwitchColors(
    checkedTrackColor: Color = DashGreen
): SwitchColors = SwitchDefaults.colors(
    checkedThumbColor = Color.White,
    checkedTrackColor = checkedTrackColor,
    checkedBorderColor = checkedTrackColor,
    uncheckedThumbColor = Color.White,
    uncheckedTrackColor = IosSwitchOffTrack,
    uncheckedBorderColor = Color.Transparent,
    disabledCheckedThumbColor = Color.White.copy(alpha = 0.6f),
    disabledCheckedTrackColor = checkedTrackColor.copy(alpha = 0.4f),
    disabledUncheckedThumbColor = Color.White.copy(alpha = 0.5f),
    disabledUncheckedTrackColor = IosSwitchOffTrack.copy(alpha = 0.5f),
    disabledUncheckedBorderColor = Color.Transparent
)

@Composable
fun SmartRatingBadge(
    score: Int,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    isWithheld: Boolean = false
) {
    val accent = if (isWithheld) DashYellow else ratingColor(score)
    val bg = if (isWithheld) DashYellow.copy(alpha = 0.14f) else ratingContainerColor(score)
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(if (compact) 10.dp else 14.dp),
        color = bg,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.55f))
    ) {
        Column(
            modifier = Modifier.padding(
                horizontal = if (compact) 10.dp else 14.dp,
                vertical = if (compact) 6.dp else 8.dp
            ),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = if (isWithheld) "--" else score.toString(),
                style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.headlineMedium,
                color = accent,
                fontWeight = FontWeight.Bold
            )
            if (!compact) {
                Text(
                    text = if (isWithheld) "HOLD" else "SCORE",
                    style = MaterialTheme.typography.labelSmall,
                    color = accent.copy(alpha = 0.85f)
                )
            }
        }
    }
}

fun decisionBadgeColor(decisionLabel: String): Color {
    val lower = decisionLabel.lowercase(Locale.US)
    return when {
        lower.contains("blocked") -> DashRed
        lower.contains("rating only") -> DashCyan
        lower.contains("accept") -> DashGreen
        lower.contains("reject") || lower.contains("decline") -> DashRed
        else -> DashYellow
    }
}

@Composable
fun MetricPill(
    label: String,
    value: String,
    valueColor: Color = MidnightTextPrimary,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MidnightCardElevated)
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MidnightTextSecondary,
            maxLines = 2,
            softWrap = true,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall,
            color = valueColor,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            softWrap = true,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun StatusPill(
    text: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = color.copy(alpha = 0.16f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.45f))
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            maxLines = 2,
            softWrap = true,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Expandable real-world profitability breakdown (Step 21).
 * Displays return mileage/time, effective mileage/duration, fuel cost & after-fuel hourly,
 * per-component weighted points, applied ceilings, and exact pass/fail reasons.
 */
@Composable
fun OfferProfitabilityBreakdownSection(
    rating: SmartRatingResult,
    modifier: Modifier = Modifier,
    decisionLabel: String? = null,
    decisionReasons: List<String> = emptyList()
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MidnightCardElevated)
            .padding(14.dp)
            .testTag("profitability_breakdown_section"),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "PROFITABILITY BREAKDOWN",
                style = MaterialTheme.typography.labelMedium,
                color = DashCyan,
                fontWeight = FontWeight.Bold
            )
            if (decisionLabel != null) {
                StatusPill(text = decisionLabel, color = decisionBadgeColor(decisionLabel))
            }
        }

        if (rating.isRatingWithheld) {
            Text(
                text = rating.withheldReason ?: "Rating withheld — missing required offer data.",
                style = MaterialTheme.typography.bodySmall,
                color = DashYellow
            )
            return@Column
        }

        // Return & Effective Distance/Duration
        BreakdownRow(
            label = "Est. Return Travel",
            value = String.format(Locale.US, "+%.2f mi  •  +%.0f min", rating.returnMileage, rating.returnMinutes)
        )
        BreakdownRow(
            label = "Total Effective Route",
            value = String.format(Locale.US, "%.2f mi  •  %.0f min", rating.effectiveMileage, rating.effectiveMinutes)
        )
        if (rating.estimatedShoppingMinutes > 0.0) {
            BreakdownRow(
                label = "Est. Shopping Labor",
                value = String.format(Locale.US, "%.1f min", rating.estimatedShoppingMinutes)
            )
        }
        BreakdownRow(
            label = "Effective $/Mile (Target)",
            value = String.format(
                Locale.US,
                "$%.2f/mi  ($%.2f target)",
                rating.dollarsPerMile,
                rating.effectiveMileageTarget
            )
        )
        BreakdownRow(
            label = "Est. Fuel Cost",
            value = String.format(Locale.US, "$%.2f  (%.2f gal)", rating.estimatedExpense, rating.estimatedGallonsUsed),
            valueColor = DashOrange
        )
        BreakdownRow(
            label = "Gross vs After-Fuel / Hr",
            value = String.format(
                Locale.US,
                "$%.2f/hr  •  $%.2f/hr net",
                rating.estimatedHourly,
                rating.effectiveHourlyAfterFuel
            ),
            valueColor = if (rating.passesSmartRules) DashGreen else MidnightTextPrimary
        )

        // Component Points
        if (rating.componentBreakdown.isNotEmpty()) {
            HorizontalDivider(color = MidnightOutline)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "RATING COMPONENTS",
                    style = MaterialTheme.typography.labelSmall,
                    color = MidnightTextSecondary
                )
                Text(
                    text = "Pre-ceiling: ${rating.weightedScoreBeforeCeilings}/100",
                    style = MaterialTheme.typography.labelSmall,
                    color = MidnightTextSecondary
                )
            }
            rating.componentBreakdown.forEach { comp ->
                BreakdownRow(
                    label = comp.label,
                    value = String.format(Locale.US, "%.1f / %d pts", comp.earnedPoints, comp.maxPoints),
                    valueColor = if (comp.ratio >= 0.90) DashGreen else MidnightTextPrimary
                )
            }
            if (rating.heavyItemPenaltyApplied > 0) {
                BreakdownRow(
                    label = "Heavy-Item Penalty",
                    value = "-${rating.heavyItemPenaltyApplied} pts",
                    valueColor = DashRed
                )
            }
        }

        // Applied Ceilings
        HorizontalDivider(color = MidnightOutline)
        Text(
            text = "APPLIED CEILINGS",
            style = MaterialTheme.typography.labelSmall,
            color = MidnightTextSecondary
        )
        if (rating.appliedCeilings.isEmpty()) {
            Text(
                text = "None — no profitability or protection ceiling capped this score.",
                style = MaterialTheme.typography.bodySmall,
                color = DashGreen
            )
        } else {
            rating.appliedCeilings.forEach { ceiling ->
                Text(
                    text = "• ${ceiling.label} (max ${ceiling.maxAllowedScore}): ${ceiling.reason}",
                    style = MaterialTheme.typography.bodySmall,
                    color = DashOrange
                )
            }
        }

        // Pass / Fail Reasons
        val combinedReasons = (decisionReasons + rating.explanationReasons).distinct()
        if (combinedReasons.isNotEmpty()) {
            HorizontalDivider(color = MidnightOutline)
            Text(
                text = if (rating.passesSmartRules) "PASS / EVALUATION NOTES" else "WHY IT FAILED / REVIEWED",
                style = MaterialTheme.typography.labelSmall,
                color = if (rating.passesSmartRules) DashGreen else DashRed
            )
            combinedReasons.forEach { reason ->
                Text(
                    text = "• $reason",
                    style = MaterialTheme.typography.bodySmall,
                    color = MidnightTextPrimary
                )
            }
        }
    }
}

@Composable
private fun BreakdownRow(
    label: String,
    value: String,
    valueColor: Color = MidnightTextPrimary
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MidnightTextSecondary,
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = valueColor,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CompactOfferRow(
    offer: OfferEntity,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val statusAccent = offerStatusColor(offer.status)
    val timeText = SimpleDateFormat("MMM d, h:mm a", Locale.US).format(Date(offer.createdAt))

    IosRowCard(
        modifier = modifier.testTag("offer_row_${offer.anonymousOrderId}"),
        borderColor = IosRowBorder,
        onClick = onClick
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SmartRatingBadge(score = offer.smartRating, compact = true)
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = offer.merchantName,
                        style = MaterialTheme.typography.titleMedium,
                        color = MidnightTextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (offer.isAddOn) {
                        StatusPill(text = "ADD-ON", color = DashGreen)
                    } else if (offer.isStacked && offer.dropoffCount > 1) {
                        StatusPill(text = "${offer.dropoffCount}x STACK", color = DashOrange)
                    } else if (offer.isStacked && offer.pickupCount > 1) {
                        StatusPill(text = "${offer.pickupCount}P STACK", color = DashOrange)
                    }
                }
                Spacer(modifier = Modifier.height(3.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = if (offer.isShopping) Icons.Filled.ShoppingCart else Icons.Filled.LocalShipping,
                        contentDescription = if (offer.isShopping) "Shopping order" else "Delivery order",
                        tint = MidnightTextSecondary,
                        modifier = Modifier.size(13.dp)
                    )
                    Text(
                        text = String.format(
                            Locale.US,
                            "%.1f mi • %dm • $%.2f/eff mi",
                            offer.effectiveMileage,
                            offer.estimatedMinutes,
                            offer.dollarsPerMile
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MidnightTextSecondary
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = timeText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MidnightTextSecondary
                    )
                    Text(
                        text = offer.status.label,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = statusAccent
                    )
                }
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = String.format(Locale.US, "$%.2f", offer.effectivePayout),
                    style = MaterialTheme.typography.titleLarge,
                    color = statusAccent,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = String.format(Locale.US, "$%.0f/hr", offer.estimatedHourly),
                    style = MaterialTheme.typography.labelSmall,
                    color = MidnightTextSecondary
                )
            }
        }
    }
}

/**
 * Compact floating in-app Offer Overlay card (Step 21).
 * Color-coded by Smart Rating / decision, displays read-only verification hold if payout/mileage/items
 * are unverified, shows pending automation cancellation banner, and provides large Accept/Decline controls.
 */
@Composable
fun LiveOfferOverlayCard(
    state: LiveOfferOverlayState,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    onCancelAutomation: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isBlocked = state.ruleEvaluation.isBlockedMerchant
    val isHold = state.isCheckingHold || state.rating.isRatingWithheld
    val accent = when {
        isBlocked -> DashRed
        isHold -> DashYellow
        else -> ratingColor(state.rating.score)
    }
    val decisionColor = decisionBadgeColor(state.ruleEvaluation.decisionLabel)
    val offer = state.offer

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("live_offer_overlay"),
        shape = RoundedCornerShape(22.dp),
        color = MidnightBackground.copy(alpha = 0.97f),
        tonalElevation = 8.dp,
        shadowElevation = 14.dp,
        border = BorderStroke(1.dp, IosRowBorder)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Eyebrow header strip
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(accent)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = buildString {
                        append(offer.platform.displayName.uppercase(Locale.US))
                        if (offer.isAddOn) append(" • ADD-ON")
                        else if (offer.isStacked) append(" • STACKED (${offer.dropoffCount})")
                        else if (offer.isShopping && offer.shoppingItemCount > 0) append(" • ${offer.shoppingItemCount} ITEMS")
                    },
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.7.sp
                    ),
                    color = MidnightTextSecondary,
                    modifier = Modifier.weight(1f)
                )
                StatusPill(
                    text = state.ruleEvaluation.decisionLabel,
                    color = decisionColor
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("overlay_close_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = stringResource(R.string.desc_close_overlay),
                        tint = MidnightTextSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            // Hero Rating + Payout Card
            IosRowCard(borderColor = accent.copy(alpha = 0.45f)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (state.rating.isRatingWithheld) "HOLD — CHECKING" else "✓ ${state.rating.category.label.uppercase(Locale.US)}",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = if (state.rating.isRatingWithheld) DashYellow else accent
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = if (state.isCheckingHold && state.parsed.offeredPayout == null) {
                                "Checking..."
                            } else {
                                val prefix = if (offer.isAddOn) "+" else ""
                                String.format(Locale.US, "%s$%.2f", prefix, offer.offeredPayout)
                            },
                            style = MaterialTheme.typography.displayMedium,
                            color = MidnightTextPrimary,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = offer.merchantName,
                            style = MaterialTheme.typography.titleSmall,
                            color = MidnightTextSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (state.projectedCombinedSummary != null) {
                            Text(
                                text = state.projectedCombinedSummary,
                                style = MaterialTheme.typography.bodySmall,
                                color = DashGreen
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    SmartRatingBadge(
                        score = state.rating.score,
                        isWithheld = state.rating.isRatingWithheld
                    )
                }
            }

            // Clean stacked iOS metric rows
            IosMetricRow(
                label = "Listed distance and time",
                value = if (state.parsed.listedMileage == null) {
                    "Hold • ${offer.estimatedMinutes} min"
                } else {
                    String.format(Locale.US, "%.1f mi · %d min", offer.listedMileage, offer.estimatedMinutes)
                }
            )
            IosMetricRow(
                label = "Pay per mile (listed)",
                value = if (state.rating.isRatingWithheld) "--" else String.format(Locale.US, "$%.2f", state.rating.dollarsPerMile),
                valueColor = if (state.rating.isRatingWithheld) MidnightTextSecondary else accent
            )
            IosMetricRow(
                label = "Eff. hourly (after fuel)",
                value = if (state.rating.isRatingWithheld) "--" else String.format(Locale.US, "$%.1f/hr ($%.1f)", state.rating.estimatedHourly, state.rating.effectiveHourlyAfterFuel)
            )
            if (offer.isShopping || offer.dropoffCount > 1) {
                IosMetricRow(
                    label = if (offer.isShopping) "Shopping items" else "Customer drop-offs",
                    value = if (offer.isShopping) {
                        if (offer.shoppingItemCount > 0) "${offer.shoppingItemCount} (${offer.shoppingUnitCount}u)" else "Unlisted"
                    } else {
                        "${offer.dropoffCount} drop-offs"
                    }
                )
            }

            if (isHold && (state.holdReason != null || state.rating.withheldReason != null)) {
                IosRowCard(
                    containerColor = DashYellow.copy(alpha = 0.12f),
                    borderColor = DashYellow.copy(alpha = 0.45f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Warning,
                            contentDescription = "Verification hold",
                            tint = DashYellow,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = state.holdReason ?: state.rating.withheldReason.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = DashYellow
                        )
                    }
                }
            }

            val isRatingOnlyPlatform = !offer.platform.supportsAutoTap
            if (!isRatingOnlyPlatform && state.isPendingAutomation) {
                IosRowCard(
                    containerColor = accent.copy(alpha = 0.14f),
                    borderColor = accent.copy(alpha = 0.45f)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Filled.Bolt,
                                contentDescription = "Automation pending",
                                tint = accent,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (state.pendingAction == AutomationDecisionAction.AUTO_ACCEPT) {
                                    "Auto-accepting..."
                                } else {
                                    "Auto-declining..."
                                },
                                style = MaterialTheme.typography.labelLarge,
                                color = accent
                            )
                        }
                        OutlinedButton(
                            onClick = onCancelAutomation,
                            border = BorderStroke(1.dp, accent),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.heightIn(min = 48.dp).testTag("overlay_cancel_auto_button")
                        ) {
                            Text("Cancel", color = accent, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            if (isRatingOnlyPlatform) {
                IosRowCard {
                    Text(
                        text = if (offer.platform == com.example.dashwise.model.DeliveryPlatform.UBER_EATS) {
                            "Accept or decline in Uber"
                        } else {
                            "Claim or skip manually in Shipt — order amount adds automatically when finished."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MidnightTextSecondary,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                    )
                }
                IosActionButton(
                    text = "Dismiss",
                    onClick = onDismiss,
                    containerColor = IosActionSlate,
                    contentColor = MidnightTextPrimary,
                    modifier = Modifier.testTag("overlay_dismiss_button")
                )
            } else if (!state.isCheckingHold) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = onDecline,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 52.dp)
                            .testTag("overlay_decline_button"),
                        shape = RoundedCornerShape(16.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = IosActionSlate,
                            contentColor = DashRed
                        ),
                        elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Decline", fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 2)
                    }
                    Button(
                        onClick = onAccept,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 52.dp)
                            .testTag("overlay_accept_button"),
                        shape = RoundedCornerShape(16.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = DashGreen,
                            contentColor = MidnightBackground
                        ),
                        elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Check,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Accept", fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 2)
                    }
                }
            }
        }
    }
}
