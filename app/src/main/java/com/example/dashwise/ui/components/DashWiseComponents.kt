package com.example.dashwise.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.dashwise.data.db.OfferEntity
import com.example.dashwise.model.AutomationDecisionAction
import com.example.dashwise.ui.LiveOfferOverlayState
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
import com.example.ui.theme.ratingContainerColor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun MidnightCard(
    modifier: Modifier = Modifier,
    borderColor: Color = MidnightOutline,
    containerColor: Color = MidnightCard,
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
fun SmartRatingBadge(
    score: Int,
    modifier: Modifier = Modifier,
    compact: Boolean = false
) {
    val accent = ratingColor(score)
    val bg = ratingContainerColor(score)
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
                text = score.toString(),
                style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.headlineMedium,
                color = accent,
                fontWeight = FontWeight.Bold
            )
            if (!compact) {
                Text(
                    text = "SCORE",
                    style = MaterialTheme.typography.labelSmall,
                    color = accent.copy(alpha = 0.85f)
                )
            }
        }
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
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MidnightTextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall,
            color = valueColor,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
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
        shape = RoundedCornerShape(50),
        color = color.copy(alpha = 0.16f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.45f))
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
fun CompactOfferRow(
    offer: OfferEntity,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val statusAccent = offerStatusColor(offer.status)
    val timeText = SimpleDateFormat("MMM d, h:mm a", Locale.US).format(Date(offer.createdAt))

    MidnightCard(
        modifier = modifier
            .fillMaxWidth()
            .testTag("offer_row_${offer.anonymousOrderId}"),
        borderColor = statusAccent.copy(alpha = 0.30f),
        onClick = onClick
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SmartRatingBadge(score = offer.smartRating, compact = true)
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = offer.merchantName,
                        style = MaterialTheme.typography.titleMedium,
                        color = MidnightTextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (offer.isAddOn) {
                        Spacer(modifier = Modifier.width(6.dp))
                        StatusPill(text = "ADD-ON", color = DashGreen)
                    } else if (offer.isStacked && offer.dropoffCount > 1) {
                        Spacer(modifier = Modifier.width(6.dp))
                        StatusPill(text = "${offer.dropoffCount}x STACK", color = DashOrange)
                    } else if (offer.isStacked && offer.pickupCount > 1) {
                        Spacer(modifier = Modifier.width(6.dp))
                        StatusPill(text = "${offer.pickupCount}P STACK", color = DashOrange)
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = if (offer.isShopping) Icons.Filled.ShoppingCart else Icons.Filled.LocalShipping,
                        contentDescription = if (offer.isShopping) "Shopping order" else "Delivery order",
                        tint = MidnightTextSecondary,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = String.format(
                            Locale.US,
                            "%.1f mi • %dm • $%.2f/mi",
                            offer.effectiveMileage,
                            offer.estimatedMinutes,
                            offer.dollarsPerMile
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MidnightTextSecondary
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = timeText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MidnightTextSecondary
                    )
                    StatusPill(text = offer.status.label, color = statusAccent)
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
 * Compact floating in-app Offer Overlay card.
 * Color-coded by Smart Rating score, displays read-only verification hold if payout/mileage
 * is unverified, shows pending automation cancellation banner, and provides large Accept/Decline controls.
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
    val accent = if (state.isCheckingHold) DashYellow else ratingColor(state.rating.score)
    val offer = state.offer

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("live_offer_overlay"),
        shape = RoundedCornerShape(22.dp),
        color = MidnightCard,
        tonalElevation = 8.dp,
        shadowElevation = 12.dp,
        border = BorderStroke(2.dp, accent)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            // Header strip
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(accent)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = buildString {
                        append(offer.platform.displayName.uppercase(Locale.US))
                        if (offer.isAddOn) append(" • ADD-ON")
                        else if (offer.isStacked) append(" • STACKED (${offer.dropoffCount})")
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = accent,
                    modifier = Modifier.weight(1f)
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

            // Large Payout + Merchant + Smart Rating Score
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (state.isCheckingHold && state.parsed.offeredPayout == null) {
                            "Checking..."
                        } else {
                            val prefix = if (offer.isAddOn) "+" else ""
                            String.format(Locale.US, "%s$%.2f", prefix, offer.offeredPayout)
                        },
                        style = MaterialTheme.typography.displayMedium,
                        color = accent,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = offer.merchantName,
                        style = MaterialTheme.typography.titleMedium,
                        color = MidnightTextPrimary,
                        maxLines = 1,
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
                SmartRatingBadge(score = state.rating.score)
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Metrics Grid
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MetricPill(
                    label = "$/Mile",
                    value = String.format(Locale.US, "$%.2f", state.rating.dollarsPerMile),
                    valueColor = accent,
                    modifier = Modifier.weight(1f)
                )
                MetricPill(
                    label = "Est. Hourly",
                    value = String.format(Locale.US, "$%.1f/hr", state.rating.estimatedHourly),
                    valueColor = accent,
                    modifier = Modifier.weight(1f)
                )
                MetricPill(
                    label = "Distance",
                    value = if (state.parsed.listedMileage == null) "Hold" else String.format(Locale.US, "%.1f mi", offer.listedMileage),
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MetricPill(
                    label = "Duration",
                    value = "${offer.estimatedMinutes} min",
                    modifier = Modifier.weight(1f)
                )
                MetricPill(
                    label = "Stops",
                    value = "${offer.dropoffCount} drop-off${if (offer.dropoffCount > 1) "s" else ""}",
                    modifier = Modifier.weight(1f)
                )
                MetricPill(
                    label = if (offer.isShopping) "Items" else "Est. Profit",
                    value = if (offer.isShopping) {
                        "${offer.shoppingItemCount} (${offer.shoppingUnitCount}u)"
                    } else {
                        String.format(Locale.US, "$%.2f", state.rating.estimatedProfit)
                    },
                    modifier = Modifier.weight(1f)
                )
            }

            if (state.isCheckingHold && state.holdReason != null) {
                Spacer(modifier = Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = DashYellow.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, DashYellow.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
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
                            text = "Read-only check: ${state.holdReason}",
                            style = MaterialTheme.typography.bodySmall,
                            color = DashYellow
                        )
                    }
                }
            }

            if (state.isPendingAutomation) {
                Spacer(modifier = Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = accent.copy(alpha = 0.14f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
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
                            modifier = Modifier.testTag("overlay_cancel_auto_button")
                        ) {
                            Text("Cancel", color = accent)
                        }
                    }
                }
            }

            if (!state.isCheckingHold) {
                Spacer(modifier = Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onDecline,
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .testTag("overlay_decline_button"),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.5.dp, DashRed),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = DashRed)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Decline", fontWeight = FontWeight.Bold)
                    }
                    Button(
                        onClick = onAccept,
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp)
                            .testTag("overlay_accept_button"),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = DashGreen,
                            contentColor = MidnightBackground
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Check,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Accept", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}
