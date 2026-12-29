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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.LocalShipping
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.dashwise.data.db.RuleProfileEntity
import com.example.dashwise.rating.SmartRatingEngine
import com.example.dashwise.ui.components.MidnightCard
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
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun RulesScreen(
    profiles: List<RuleProfileEntity>,
    selectedProfile: RuleProfileEntity,
    onSelectProfile: (String) -> Unit,
    onSaveProfile: (RuleProfileEntity) -> Unit,
    onRestoreDefaults: (RuleProfileEntity) -> Unit,
    onCreateProfile: (String) -> Unit,
    onDuplicateProfile: (RuleProfileEntity) -> Unit,
    onRenameProfile: (RuleProfileEntity, String) -> Unit,
    onDeleteProfile: (RuleProfileEntity) -> Unit
) {
    var selectedSection by remember { mutableIntStateOf(0) } // 0 = Targets & Delivery, 1 = Shopping, 2 = Filters & Weights
    var showCreateDialog by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showRestoreDialog by remember { mutableStateOf(false) }
    var profileNameInput by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MidnightBackground)
            .testTag("rules_screen_list"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Weekday / Weekend & Custom Profiles Selector
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "SMART RULES PROFILES",
                    style = MaterialTheme.typography.labelMedium,
                    color = MidnightTextSecondary
                )
                Row {
                    IconButton(
                        onClick = {
                            profileNameInput = ""
                            showCreateDialog = true
                        },
                        modifier = Modifier.testTag("btn_create_profile")
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = "Create profile", tint = DashGreen, modifier = Modifier.size(22.dp))
                    }
                    IconButton(
                        onClick = { onDuplicateProfile(selectedProfile) },
                        modifier = Modifier.testTag("btn_duplicate_profile")
                    ) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = "Duplicate profile", tint = MidnightTextPrimary, modifier = Modifier.size(20.dp))
                    }
                    IconButton(
                        onClick = {
                            profileNameInput = selectedProfile.name
                            showRenameDialog = true
                        },
                        modifier = Modifier.testTag("btn_rename_profile")
                    ) {
                        Icon(Icons.Filled.Edit, contentDescription = "Rename profile", tint = MidnightTextPrimary, modifier = Modifier.size(20.dp))
                    }
                    IconButton(
                        onClick = { onDeleteProfile(selectedProfile) },
                        enabled = profiles.size > 1,
                        modifier = Modifier.testTag("btn_delete_profile")
                    ) {
                        Icon(
                            Icons.Filled.Delete,
                            contentDescription = "Delete profile",
                            tint = if (profiles.size > 1) DashRed else MidnightOutline,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                items(profiles, key = { it.id }) { profile ->
                    val isSelected = profile.id == selectedProfile.id
                    FilterChip(
                        selected = isSelected,
                        onClick = { onSelectProfile(profile.id) },
                        label = { Text(profile.name, fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = DashGreen.copy(alpha = 0.2f),
                            selectedLabelColor = DashGreen,
                            containerColor = MidnightCard,
                            labelColor = MidnightTextSecondary
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = isSelected,
                            borderColor = MidnightOutline,
                            selectedBorderColor = DashGreen
                        )
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            OutlinedButton(
                onClick = { showRestoreDialog = true },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("btn_restore_defaults"),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, DashCyan.copy(alpha = 0.5f))
            ) {
                Icon(Icons.Filled.RestartAlt, contentDescription = null, tint = DashCyan, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Restore Smart Rules Defaults", color = DashCyan, fontWeight = FontWeight.SemiBold)
            }
        }

        // 2. Separate Auto-Accept & Auto-Decline Controls (Step 15)
        item {
            MidnightCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("AUTOMATION DECISION RULES", style = MaterialTheme.typography.labelMedium, color = DashGreen)
                        StatusPill(
                            text = "Review ${selectedProfile.autoDeclineBelowScore}–${(selectedProfile.autoAcceptMinScore - 1).coerceAtLeast(selectedProfile.autoDeclineBelowScore)}",
                            color = DashYellow
                        )
                    }

                    ToggleRow(
                        title = "Auto Accept (${selectedProfile.name})",
                        subtitle = "Off by default. Requires Smart Rules pass + score ≥ ${selectedProfile.autoAcceptMinScore}.",
                        checked = selectedProfile.autoAcceptEnabled,
                        testTag = "switch_profile_auto_accept",
                        onCheckedChange = { onSaveProfile(selectedProfile.copy(autoAcceptEnabled = it)) }
                    )

                    RuleSlider(
                        label = "Auto Accept minimum score",
                        valueText = "${selectedProfile.autoAcceptMinScore}–100",
                        value = selectedProfile.autoAcceptMinScore.toFloat(),
                        range = 70f..100f,
                        enabled = true,
                        onValueChange = {
                            val next = it.roundToInt().coerceAtLeast(selectedProfile.autoDeclineBelowScore)
                            onSaveProfile(selectedProfile.copy(autoAcceptMinScore = next))
                        }
                    )

                    HorizontalDivider(color = MidnightOutline)

                    ToggleRow(
                        title = "Auto Decline (${selectedProfile.name})",
                        subtitle = "Off by default. Declines scores below ${selectedProfile.autoDeclineBelowScore} or hard filter failures (rejection overrides acceptance).",
                        checked = selectedProfile.autoDeclineEnabled,
                        testTag = "switch_profile_auto_decline",
                        onCheckedChange = { onSaveProfile(selectedProfile.copy(autoDeclineEnabled = it)) }
                    )

                    RuleSlider(
                        label = "Auto Decline below score",
                        valueText = "< ${selectedProfile.autoDeclineBelowScore}",
                        value = selectedProfile.autoDeclineBelowScore.toFloat(),
                        range = 30f..85f,
                        enabled = true,
                        onValueChange = {
                            val next = it.roundToInt().coerceAtMost(selectedProfile.autoAcceptMinScore)
                            onSaveProfile(selectedProfile.copy(autoDeclineBelowScore = next))
                        }
                    )
                }
            }
        }

        // 3. Section Tabs: Delivery & Vehicle | Shopping | Filters & Weights
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SectionToggleButton(
                    label = "Delivery",
                    icon = Icons.Filled.LocalShipping,
                    selected = selectedSection == 0,
                    onClick = { selectedSection = 0 },
                    modifier = Modifier.weight(1f).testTag("tab_delivery_rules")
                )
                SectionToggleButton(
                    label = "Shopping",
                    icon = Icons.Filled.ShoppingCart,
                    selected = selectedSection == 1,
                    onClick = { selectedSection = 1 },
                    modifier = Modifier.weight(1f).testTag("tab_shopping_rules")
                )
                SectionToggleButton(
                    label = "Filters",
                    icon = Icons.Filled.Edit,
                    selected = selectedSection == 2,
                    onClick = { selectedSection = 2 },
                    modifier = Modifier.weight(1f).testTag("tab_filters_weights")
                )
            }
        }

        when (selectedSection) {
            0 -> {
                // Real-World Profitability Targets & Vehicle Economics (Steps 1–4)
                item {
                    MidnightCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("PROFITABILITY TARGETS", style = MaterialTheme.typography.labelMedium, color = DashGreen)

                            RuleSlider(
                                label = "Effective gross hourly target",
                                valueText = String.format(Locale.US, "$%.2f/hr", selectedProfile.deliveryTargetHourly),
                                value = selectedProfile.deliveryTargetHourly.toFloat(),
                                range = 12f..50f,
                                enabled = true,
                                onValueChange = { onSaveProfile(selectedProfile.copy(deliveryTargetHourly = (it * 2).roundToInt() / 2.0)) }
                            )
                            RuleSlider(
                                label = "Listed mileage target",
                                valueText = String.format(
                                    Locale.US,
                                    "$%.2f/mi  (Eff: $%.2f)",
                                    selectedProfile.deliveryTargetDollarsPerMile,
                                    selectedProfile.effectiveMileageTarget
                                ),
                                value = selectedProfile.deliveryTargetDollarsPerMile.toFloat(),
                                range = 1.0f..5.0f,
                                enabled = true,
                                onValueChange = { onSaveProfile(selectedProfile.copy(deliveryTargetDollarsPerMile = (it * 20).roundToInt() / 20.0)) }
                            )
                            RuleSlider(
                                label = "Ideal listed distance",
                                valueText = String.format(Locale.US, "%.1f mi", selectedProfile.deliveryIdealDistance),
                                value = selectedProfile.deliveryIdealDistance.toFloat(),
                                range = 1f..12f,
                                enabled = true,
                                onValueChange = { onSaveProfile(selectedProfile.copy(deliveryIdealDistance = (it * 2).roundToInt() / 2.0)) }
                            )
                            RuleSlider(
                                label = "Fare benchmark",
                                valueText = String.format(Locale.US, "$%.2f", selectedProfile.fareBenchmark),
                                value = selectedProfile.fareBenchmark.toFloat(),
                                range = 3f..15f,
                                enabled = true,
                                onValueChange = { onSaveProfile(selectedProfile.copy(fareBenchmark = (it * 4).roundToInt() / 4.0)) }
                            )
                            RuleSlider(
                                label = "Minimum passing Smart Rating",
                                valueText = "${selectedProfile.deliveryMinSmartRating}/100",
                                value = selectedProfile.deliveryMinSmartRating.toFloat(),
                                range = 50f..90f,
                                enabled = true,
                                onValueChange = { onSaveProfile(selectedProfile.copy(deliveryMinSmartRating = it.roundToInt())) }
                            )
                        }
                    }
                }

                item {
                    MidnightCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("RETURN TRAVEL & VEHICLE FUEL", style = MaterialTheme.typography.labelMedium, color = DashCyan)

                            RuleSlider(
                                label = "Estimated return mileage",
                                valueText = "${selectedProfile.returnTravelAdjustmentPercent.roundToInt()}%",
                                value = selectedProfile.returnTravelAdjustmentPercent.toFloat(),
                                range = 0f..100f,
                                enabled = true,
                                onValueChange = {
                                    onSaveProfile(selectedProfile.copy(returnTravelAdjustmentPercent = (it / 5f).roundToInt() * 5.0))
                                }
                            )
                            RuleSlider(
                                label = "Estimated return speed",
                                valueText = "${selectedProfile.returnTravelSpeedMph.roundToInt()} mph",
                                value = selectedProfile.returnTravelSpeedMph.toFloat(),
                                range = 10f..55f,
                                enabled = true,
                                onValueChange = { onSaveProfile(selectedProfile.copy(returnTravelSpeedMph = it.roundToInt().toDouble())) }
                            )
                            RuleSlider(
                                label = "Vehicle fuel economy",
                                valueText = String.format(Locale.US, "%.0f MPG", selectedProfile.vehicleMpg),
                                value = selectedProfile.vehicleMpg.toFloat(),
                                range = 10f..60f,
                                enabled = true,
                                onValueChange = {
                                    val mpg = it.roundToInt().toDouble()
                                    val fuelPerMi = selectedProfile.gasPricePerGallon / mpg
                                    onSaveProfile(selectedProfile.copy(vehicleMpg = mpg, vehicleExpensePerMile = fuelPerMi))
                                }
                            )
                            RuleSlider(
                                label = "Gas price (expense reporting only)",
                                valueText = String.format(Locale.US, "$%.2f/gal", selectedProfile.gasPricePerGallon),
                                value = selectedProfile.gasPricePerGallon.toFloat(),
                                range = 1.50f..7.50f,
                                enabled = true,
                                onValueChange = {
                                    val price = (it * 100).roundToInt() / 100.0
                                    val fuelPerMi = price / selectedProfile.vehicleMpg.coerceAtLeast(1.0)
                                    onSaveProfile(selectedProfile.copy(gasPricePerGallon = price, vehicleExpensePerMile = fuelPerMi))
                                }
                            )
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "Fuel cost: $%.2f/eff mi. Gas price updates expense & after-fuel hourly reports without changing Smart Rating scores.",
                                    selectedProfile.fuelCostPerMile
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MidnightTextSecondary
                            )
                        }
                    }
                }
            }

            1 -> {
                // Shopping Time Model & Quick Shopping Protection (Steps 7–9)
                item {
                    MidnightCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("SHOPPING PROTECTIONS & LABOR MODEL", style = MaterialTheme.typography.labelMedium, color = DashGreen)

                            ToggleRow(
                                title = "Quick Shopping Protection",
                                subtitle = "Caps max score by unique item count (1–5: 100, 6–10: 95, 11–15: 79, 16–20: 69, 21–25: 59, 26+: 49).",
                                checked = selectedProfile.quickShoppingProtectionEnabled,
                                testTag = "switch_quick_shopping_protection",
                                onCheckedChange = { onSaveProfile(selectedProfile.copy(quickShoppingProtectionEnabled = it)) }
                            )

                            RuleSlider(
                                label = "Time per unique item",
                                valueText = String.format(Locale.US, "%.1f min", selectedProfile.shoppingMinutesPerUniqueItem),
                                value = selectedProfile.shoppingMinutesPerUniqueItem.toFloat(),
                                range = 0.5f..5.0f,
                                enabled = true,
                                onValueChange = { onSaveProfile(selectedProfile.copy(shoppingMinutesPerUniqueItem = (it * 2).roundToInt() / 2.0)) }
                            )
                            RuleSlider(
                                label = "Additional quantity unit time",
                                valueText = "${(selectedProfile.shoppingMinutesPerAdditionalUnit * 60).roundToInt()} sec",
                                value = selectedProfile.shoppingMinutesPerAdditionalUnit.toFloat(),
                                range = 0f..2.0f,
                                enabled = true,
                                onValueChange = { onSaveProfile(selectedProfile.copy(shoppingMinutesPerAdditionalUnit = (it * 4).roundToInt() / 4.0)) }
                            )
                            RuleSlider(
                                label = "Checkout allowance",
                                valueText = "${selectedProfile.shoppingCheckoutMinutes.roundToInt()} min",
                                value = selectedProfile.shoppingCheckoutMinutes.toFloat(),
                                range = 0f..15f,
                                enabled = true,
                                onValueChange = { onSaveProfile(selectedProfile.copy(shoppingCheckoutMinutes = it.roundToInt().toDouble())) }
                            )
                            RuleSlider(
                                label = "Max shopping duration (pre-return)",
                                valueText = "${selectedProfile.shoppingMaxDuration} min",
                                value = selectedProfile.shoppingMaxDuration.toFloat(),
                                range = 20f..90f,
                                enabled = true,
                                onValueChange = { onSaveProfile(selectedProfile.copy(shoppingMaxDuration = (it / 5f).roundToInt() * 5)) }
                            )
                            RuleSlider(
                                label = "Heavy-item score penalty",
                                valueText = "-${selectedProfile.heavyItemPenaltyPoints} pts",
                                value = selectedProfile.heavyItemPenaltyPoints.toFloat(),
                                range = 0f..30f,
                                enabled = true,
                                onValueChange = { onSaveProfile(selectedProfile.copy(heavyItemPenaltyPoints = it.roundToInt())) }
                            )
                        }
                    }
                }
            }

            else -> {
                // Optional Custom Filters (Step 16 — blank = disabled)
                item {
                    MidnightCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("OPTIONAL CUSTOM FILTERS", style = MaterialTheme.typography.labelMedium, color = DashYellow)
                            Text(
                                text = "Leave any field blank to disable that filter. Enabled filters enforce hard limits in addition to Smart Rules.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MidnightTextSecondary
                            )

                            OptionalDecimalFilterField(
                                label = "Minimum payout ($)",
                                value = selectedProfile.filterMinPayout,
                                testTag = "filter_min_payout",
                                onValueChange = { onSaveProfile(selectedProfile.copy(filterMinPayout = it)) }
                            )
                            OptionalDecimalFilterField(
                                label = "Minimum effective hourly ($/hr)",
                                value = selectedProfile.filterMinEffectiveHourly,
                                testTag = "filter_min_hourly",
                                onValueChange = { onSaveProfile(selectedProfile.copy(filterMinEffectiveHourly = it)) }
                            )
                            OptionalDecimalFilterField(
                                label = "Minimum effective $/mile",
                                value = selectedProfile.filterMinEffectiveDpm,
                                testTag = "filter_min_dpm",
                                onValueChange = { onSaveProfile(selectedProfile.copy(filterMinEffectiveDpm = it)) }
                            )
                            OptionalDecimalFilterField(
                                label = "Maximum listed distance (mi)",
                                value = selectedProfile.filterMaxListedDistance,
                                testTag = "filter_max_distance",
                                onValueChange = { onSaveProfile(selectedProfile.copy(filterMaxListedDistance = it)) }
                            )
                            OptionalIntFilterField(
                                label = "Maximum listed duration (min)",
                                value = selectedProfile.filterMaxListedDuration,
                                testTag = "filter_max_duration",
                                onValueChange = { onSaveProfile(selectedProfile.copy(filterMaxListedDuration = it)) }
                            )
                            OptionalIntFilterField(
                                label = "Maximum shopping items",
                                value = selectedProfile.filterMaxShoppingItems,
                                testTag = "filter_max_items",
                                onValueChange = { onSaveProfile(selectedProfile.copy(filterMaxShoppingItems = it)) }
                            )
                        }
                    }
                }

                // Custom Rating Balance (Step 19 — disabled by default, proportional rebalance always == 100)
                item {
                    val deliveryWeights = listOf(
                        selectedProfile.deliveryWeightHourly,
                        selectedProfile.deliveryWeightMileage,
                        selectedProfile.deliveryWeightPayout,
                        selectedProfile.deliveryWeightFuel
                    )
                    val shoppingWeights = listOf(
                        selectedProfile.shoppingWeightItems,
                        selectedProfile.shoppingWeightHourly,
                        selectedProfile.shoppingWeightMileage,
                        selectedProfile.shoppingWeightPayout,
                        selectedProfile.shoppingWeightEfficiency,
                        selectedProfile.shoppingWeightFuel
                    )

                    MidnightCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            ToggleRow(
                                title = "Custom Rating Balance",
                                subtitle = if (selectedProfile.customRatingBalanceEnabled) {
                                    "Enabled — sliders rebalance automatically to stay at 100 points."
                                } else {
                                    "Disabled — using factory weights (Delivery 35/40/20/5, Shopping 35/25/20/10/5/5). Saved custom weights are preserved."
                                },
                                checked = selectedProfile.customRatingBalanceEnabled,
                                testTag = "switch_custom_rating_balance",
                                onCheckedChange = { onSaveProfile(selectedProfile.copy(customRatingBalanceEnabled = it)) }
                            )

                            HorizontalDivider(color = MidnightOutline)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("DELIVERY WEIGHTS", style = MaterialTheme.typography.labelSmall, color = DashGreen)
                                Text(
                                    text = "Total: ${deliveryWeights.sum()}/100",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = DashGreen,
                                    fontWeight = FontWeight.Bold
                                )
                            }

                            val updateDeliveryWeight: (Int, Int) -> Unit = { idx, newVal ->
                                val next = SmartRatingEngine.rebalanceWeights(deliveryWeights, idx, newVal)
                                onSaveProfile(
                                    selectedProfile.copy(
                                        deliveryWeightHourly = next[0],
                                        deliveryWeightMileage = next[1],
                                        deliveryWeightPayout = next[2],
                                        deliveryWeightFuel = next[3]
                                    )
                                )
                            }

                            RuleSlider(
                                label = "Effective hourly earnings",
                                valueText = "${deliveryWeights[0]} pts",
                                value = deliveryWeights[0].toFloat(),
                                range = 0f..100f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                onValueChange = { updateDeliveryWeight(0, it.roundToInt()) }
                            )
                            RuleSlider(
                                label = "Mileage efficiency",
                                valueText = "${deliveryWeights[1]} pts",
                                value = deliveryWeights[1].toFloat(),
                                range = 0f..100f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                onValueChange = { updateDeliveryWeight(1, it.roundToInt()) }
                            )
                            RuleSlider(
                                label = "Order payout",
                                valueText = "${deliveryWeights[2]} pts",
                                value = deliveryWeights[2].toFloat(),
                                range = 0f..100f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                onValueChange = { updateDeliveryWeight(2, it.roundToInt()) }
                            )
                            RuleSlider(
                                label = "Fuel efficiency",
                                valueText = "${deliveryWeights[3]} pts",
                                value = deliveryWeights[3].toFloat(),
                                range = 0f..100f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                onValueChange = { updateDeliveryWeight(3, it.roundToInt()) }
                            )

                            HorizontalDivider(color = MidnightOutline)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("SHOPPING WEIGHTS", style = MaterialTheme.typography.labelSmall, color = DashOrange)
                                Text(
                                    text = "Total: ${shoppingWeights.sum()}/100",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = DashOrange,
                                    fontWeight = FontWeight.Bold
                                )
                            }

                            val updateShoppingWeight: (Int, Int) -> Unit = { idx, newVal ->
                                val next = SmartRatingEngine.rebalanceWeights(shoppingWeights, idx, newVal)
                                onSaveProfile(
                                    selectedProfile.copy(
                                        shoppingWeightItems = next[0],
                                        shoppingWeightHourly = next[1],
                                        shoppingWeightMileage = next[2],
                                        shoppingWeightPayout = next[3],
                                        shoppingWeightEfficiency = next[4],
                                        shoppingWeightFuel = next[5]
                                    )
                                )
                            }

                            RuleSlider(
                                label = "Unique item count",
                                valueText = "${shoppingWeights[0]} pts",
                                value = shoppingWeights[0].toFloat(),
                                range = 0f..100f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                onValueChange = { updateShoppingWeight(0, it.roundToInt()) }
                            )
                            RuleSlider(
                                label = "Effective hourly earnings",
                                valueText = "${shoppingWeights[1]} pts",
                                value = shoppingWeights[1].toFloat(),
                                range = 0f..100f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                onValueChange = { updateShoppingWeight(1, it.roundToInt()) }
                            )
                            RuleSlider(
                                label = "Mileage efficiency",
                                valueText = "${shoppingWeights[2]} pts",
                                value = shoppingWeights[2].toFloat(),
                                range = 0f..100f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                onValueChange = { updateShoppingWeight(2, it.roundToInt()) }
                            )
                            RuleSlider(
                                label = "Order payout",
                                valueText = "${shoppingWeights[3]} pts",
                                value = shoppingWeights[3].toFloat(),
                                range = 0f..100f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                onValueChange = { updateShoppingWeight(3, it.roundToInt()) }
                            )
                            RuleSlider(
                                label = "Shopping efficiency",
                                valueText = "${shoppingWeights[4]} pts",
                                value = shoppingWeights[4].toFloat(),
                                range = 0f..100f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                onValueChange = { updateShoppingWeight(4, it.roundToInt()) }
                            )
                            RuleSlider(
                                label = "Fuel efficiency",
                                valueText = "${shoppingWeights[5]} pts",
                                value = shoppingWeights[5].toFloat(),
                                range = 0f..100f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                onValueChange = { updateShoppingWeight(5, it.roundToInt()) }
                            )
                        }
                    }
                }
            }
        }

        item { Spacer(modifier = Modifier.height(16.dp)) }
    }

    if (showRestoreDialog) {
        AlertDialog(
            onDismissRequest = { showRestoreDialog = false },
            containerColor = MidnightCard,
            title = { Text("Restore Smart Rules Defaults?", color = MidnightTextPrimary) },
            text = {
                Text(
                    "Reset '${selectedProfile.name}' to DashWise factory defaults ($20/hr, $2.00/mi, 5 mi ideal, 70% return @ 25 mph, 22 MPG, $3.41/gal, Auto Accept 80, Auto Decline <70, Quick Shopping Protection ON, Custom Rating Balance OFF)? Your order history and other profiles stay untouched.",
                    color = MidnightTextSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onRestoreDefaults(selectedProfile)
                        showRestoreDialog = false
                    },
                    modifier = Modifier.testTag("confirm_restore_defaults"),
                    colors = ButtonDefaults.buttonColors(containerColor = DashCyan, contentColor = MidnightBackground)
                ) { Text("Restore Defaults", fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { showRestoreDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showCreateDialog) {
        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
            containerColor = MidnightCard,
            title = { Text("Create Rule Profile", color = MidnightTextPrimary) },
            text = {
                OutlinedTextField(
                    value = profileNameInput,
                    onValueChange = { profileNameInput = it },
                    label = { Text("Profile name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (profileNameInput.isNotBlank()) {
                            onCreateProfile(profileNameInput)
                            showCreateDialog = false
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = DashGreen, contentColor = MidnightBackground)
                ) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { showCreateDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showRenameDialog) {
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            containerColor = MidnightCard,
            title = { Text("Rename Profile", color = MidnightTextPrimary) },
            text = {
                OutlinedTextField(
                    value = profileNameInput,
                    onValueChange = { profileNameInput = it },
                    label = { Text("New name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (profileNameInput.isNotBlank()) {
                            onRenameProfile(selectedProfile, profileNameInput)
                            showRenameDialog = false
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = DashGreen, contentColor = MidnightBackground)
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun OptionalDecimalFilterField(
    label: String,
    value: Double?,
    testTag: String,
    onValueChange: (Double?) -> Unit
) {
    var text by remember(value) { mutableStateOf(value?.let { String.format(Locale.US, "%.2f", it).trimEnd('0').trimEnd('.') } ?: "") }
    OutlinedTextField(
        value = text,
        onValueChange = { raw ->
            text = raw
            if (raw.isBlank()) {
                onValueChange(null)
            } else {
                raw.toDoubleOrNull()?.takeIf { it > 0.0 }?.let { onValueChange(it) }
            }
        },
        label = { Text(label) },
        placeholder = { Text("Disabled (blank)") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        trailingIcon = {
            if (text.isNotEmpty()) {
                IconButton(onClick = {
                    text = ""
                    onValueChange(null)
                }) {
                    Icon(Icons.Filled.Clear, contentDescription = "Disable $label", tint = MidnightTextSecondary)
                }
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
    )
}

@Composable
private fun OptionalIntFilterField(
    label: String,
    value: Int?,
    testTag: String,
    onValueChange: (Int?) -> Unit
) {
    var text by remember(value) { mutableStateOf(value?.toString() ?: "") }
    OutlinedTextField(
        value = text,
        onValueChange = { raw ->
            text = raw.filter { it.isDigit() }
            if (text.isBlank()) {
                onValueChange(null)
            } else {
                text.toIntOrNull()?.takeIf { it > 0 }?.let { onValueChange(it) }
            }
        },
        label = { Text(label) },
        placeholder = { Text("Disabled (blank)") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        trailingIcon = {
            if (text.isNotEmpty()) {
                IconButton(onClick = {
                    text = ""
                    onValueChange(null)
                }) {
                    Icon(Icons.Filled.Clear, contentDescription = "Disable $label", tint = MidnightTextSecondary)
                }
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
    )
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MidnightTextPrimary)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MidnightTextSecondary)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag),
            colors = SwitchDefaults.colors(
                checkedThumbColor = MidnightBackground,
                checkedTrackColor = DashGreen
            )
        )
    }
}

@Composable
private fun SectionToggleButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.height(48.dp),
        shape = RoundedCornerShape(14.dp),
        contentPadding = PaddingValues(horizontal = 8.dp),
        border = BorderStroke(1.5.dp, if (selected) DashGreen else MidnightOutline),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (selected) DashGreen.copy(alpha = 0.14f) else MidnightCard,
            contentColor = if (selected) DashGreen else MidnightTextSecondary
        )
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(modifier = Modifier.width(4.dp))
        Text(label, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun RuleSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    onValueChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) MidnightTextPrimary else MidnightTextSecondary
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelMedium,
                color = if (enabled) DashGreen else MidnightTextSecondary,
                fontWeight = FontWeight.Bold
            )
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            valueRange = range,
            enabled = enabled,
            colors = SliderDefaults.colors(
                thumbColor = DashGreen,
                activeTrackColor = DashGreen,
                inactiveTrackColor = MidnightCardElevated
            )
        )
    }
}
