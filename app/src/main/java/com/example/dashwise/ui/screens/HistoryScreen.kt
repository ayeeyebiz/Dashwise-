package com.example.dashwise.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.dashwise.data.db.DeliveryStopEntity
import com.example.dashwise.data.db.LifecycleEventEntity
import com.example.dashwise.data.db.OfferEntity
import com.example.dashwise.model.DeliveryPlatform
import com.example.dashwise.model.HistorySortOption
import com.example.dashwise.model.OfferStatus
import com.example.dashwise.model.StopStatus
import com.example.dashwise.rating.SmartRatingResult
import com.example.dashwise.ui.HistoryFilterState
import com.example.dashwise.ui.components.CompactOfferRow
import com.example.dashwise.ui.components.MetricPill
import com.example.dashwise.ui.components.MidnightCard
import com.example.dashwise.ui.components.OfferProfitabilityBreakdownSection
import com.example.dashwise.ui.components.SmartRatingBadge
import com.example.dashwise.ui.components.StatusPill
import com.example.ui.theme.DashCyan
import com.example.ui.theme.DashGreen
import com.example.ui.theme.DashOrange
import com.example.ui.theme.DashRed
import com.example.ui.theme.DashYellow
import androidx.compose.material3.OutlinedTextFieldDefaults
import com.example.dashwise.ui.components.IosActionButton
import com.example.dashwise.ui.components.IosRowCard
import com.example.ui.theme.IosActionSlate
import com.example.ui.theme.IosCardSurface
import com.example.ui.theme.IosRowBorder
import com.example.ui.theme.MidnightBackground
import com.example.ui.theme.MidnightCard
import com.example.ui.theme.MidnightOutline
import com.example.ui.theme.MidnightTextPrimary
import com.example.ui.theme.MidnightTextSecondary
import com.example.ui.theme.offerStatusColor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HistoryScreen(
    offers: List<OfferEntity>,
    filter: HistoryFilterState,
    onUpdateFilter: ((HistoryFilterState) -> HistoryFilterState) -> Unit,
    onOfferClick: (OfferEntity) -> Unit,
    onClearHistory: () -> Unit,
    onEraseTodayTotals: () -> Unit,
    onEraseLiveOrderHistory: () -> Unit
) {
    var showSortMenu by remember { mutableStateOf(false) }
    var showEraseDialog by remember { mutableStateOf(false) }

    val statusTags = listOf(
        "ALL" to "All",
        "ACCEPTED" to "Accepted",
        "DECLINED" to "Declined",
        "COMPLETED" to "Completed",
        "DELIVERY" to "Delivery",
        "SHOPPING" to "Shopping",
        "STACKED" to "Stacked",
        "ADDON" to "Add-on",
        "NEEDS_REVIEW" to "Needs review"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MidnightBackground)
    ) {
        // Search + Sort + Clear bar
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = filter.query,
                    onValueChange = { q -> onUpdateFilter { it.copy(query = q) } },
                    placeholder = { Text("Search merchant, ID, notes", color = MidnightTextSecondary) },
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, tint = MidnightTextSecondary) },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = IosCardSurface,
                        unfocusedContainerColor = IosCardSurface,
                        focusedBorderColor = DashGreen.copy(alpha = 0.6f),
                        unfocusedBorderColor = IosRowBorder,
                        focusedTextColor = MidnightTextPrimary,
                        unfocusedTextColor = MidnightTextPrimary
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("history_search_input")
                )

                IconButton(
                    onClick = { showSortMenu = true },
                    modifier = Modifier.testTag("history_sort_button")
                ) {
                    Icon(Icons.Filled.Sort, contentDescription = "Sort offers", tint = MidnightTextPrimary)
                    DropdownMenu(
                        expanded = showSortMenu,
                        onDismissRequest = { showSortMenu = false },
                        containerColor = MidnightCard
                    ) {
                        HistorySortOption.entries.forEach { opt ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = opt.label,
                                        color = if (filter.sortOption == opt) DashGreen else MidnightTextPrimary
                                    )
                                },
                                onClick = {
                                    onUpdateFilter { it.copy(sortOption = opt) }
                                    showSortMenu = false
                                }
                            )
                        }
                    }
                }

                IconButton(
                    onClick = { showEraseDialog = true },
                    modifier = Modifier.testTag("history_clear_button")
                ) {
                    Icon(
                        Icons.Filled.DeleteSweep,
                        contentDescription = stringResource(R.string.desc_erase_history_menu),
                        tint = DashOrange
                    )
                }
            }

            // Platform Filter Row
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    FilterChip(
                        selected = filter.platform == null,
                        onClick = { onUpdateFilter { it.copy(platform = null) } },
                        shape = RoundedCornerShape(14.dp),
                        label = { Text("All Platforms") },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = DashGreen.copy(alpha = 0.18f),
                            selectedLabelColor = DashGreen,
                            containerColor = IosCardSurface,
                            labelColor = MidnightTextSecondary
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = filter.platform == null,
                            borderColor = IosRowBorder,
                            selectedBorderColor = DashGreen.copy(alpha = 0.6f)
                        )
                    )
                }
                items(DeliveryPlatform.entries) { p ->
                    FilterChip(
                        selected = filter.platform == p,
                        onClick = { onUpdateFilter { it.copy(platform = p) } },
                        shape = RoundedCornerShape(14.dp),
                        label = { Text(p.displayName) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = DashGreen.copy(alpha = 0.18f),
                            selectedLabelColor = DashGreen,
                            containerColor = IosCardSurface,
                            labelColor = MidnightTextSecondary
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = filter.platform == p,
                            borderColor = IosRowBorder,
                            selectedBorderColor = DashGreen.copy(alpha = 0.6f)
                        )
                    )
                }
            }

            // Status / Type Filter Row
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(statusTags) { (key, label) ->
                    FilterChip(
                        selected = filter.statusFilter == key,
                        onClick = { onUpdateFilter { it.copy(statusFilter = key) } },
                        shape = RoundedCornerShape(14.dp),
                        label = { Text(label) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = DashYellow.copy(alpha = 0.18f),
                            selectedLabelColor = DashYellow,
                            containerColor = IosCardSurface,
                            labelColor = MidnightTextSecondary
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = filter.statusFilter == key,
                            borderColor = IosRowBorder,
                            selectedBorderColor = DashYellow.copy(alpha = 0.55f)
                        )
                    )
                }
            }
        }

        if (offers.isEmpty()) {
            IosRowCard(
                modifier = Modifier.padding(16.dp)
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("No matching offers", style = MaterialTheme.typography.titleMedium, color = MidnightTextPrimary)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Captured offers and completed deliveries will appear here chronologically.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MidnightTextSecondary,
                        textAlign = TextAlign.Center
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("history_offers_list"),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(offers, key = { it.id }) { offer ->
                    CompactOfferRow(
                        offer = offer,
                        onClick = { onOfferClick(offer) }
                    )
                }
                item {
                    Spacer(modifier = Modifier.height(6.dp))
                    IosActionButton(
                        text = "Clear Order Cards",
                        onClick = { showEraseDialog = true },
                        containerColor = IosActionSlate,
                        contentColor = MidnightTextPrimary
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                }
            }
        }
    }

    if (showEraseDialog) {
        AlertDialog(
            onDismissRequest = { showEraseDialog = false },
            containerColor = MidnightCard,
            title = { Text("Clear Order Cards", color = MidnightTextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Clearing order cards removes them from History & Offers while keeping ALL earnings, mileage, tips, manual adjustments, Reports, CSV exports, and tax backups completely safe.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MidnightTextSecondary
                    )
                    Button(
                        onClick = {
                            onClearHistory()
                            showEraseDialog = false
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("btn_dialog_erase_all_history"),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = DashGreen, contentColor = MidnightBackground)
                    ) {
                        Text(
                            "Clear Live Order Cards (Keep Earnings & Tax Data)",
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center,
                            maxLines = 2
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            onEraseTodayTotals()
                            showEraseDialog = false
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("btn_dialog_erase_today"),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        border = BorderStroke(1.dp, DashOrange.copy(alpha = 0.7f))
                    ) {
                        Text(
                            "Erase Today's Totals & Orders Only",
                            color = DashOrange,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center,
                            maxLines = 2
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showEraseDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
fun OfferDetailDialog(
    offer: OfferEntity,
    stops: List<DeliveryStopEntity>,
    events: List<LifecycleEventEntity>,
    linkedAddOns: List<OfferEntity> = emptyList(),
    breakdown: SmartRatingResult? = null,
    onDismiss: () -> Unit,
    onSaveChanges: (OfferStatus, Double?, Double?, String) -> Unit,
    onAddTip: (Double) -> Unit,
    onResolveStop: (String, StopStatus) -> Unit,
    onDeleteOrder: () -> Unit,
    isMerchantBlocked: Boolean = false,
    onBlockMerchant: (String, Boolean) -> Unit = { _, _ -> },
    onUnblockMerchant: (String) -> Unit = {}
) {
    var selectedStatus by remember(offer.id) { mutableStateOf(offer.status) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var finalPayoutInput by remember(offer.id) {
        mutableStateOf(offer.verifiedFinalPayout?.let { String.format(Locale.US, "%.2f", it) } ?: "")
    }
    var mileageInput by remember(offer.id) {
        mutableStateOf(String.format(Locale.US, "%.1f", offer.effectiveMileage))
    }
    var tipInput by remember(offer.id) { mutableStateOf("") }
    var notesInput by remember(offer.id) { mutableStateOf(offer.notes) }
    var showStatusMenu by remember { mutableStateOf(false) }

    val timeFmt = remember { SimpleDateFormat("h:mm:ss a", Locale.US) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp)
                .testTag("offer_detail_dialog"),
            shape = RoundedCornerShape(22.dp),
            color = MidnightCard,
            border = BorderStroke(1.dp, MidnightOutline)
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${offer.anonymousOrderId} • ${offer.platform.displayName}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MidnightTextSecondary
                        )
                        Text(
                            text = offer.merchantName,
                            style = MaterialTheme.typography.titleLarge,
                            color = MidnightTextPrimary
                        )
                    }
                    SmartRatingBadge(score = offer.smartRating, compact = true)
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Filled.Close, contentDescription = "Close details", tint = MidnightTextSecondary)
                    }
                }

                // Economics Summary
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetricPill("Offered", String.format(Locale.US, "$%.2f", offer.offeredPayout), modifier = Modifier.weight(1f))
                    MetricPill("Final+Tip", String.format(Locale.US, "$%.2f", offer.effectivePayout), DashGreen, modifier = Modifier.weight(1f))
                    MetricPill("After Fuel", String.format(Locale.US, "$%.2f", breakdown?.estimatedProfit ?: offer.estimatedProfit), modifier = Modifier.weight(1f))
                }

                if (breakdown != null) {
                    OfferProfitabilityBreakdownSection(rating = breakdown)
                }

                if (offer.merchantName.isNotBlank() && !offer.merchantName.equals("Unknown Merchant", ignoreCase = true)) {
                    val primaryStore = offer.merchantName.split(" + ").firstOrNull()?.trim().orEmpty().ifEmpty { offer.merchantName }
                    val defaultAutoDecline = offer.platform != DeliveryPlatform.SHIPT
                    OutlinedButton(
                        onClick = {
                            if (isMerchantBlocked) {
                                onUnblockMerchant(primaryStore)
                            } else {
                                onBlockMerchant(primaryStore, defaultAutoDecline)
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("btn_toggle_block_merchant_detail"),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, if (isMerchantBlocked) DashGreen else DashRed.copy(alpha = 0.7f))
                    ) {
                        Text(
                            text = if (isMerchantBlocked) {
                                "Unblock $primaryStore"
                            } else if (defaultAutoDecline) {
                                "Block $primaryStore (Auto-Decline)"
                            } else {
                                "Block $primaryStore (Flag Only)"
                            },
                            color = if (isMerchantBlocked) DashGreen else DashRed,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                HorizontalDivider(color = MidnightOutline)

                // Editable Corrections
                Text("EDIT STATUS & FINANCIALS", style = MaterialTheme.typography.labelMedium, color = DashGreen)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Order Status", style = MaterialTheme.typography.bodyMedium, color = MidnightTextSecondary)
                    OutlinedButton(
                        onClick = { showStatusMenu = true },
                        modifier = Modifier.heightIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Text(selectedStatus.label, color = offerStatusColor(selectedStatus), textAlign = TextAlign.Center, maxLines = 2)
                        DropdownMenu(
                            expanded = showStatusMenu,
                            onDismissRequest = { showStatusMenu = false },
                            containerColor = MidnightCard
                        ) {
                            listOf(
                                OfferStatus.ACCEPTED,
                                OfferStatus.DECLINED,
                                OfferStatus.COMPLETED,
                                OfferStatus.EARNINGS_RECONCILED,
                                OfferStatus.CANCELED,
                                OfferStatus.NEEDS_REVIEW
                            ).forEach { st ->
                                DropdownMenuItem(
                                    text = { Text(st.label, color = MidnightTextPrimary) },
                                    onClick = {
                                        selectedStatus = st
                                        showStatusMenu = false
                                    }
                                )
                            }
                        }
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = finalPayoutInput,
                        onValueChange = { finalPayoutInput = it },
                        label = { Text("Verified Final ($)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = mileageInput,
                        onValueChange = { mileageInput = it },
                        label = { Text("Actual Miles") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }

                // Additional Tip Entry
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = tipInput,
                        onValueChange = { tipInput = it },
                        label = { Text("Add Extra Tip ($)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            tipInput.toDoubleOrNull()?.takeIf { it > 0.0 }?.let {
                                onAddTip(it)
                                tipInput = ""
                            }
                        },
                        modifier = Modifier.heightIn(min = 52.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = DashGreen, contentColor = MidnightBackground)
                    ) {
                        Text("Add Tip", fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 2)
                    }
                }

                OutlinedTextField(
                    value = notesInput,
                    onValueChange = { notesInput = it },
                    label = { Text("Driver Notes") },
                    modifier = Modifier.fillMaxWidth()
                )

                Button(
                    onClick = {
                        onSaveChanges(
                            selectedStatus,
                            finalPayoutInput.toDoubleOrNull(),
                            mileageInput.toDoubleOrNull(),
                            notesInput
                        )
                        onDismiss()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("btn_save_offer_edits"),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = DashGreen, contentColor = MidnightBackground)
                ) {
                    Text("Save Corrections", fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 2)
                }

                OutlinedButton(
                    onClick = { showDeleteConfirm = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("btn_delete_single_order"),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    border = BorderStroke(1.dp, DashRed.copy(alpha = 0.7f))
                ) {
                    Icon(
                        imageVector = Icons.Filled.DeleteForever,
                        contentDescription = stringResource(R.string.desc_delete_order),
                        tint = DashRed,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Erase This Order", color = DashRed, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, maxLines = 2)
                }

                // Merged Add-Ons Summary (audit trail inside combined stacked order card)
                if (linkedAddOns.isNotEmpty()) {
                    HorizontalDivider(color = MidnightOutline)
                    Text(
                        text = "MERGED ADD-ONS (${linkedAddOns.size})",
                        style = MaterialTheme.typography.labelMedium,
                        color = DashCyan
                    )
                    linkedAddOns.forEach { addOn ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = addOn.merchantName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MidnightTextPrimary
                                )
                                Text(
                                    text = String.format(
                                        Locale.US,
                                        "+$%.2f • +%.1f mi • +%dm",
                                        addOn.offeredPayout,
                                        addOn.listedMileage,
                                        addOn.estimatedMinutes
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MidnightTextSecondary
                                )
                            }
                            StatusPill(text = "MERGED", color = DashCyan)
                        }
                    }
                }

                // Individual Delivery Stops Resolution
                if (stops.isNotEmpty()) {
                    HorizontalDivider(color = MidnightOutline)
                    val deliveredStops = stops.count { it.status == StopStatus.DELIVERED }
                    Text(
                        text = "DELIVERY STOPS ($deliveredStops/${stops.size} DELIVERED)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MidnightTextSecondary
                    )
                    if (stops.size > 1) {
                        Text(
                            text = "Each order must be delivered or canceled individually to complete this stack.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MidnightTextSecondary
                        )
                    }
                    stops.forEach { stop ->
                        val isAddOnStop = stop.sourceOfferId != null && stop.sourceOfferId != offer.id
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
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MidnightTextPrimary
                                    )
                                    if (isAddOnStop) {
                                        StatusPill(text = "ADD-ON", color = DashCyan)
                                    }
                                }
                                Text(stop.status.label, style = MaterialTheme.typography.labelSmall, color = MidnightTextSecondary)
                            }
                            if (!stop.status.isTerminal()) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    OutlinedButton(
                                        onClick = { onResolveStop(stop.id, StopStatus.DELIVERED) },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                                        border = BorderStroke(1.dp, DashGreen)
                                    ) { Text("Delivered", color = DashGreen, textAlign = TextAlign.Center, maxLines = 2) }
                                    OutlinedButton(
                                        onClick = { onResolveStop(stop.id, StopStatus.CANCELED) },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                                        border = BorderStroke(1.dp, DashRed)
                                    ) { Text("Cancel", color = DashRed, textAlign = TextAlign.Center, maxLines = 2) }
                                }
                            } else {
                                StatusPill(
                                    text = stop.status.label,
                                    color = if (stop.status == StopStatus.DELIVERED) DashGreen else DashRed
                                )
                            }
                        }
                    }
                }

                // Lifecycle Events Timeline
                if (events.isNotEmpty()) {
                    HorizontalDivider(color = MidnightOutline)
                    Text("LIFECYCLE TIMELINE", style = MaterialTheme.typography.labelMedium, color = MidnightTextSecondary)
                    events.forEach { ev ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "${ev.eventType} — ${ev.details}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MidnightTextPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = timeFmt.format(Date(ev.timestamp)),
                                style = MaterialTheme.typography.labelSmall,
                                color = MidnightTextSecondary
                            )
                        }
                    }
                }
            }
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            containerColor = MidnightCard,
            title = { Text("Erase This Order?", color = MidnightTextPrimary) },
            text = {
                Text(
                    "Permanently delete ${offer.merchantName} (${offer.anonymousOrderId}) from live history and earnings totals?",
                    color = MidnightTextSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteConfirm = false
                        onDeleteOrder()
                    },
                    modifier = Modifier.testTag("confirm_delete_single_order"),
                    colors = ButtonDefaults.buttonColors(containerColor = DashRed, contentColor = MidnightBackground)
                ) { Text("Erase", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("Cancel") }
            }
        )
    }
}
