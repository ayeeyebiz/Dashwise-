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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.LocalShipping
import androidx.compose.material.icons.filled.Remove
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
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
import com.example.ui.theme.MidnightTextMuted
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
    onDeleteProfile: (RuleProfileEntity) -> Unit,
    onUpdateSelectedProfile: ((RuleProfileEntity) -> RuleProfileEntity) -> Unit = { transform ->
        onSaveProfile(transform(selectedProfile))
    },
    blockedMerchants: List<com.example.dashwise.model.BlockedMerchant> = emptyList(),
    onAddBlockedMerchant: (String, Boolean) -> Unit = { _, _ -> },
    onToggleBlockedMerchantAutoDecline: (String, Boolean) -> Unit = { _, _ -> },
    onRemoveBlockedMerchant: (String) -> Unit = {}
) {
    var selectedSection by remember { mutableIntStateOf(0) } // 0 = Targets & Delivery, 1 = Shopping, 2 = Filters & Weights
    var showCreateDialog by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showRestoreDialog by remember { mutableStateOf(false) }
    var profileNameInput by remember { mutableStateOf("") }

    val profileKey = selectedProfile.id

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
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                items(profiles, key = { it.id }) { profile ->
                    val isSelected = profile.id == selectedProfile.id
                    FilterChip(
                        selected = isSelected,
                        onClick = { onSelectProfile(profile.id) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("profile_chip_${profile.id}"),
                        leadingIcon = if (isSelected) {
                            {
                                Icon(
                                    imageVector = Icons.Filled.Check,
                                    contentDescription = "Active profile",
                                    tint = DashGreen,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        } else {
                            null
                        },
                        label = {
                            Text(
                                text = profile.name,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = DashGreen.copy(alpha = 0.2f),
                            selectedLabelColor = DashGreen,
                            containerColor = MidnightCardElevated,
                            labelColor = MidnightTextPrimary
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = isSelected,
                            borderColor = MidnightTextMuted.copy(alpha = 0.55f),
                            selectedBorderColor = DashGreen,
                            borderWidth = 1.dp,
                            selectedBorderWidth = 1.5.dp
                        )
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            OutlinedButton(
                onClick = { showRestoreDialog = true },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("btn_restore_defaults"),
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                border = BorderStroke(1.dp, DashCyan.copy(alpha = 0.5f))
            ) {
                Icon(Icons.Filled.RestartAlt, contentDescription = null, tint = DashCyan, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Restore Smart Rules Defaults", color = DashCyan, fontWeight = FontWeight.SemiBold, textAlign = androidx.compose.ui.text.style.TextAlign.Center, maxLines = 2)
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
                        Text(
                            text = "AUTOMATION DECISION RULES",
                            style = MaterialTheme.typography.labelMedium,
                            color = DashGreen,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        val reviewText = if (selectedProfile.autoDeclineBelowScore < selectedProfile.autoAcceptMinScore) {
                            "Review ${selectedProfile.autoDeclineBelowScore}–${selectedProfile.autoAcceptMinScore - 1}"
                        } else {
                            "No Review Band"
                        }
                        StatusPill(text = reviewText, color = DashYellow)
                    }

                    ToggleRow(
                        title = "Auto Accept (${selectedProfile.name})",
                        subtitle = if (selectedProfile.autoAcceptEnabled) {
                            "Active — accepts Smart Rules pass + score ≥ ${selectedProfile.autoAcceptMinScore}."
                        } else {
                            "Off — tap to auto-accept Smart Rules pass + score ≥ ${selectedProfile.autoAcceptMinScore}."
                        },
                        checked = selectedProfile.autoAcceptEnabled,
                        testTag = "switch_profile_auto_accept",
                        onCheckedChange = { enabled ->
                            onUpdateSelectedProfile { it.copy(autoAcceptEnabled = enabled) }
                        }
                    )

                    RuleSlider(
                        resetKey = profileKey,
                        label = "Auto Accept minimum score",
                        value = selectedProfile.autoAcceptMinScore.toFloat(),
                        range = 70f..100f,
                        stepSize = 1f,
                        showSteppers = true,
                        enabled = true,
                        sliderTestTag = "slider_auto_accept_score",
                        minusTestTag = "btn_auto_accept_minus",
                        plusTestTag = "btn_auto_accept_plus",
                        valueBadgeTestTag = "badge_auto_accept_score",
                        inputUnit = "pts",
                        formatValue = { v -> "${v.roundToInt()}–100" },
                        onValueCommit = { raw ->
                            val next = raw.roundToInt().coerceIn(70, 100)
                            onUpdateSelectedProfile { current ->
                                current.copy(
                                    autoAcceptMinScore = next,
                                    autoDeclineBelowScore = current.autoDeclineBelowScore.coerceAtMost(next)
                                )
                            }
                        }
                    )

                    HorizontalDivider(color = MidnightOutline)

                    ToggleRow(
                        title = "Auto Decline (${selectedProfile.name})",
                        subtitle = if (selectedProfile.autoDeclineEnabled) {
                            "Active — declines scores below ${selectedProfile.autoDeclineBelowScore} or hard filter failures."
                        } else {
                            "Off — tap to auto-decline scores below ${selectedProfile.autoDeclineBelowScore} or hard filter failures."
                        },
                        checked = selectedProfile.autoDeclineEnabled,
                        testTag = "switch_profile_auto_decline",
                        onCheckedChange = { enabled ->
                            onUpdateSelectedProfile { it.copy(autoDeclineEnabled = enabled) }
                        }
                    )

                    RuleSlider(
                        resetKey = profileKey,
                        label = "Auto Decline below score",
                        value = selectedProfile.autoDeclineBelowScore.toFloat(),
                        range = 30f..85f,
                        stepSize = 1f,
                        showSteppers = true,
                        enabled = true,
                        sliderTestTag = "slider_auto_decline_score",
                        minusTestTag = "btn_auto_decline_minus",
                        plusTestTag = "btn_auto_decline_plus",
                        valueBadgeTestTag = "badge_auto_decline_score",
                        inputUnit = "pts",
                        formatValue = { v -> "< ${v.roundToInt()}" },
                        onValueCommit = { raw ->
                            val next = raw.roundToInt().coerceIn(30, 85)
                            onUpdateSelectedProfile { current ->
                                current.copy(
                                    autoDeclineBelowScore = next,
                                    autoAcceptMinScore = current.autoAcceptMinScore.coerceAtLeast(next)
                                )
                            }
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
                                resetKey = profileKey,
                                label = "Effective gross hourly target",
                                value = selectedProfile.deliveryTargetHourly.toFloat(),
                                range = 12f..50f,
                                stepSize = 0.5f,
                                enabled = true,
                                inputUnit = "$/hr",
                                sliderTestTag = "slider_target_hourly",
                                minusTestTag = "btn_target_hourly_minus",
                                plusTestTag = "btn_target_hourly_plus",
                                valueBadgeTestTag = "badge_target_hourly",
                                formatValue = { v ->
                                    val snapped = (v * 2f).roundToInt() / 2.0
                                    String.format(Locale.US, "$%.2f/hr", snapped)
                                },
                                onValueCommit = { v ->
                                    val snapped = (v * 2f).roundToInt() / 2.0
                                    onUpdateSelectedProfile { it.copy(deliveryTargetHourly = snapped) }
                                }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Listed mileage target",
                                value = selectedProfile.deliveryTargetDollarsPerMile.toFloat(),
                                range = 1.0f..5.0f,
                                stepSize = 0.05f,
                                enabled = true,
                                inputUnit = "$/mi",
                                formatValue = { v ->
                                    val snapped = (v * 20f).roundToInt() / 20.0
                                    val eff = snapped / (1.0 + selectedProfile.returnTravelAdjustmentPercent.coerceAtLeast(0.0) / 100.0)
                                    String.format(Locale.US, "$%.2f/mi  (Eff: $%.2f)", snapped, eff)
                                },
                                onValueCommit = { v ->
                                    val snapped = (v * 20f).roundToInt() / 20.0
                                    onUpdateSelectedProfile { it.copy(deliveryTargetDollarsPerMile = snapped) }
                                }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Ideal listed distance",
                                value = selectedProfile.deliveryIdealDistance.toFloat(),
                                range = 1f..12f,
                                stepSize = 0.5f,
                                enabled = true,
                                inputUnit = "mi",
                                formatValue = { v ->
                                    val snapped = (v * 2f).roundToInt() / 2.0
                                    String.format(Locale.US, "%.1f mi", snapped)
                                },
                                onValueCommit = { v ->
                                    val snapped = (v * 2f).roundToInt() / 2.0
                                    onUpdateSelectedProfile { it.copy(deliveryIdealDistance = snapped) }
                                }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Fare benchmark",
                                value = selectedProfile.fareBenchmark.toFloat(),
                                range = 3f..15f,
                                stepSize = 0.25f,
                                enabled = true,
                                inputUnit = "$",
                                formatValue = { v ->
                                    val snapped = (v * 4f).roundToInt() / 4.0
                                    String.format(Locale.US, "$%.2f", snapped)
                                },
                                onValueCommit = { v ->
                                    val snapped = (v * 4f).roundToInt() / 4.0
                                    onUpdateSelectedProfile { it.copy(fareBenchmark = snapped) }
                                }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Minimum passing Smart Rating",
                                value = selectedProfile.deliveryMinSmartRating.toFloat(),
                                range = 50f..90f,
                                stepSize = 1f,
                                enabled = true,
                                inputUnit = "pts",
                                formatValue = { v -> "${v.roundToInt()}/100" },
                                onValueCommit = { v ->
                                    val snapped = v.roundToInt().coerceIn(50, 90)
                                    onUpdateSelectedProfile { it.copy(deliveryMinSmartRating = snapped) }
                                }
                            )
                        }
                    }
                }

                item {
                    MidnightCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("RETURN TRAVEL & VEHICLE FUEL", style = MaterialTheme.typography.labelMedium, color = DashCyan)

                            RuleSlider(
                                resetKey = profileKey,
                                label = "Estimated return mileage",
                                value = selectedProfile.returnTravelAdjustmentPercent.toFloat(),
                                range = 0f..100f,
                                stepSize = 5f,
                                enabled = true,
                                formatValue = { v -> "${((v / 5f).roundToInt() * 5)}%" },
                                onValueCommit = { v ->
                                    val snapped = (v / 5f).roundToInt() * 5.0
                                    onUpdateSelectedProfile { it.copy(returnTravelAdjustmentPercent = snapped) }
                                }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Estimated return speed",
                                value = selectedProfile.returnTravelSpeedMph.toFloat(),
                                range = 10f..55f,
                                stepSize = 1f,
                                enabled = true,
                                formatValue = { v -> "${v.roundToInt()} mph" },
                                onValueCommit = { v ->
                                    val snapped = v.roundToInt().toDouble()
                                    onUpdateSelectedProfile { it.copy(returnTravelSpeedMph = snapped) }
                                }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Vehicle fuel economy",
                                value = selectedProfile.vehicleMpg.toFloat(),
                                range = 10f..60f,
                                stepSize = 1f,
                                enabled = true,
                                formatValue = { v -> String.format(Locale.US, "%.0f MPG", v.roundToInt().toDouble()) },
                                onValueCommit = { v ->
                                    val mpg = v.roundToInt().toDouble().coerceAtLeast(10.0)
                                    onUpdateSelectedProfile { current ->
                                        val fuelPerMi = current.gasPricePerGallon / mpg
                                        current.copy(vehicleMpg = mpg, vehicleExpensePerMile = fuelPerMi)
                                    }
                                }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Gas price (expense reporting only)",
                                value = selectedProfile.gasPricePerGallon.toFloat(),
                                range = 1.50f..7.50f,
                                stepSize = 0.05f,
                                enabled = true,
                                formatValue = { v ->
                                    val price = (v * 100f).roundToInt() / 100.0
                                    String.format(Locale.US, "$%.2f/gal", price)
                                },
                                onValueCommit = { v ->
                                    val price = (v * 100f).roundToInt() / 100.0
                                    onUpdateSelectedProfile { current ->
                                        val fuelPerMi = price / current.vehicleMpg.coerceAtLeast(1.0)
                                        current.copy(gasPricePerGallon = price, vehicleExpensePerMile = fuelPerMi)
                                    }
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
                                onCheckedChange = { enabled ->
                                    onUpdateSelectedProfile { it.copy(quickShoppingProtectionEnabled = enabled) }
                                }
                            )

                            RuleSlider(
                                resetKey = profileKey,
                                label = "Time per unique item",
                                value = selectedProfile.shoppingMinutesPerUniqueItem.toFloat(),
                                range = 0.5f..5.0f,
                                stepSize = 0.5f,
                                enabled = true,
                                inputUnit = "min",
                                formatValue = { v ->
                                    val snapped = (v * 2f).roundToInt() / 2.0
                                    String.format(Locale.US, "%.1f min", snapped)
                                },
                                onValueCommit = { v ->
                                    val snapped = (v * 2f).roundToInt() / 2.0
                                    onUpdateSelectedProfile { it.copy(shoppingMinutesPerUniqueItem = snapped) }
                                }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Additional quantity unit time",
                                value = selectedProfile.shoppingMinutesPerAdditionalUnit.toFloat(),
                                range = 0f..2.0f,
                                stepSize = 0.25f,
                                enabled = true,
                                inputScale = 60f,
                                inputUnit = "sec",
                                formatValue = { v ->
                                    val snapped = (v * 4f).roundToInt() / 4.0
                                    "${(snapped * 60.0).roundToInt()} sec"
                                },
                                onValueCommit = { v ->
                                    val snapped = (v * 4f).roundToInt() / 4.0
                                    onUpdateSelectedProfile { it.copy(shoppingMinutesPerAdditionalUnit = snapped) }
                                }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Checkout allowance",
                                value = selectedProfile.shoppingCheckoutMinutes.toFloat(),
                                range = 0f..15f,
                                stepSize = 1f,
                                enabled = true,
                                inputUnit = "min",
                                formatValue = { v -> "${v.roundToInt()} min" },
                                onValueCommit = { v ->
                                    onUpdateSelectedProfile { it.copy(shoppingCheckoutMinutes = v.roundToInt().toDouble()) }
                                }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Max shopping duration (pre-return)",
                                value = selectedProfile.shoppingMaxDuration.toFloat(),
                                range = 20f..90f,
                                stepSize = 5f,
                                enabled = true,
                                inputUnit = "min",
                                formatValue = { v -> "${((v / 5f).roundToInt() * 5)} min" },
                                onValueCommit = { v ->
                                    onUpdateSelectedProfile { it.copy(shoppingMaxDuration = (v / 5f).roundToInt() * 5) }
                                }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Heavy-item score penalty",
                                value = selectedProfile.heavyItemPenaltyPoints.toFloat(),
                                range = 0f..30f,
                                stepSize = 1f,
                                enabled = true,
                                inputUnit = "pts",
                                formatValue = { v -> "-${v.roundToInt()} pts" },
                                onValueCommit = { v ->
                                    onUpdateSelectedProfile { it.copy(heavyItemPenaltyPoints = v.roundToInt()) }
                                }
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
                                resetKey = profileKey,
                                label = "Minimum payout ($)",
                                value = selectedProfile.filterMinPayout,
                                testTag = "filter_min_payout",
                                onValueChange = { next -> onUpdateSelectedProfile { it.copy(filterMinPayout = next) } }
                            )
                            OptionalDecimalFilterField(
                                resetKey = profileKey,
                                label = "Minimum effective hourly ($/hr)",
                                value = selectedProfile.filterMinEffectiveHourly,
                                testTag = "filter_min_hourly",
                                onValueChange = { next -> onUpdateSelectedProfile { it.copy(filterMinEffectiveHourly = next) } }
                            )
                            OptionalDecimalFilterField(
                                resetKey = profileKey,
                                label = "Minimum effective $/mile",
                                value = selectedProfile.filterMinEffectiveDpm,
                                testTag = "filter_min_dpm",
                                onValueChange = { next -> onUpdateSelectedProfile { it.copy(filterMinEffectiveDpm = next) } }
                            )
                            OptionalDecimalFilterField(
                                resetKey = profileKey,
                                label = "Maximum listed distance (mi)",
                                value = selectedProfile.filterMaxListedDistance,
                                testTag = "filter_max_distance",
                                onValueChange = { next -> onUpdateSelectedProfile { it.copy(filterMaxListedDistance = next) } }
                            )
                            OptionalIntFilterField(
                                resetKey = profileKey,
                                label = "Maximum listed duration (min)",
                                value = selectedProfile.filterMaxListedDuration,
                                testTag = "filter_max_duration",
                                onValueChange = { next -> onUpdateSelectedProfile { it.copy(filterMaxListedDuration = next) } }
                            )
                            OptionalIntFilterField(
                                resetKey = profileKey,
                                label = "Maximum shopping items",
                                value = selectedProfile.filterMaxShoppingItems,
                                testTag = "filter_max_items",
                                onValueChange = { next -> onUpdateSelectedProfile { it.copy(filterMaxShoppingItems = next) } }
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
                                onCheckedChange = { enabled ->
                                    onUpdateSelectedProfile { it.copy(customRatingBalanceEnabled = enabled) }
                                }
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
                                onUpdateSelectedProfile { current ->
                                    val base = listOf(
                                        current.deliveryWeightHourly,
                                        current.deliveryWeightMileage,
                                        current.deliveryWeightPayout,
                                        current.deliveryWeightFuel
                                    )
                                    val next = SmartRatingEngine.rebalanceWeights(base, idx, newVal)
                                    current.copy(
                                        deliveryWeightHourly = next[0],
                                        deliveryWeightMileage = next[1],
                                        deliveryWeightPayout = next[2],
                                        deliveryWeightFuel = next[3]
                                    )
                                }
                            }

                            RuleSlider(
                                resetKey = profileKey,
                                label = "Effective hourly earnings",
                                value = deliveryWeights[0].toFloat(),
                                range = 0f..100f,
                                stepSize = 1f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                inputUnit = "pts",
                                sliderTestTag = "slider_delivery_weight_hourly",
                                minusTestTag = "btn_delivery_weight_hourly_minus",
                                plusTestTag = "btn_delivery_weight_hourly_plus",
                                valueBadgeTestTag = "badge_delivery_weight_hourly",
                                formatValue = { v -> "${v.roundToInt()} pts" },
                                onValueCommit = { updateDeliveryWeight(0, it.roundToInt()) }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Mileage efficiency",
                                value = deliveryWeights[1].toFloat(),
                                range = 0f..100f,
                                stepSize = 1f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                formatValue = { v -> "${v.roundToInt()} pts" },
                                onValueCommit = { updateDeliveryWeight(1, it.roundToInt()) }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Order payout",
                                value = deliveryWeights[2].toFloat(),
                                range = 0f..100f,
                                stepSize = 1f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                formatValue = { v -> "${v.roundToInt()} pts" },
                                onValueCommit = { updateDeliveryWeight(2, it.roundToInt()) }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Fuel efficiency",
                                value = deliveryWeights[3].toFloat(),
                                range = 0f..100f,
                                stepSize = 1f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                formatValue = { v -> "${v.roundToInt()} pts" },
                                onValueCommit = { updateDeliveryWeight(3, it.roundToInt()) }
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
                                onUpdateSelectedProfile { current ->
                                    val base = listOf(
                                        current.shoppingWeightItems,
                                        current.shoppingWeightHourly,
                                        current.shoppingWeightMileage,
                                        current.shoppingWeightPayout,
                                        current.shoppingWeightEfficiency,
                                        current.shoppingWeightFuel
                                    )
                                    val next = SmartRatingEngine.rebalanceWeights(base, idx, newVal)
                                    current.copy(
                                        shoppingWeightItems = next[0],
                                        shoppingWeightHourly = next[1],
                                        shoppingWeightMileage = next[2],
                                        shoppingWeightPayout = next[3],
                                        shoppingWeightEfficiency = next[4],
                                        shoppingWeightFuel = next[5]
                                    )
                                }
                            }

                            RuleSlider(
                                resetKey = profileKey,
                                label = "Unique item count",
                                value = shoppingWeights[0].toFloat(),
                                range = 0f..100f,
                                stepSize = 1f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                formatValue = { v -> "${v.roundToInt()} pts" },
                                onValueCommit = { updateShoppingWeight(0, it.roundToInt()) }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Effective hourly earnings",
                                value = shoppingWeights[1].toFloat(),
                                range = 0f..100f,
                                stepSize = 1f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                formatValue = { v -> "${v.roundToInt()} pts" },
                                onValueCommit = { updateShoppingWeight(1, it.roundToInt()) }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Mileage efficiency",
                                value = shoppingWeights[2].toFloat(),
                                range = 0f..100f,
                                stepSize = 1f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                formatValue = { v -> "${v.roundToInt()} pts" },
                                onValueCommit = { updateShoppingWeight(2, it.roundToInt()) }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Order payout",
                                value = shoppingWeights[3].toFloat(),
                                range = 0f..100f,
                                stepSize = 1f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                formatValue = { v -> "${v.roundToInt()} pts" },
                                onValueCommit = { updateShoppingWeight(3, it.roundToInt()) }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Shopping efficiency",
                                value = shoppingWeights[4].toFloat(),
                                range = 0f..100f,
                                stepSize = 1f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                formatValue = { v -> "${v.roundToInt()} pts" },
                                onValueCommit = { updateShoppingWeight(4, it.roundToInt()) }
                            )
                            RuleSlider(
                                resetKey = profileKey,
                                label = "Fuel efficiency",
                                value = shoppingWeights[5].toFloat(),
                                range = 0f..100f,
                                stepSize = 1f,
                                enabled = selectedProfile.customRatingBalanceEnabled,
                                formatValue = { v -> "${v.roundToInt()} pts" },
                                onValueCommit = { updateShoppingWeight(5, it.roundToInt()) }
                            )
                        }
                    }
                }
            }
        }

        item {
            BlockedMerchantsCard(
                blockedMerchants = blockedMerchants,
                onAddBlockedMerchant = onAddBlockedMerchant,
                onToggleAutoDecline = onToggleBlockedMerchantAutoDecline,
                onRemoveBlockedMerchant = onRemoveBlockedMerchant
            )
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
private fun BlockedMerchantsCard(
    blockedMerchants: List<com.example.dashwise.model.BlockedMerchant>,
    onAddBlockedMerchant: (String, Boolean) -> Unit,
    onToggleAutoDecline: (String, Boolean) -> Unit,
    onRemoveBlockedMerchant: (String) -> Unit
) {
    var merchantInput by remember { mutableStateOf("") }
    var newAutoDecline by remember { mutableStateOf(true) }

    MidnightCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("blocked_merchants_card")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Block,
                        contentDescription = "Blocked merchants",
                        tint = DashRed,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "BLOCKED MERCHANTS",
                        style = MaterialTheme.typography.labelMedium,
                        color = DashRed
                    )
                }
                if (blockedMerchants.isNotEmpty()) {
                    StatusPill(text = "${blockedMerchants.size}", color = DashRed)
                }
            }

            Text(
                text = "Blocked stores are flagged in red. Toggle Auto-Decline on to decline them automatically on DoorDash & Uber Eats (Shipt stays manual).",
                style = MaterialTheme.typography.bodySmall,
                color = MidnightTextSecondary
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = merchantInput,
                    onValueChange = { merchantInput = it },
                    label = { Text("Merchant name") },
                    placeholder = { Text("e.g. Popeyes, Wingstop") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (merchantInput.isNotBlank()) {
                                onAddBlockedMerchant(merchantInput, newAutoDecline)
                                merchantInput = ""
                            }
                        }
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("input_block_merchant")
                )
                Button(
                    onClick = {
                        if (merchantInput.isNotBlank()) {
                            onAddBlockedMerchant(merchantInput, newAutoDecline)
                            merchantInput = ""
                        }
                    },
                    enabled = merchantInput.isNotBlank(),
                    modifier = Modifier
                        .heightIn(min = 52.dp)
                        .testTag("btn_add_blocked_merchant"),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = DashRed,
                        contentColor = MidnightBackground
                    )
                ) {
                    Text("Block", fontWeight = FontWeight.Bold)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Auto-decline newly blocked stores",
                    style = MaterialTheme.typography.bodySmall,
                    color = MidnightTextSecondary,
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = newAutoDecline,
                    onCheckedChange = { newAutoDecline = it },
                    modifier = Modifier.testTag("switch_new_blocked_auto_decline"),
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MidnightBackground,
                        checkedTrackColor = DashRed,
                        uncheckedThumbColor = MidnightTextSecondary,
                        uncheckedTrackColor = MidnightCardElevated
                    )
                )
            }

            if (blockedMerchants.isEmpty()) {
                Text(
                    text = "No blocked merchants yet. Add one above or tap Block inside any offer details.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MidnightTextMuted
                )
            } else {
                HorizontalDivider(color = MidnightOutline)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    blockedMerchants.forEach { item ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MidnightCardElevated,
                            border = BorderStroke(1.dp, DashRed.copy(alpha = 0.35f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MidnightTextPrimary
                                    )
                                    Text(
                                        text = if (item.autoDecline) "Auto-decline enabled" else "Flag only (no auto-tap)",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (item.autoDecline) DashRed else DashYellow
                                    )
                                }
                                Switch(
                                    checked = item.autoDecline,
                                    onCheckedChange = { enabled -> onToggleAutoDecline(item.name, enabled) },
                                    modifier = Modifier.testTag("switch_blocked_merchant_${item.name}"),
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = MidnightBackground,
                                        checkedTrackColor = DashRed,
                                        uncheckedThumbColor = MidnightTextSecondary,
                                        uncheckedTrackColor = MidnightCard
                                    )
                                )
                                IconButton(
                                    onClick = { onRemoveBlockedMerchant(item.name) },
                                    modifier = Modifier.testTag("btn_unblock_merchant_${item.name}")
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Delete,
                                        contentDescription = "Unblock ${item.name}",
                                        tint = MidnightTextSecondary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OptionalDecimalFilterField(
    resetKey: Any,
    label: String,
    value: Double?,
    testTag: String,
    onValueChange: (Double?) -> Unit
) {
    var text by remember(resetKey, value) {
        mutableStateOf(value?.let { String.format(Locale.US, "%.2f", it).trimEnd('0').trimEnd('.') } ?: "")
    }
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
    resetKey: Any,
    label: String,
    value: Int?,
    testTag: String,
    onValueChange: (Int?) -> Unit
) {
    var text by remember(resetKey, value) { mutableStateOf(value?.toString() ?: "") }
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
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .clickable { onCheckedChange(!checked) }
                .padding(end = 12.dp, top = 4.dp, bottom = 4.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MidnightTextPrimary)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MidnightTextSecondary)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag),
            colors = SwitchDefaults.colors(
                checkedThumbColor = MidnightBackground,
                checkedTrackColor = DashGreen,
                checkedBorderColor = DashGreen,
                uncheckedThumbColor = MidnightTextPrimary,
                uncheckedTrackColor = MidnightCardElevated,
                uncheckedBorderColor = MidnightTextMuted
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
        modifier = modifier.heightIn(min = 48.dp),
        shape = RoundedCornerShape(14.dp),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 10.dp),
        border = BorderStroke(1.5.dp, if (selected) DashGreen else MidnightOutline),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (selected) DashGreen.copy(alpha = 0.14f) else MidnightCard,
            contentColor = if (selected) DashGreen else MidnightTextSecondary
        )
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = label,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            maxLines = 2
        )
    }
}

@Composable
private fun RuleSlider(
    resetKey: Any,
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    enabled: Boolean,
    formatValue: (Float) -> String,
    onValueCommit: (Float) -> Unit,
    stepSize: Float = 1f,
    showSteppers: Boolean = true,
    allowDirectInput: Boolean = true,
    inputScale: Float = 1f,
    inputUnit: String = "",
    sliderTestTag: String? = null,
    minusTestTag: String? = null,
    plusTestTag: String? = null,
    valueBadgeTestTag: String? = null
) {
    val clampedExternal = value.coerceIn(range.start, range.endInclusive)
    var isDragging by remember(resetKey) { mutableStateOf(false) }
    var sliderPosition by remember(resetKey) { mutableFloatStateOf(clampedExternal) }
    var lastCommitted by remember(resetKey) { mutableFloatStateOf(clampedExternal) }
    var showNumberDialog by remember(resetKey) { mutableStateOf(false) }
    var numberInputText by remember(resetKey) { mutableStateOf("") }

    LaunchedEffect(clampedExternal, isDragging) {
        if (!isDragging) {
            sliderPosition = clampedExternal
            lastCommitted = clampedExternal
        }
    }

    fun snapValue(raw: Float): Float {
        val clamped = raw.coerceIn(range.start, range.endInclusive)
        if (stepSize <= 0f) return clamped
        val steps = ((clamped - range.start) / stepSize).roundToInt()
        return (range.start + steps * stepSize).coerceIn(range.start, range.endInclusive)
    }

    fun formatEditableNumber(v: Float): String {
        val scaled = v * inputScale
        val scaledStep = stepSize * inputScale
        return when {
            scaledStep >= 1f && kotlin.math.abs(scaled - scaled.roundToInt()) < 0.001f ->
                scaled.roundToInt().toString()
            scaledStep >= 0.1f -> String.format(Locale.US, "%.1f", scaled)
            else -> String.format(Locale.US, "%.2f", scaled)
        }
    }

    fun commitTypedInput() {
        val parsed = numberInputText.trim().toFloatOrNull()
        if (parsed != null) {
            val unscaled = if (inputScale != 0f) parsed / inputScale else parsed
            val next = snapValue(unscaled)
            sliderPosition = next
            lastCommitted = next
            onValueCommit(next)
        }
        showNumberDialog = false
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) MidnightTextPrimary else MidnightTextSecondary,
                modifier = Modifier.weight(1f).padding(end = 8.dp)
            )
            if (allowDirectInput) {
                Surface(
                    onClick = {
                        numberInputText = formatEditableNumber(sliderPosition)
                        showNumberDialog = true
                    },
                    enabled = enabled,
                    shape = RoundedCornerShape(10.dp),
                    color = if (enabled) MidnightCardElevated else MidnightCard,
                    border = BorderStroke(
                        1.dp,
                        if (enabled) DashGreen.copy(alpha = 0.45f) else MidnightOutline
                    ),
                    modifier = if (valueBadgeTestTag != null) Modifier.testTag(valueBadgeTestTag) else Modifier
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = formatValue(sliderPosition),
                            style = MaterialTheme.typography.labelLarge,
                            color = if (enabled) DashGreen else MidnightTextSecondary,
                            fontWeight = FontWeight.Bold
                        )
                        if (enabled) {
                            Icon(
                                imageVector = Icons.Filled.Edit,
                                contentDescription = "Type exact value for $label",
                                tint = DashGreen.copy(alpha = 0.8f),
                                modifier = Modifier.size(12.dp)
                            )
                        }
                    }
                }
            } else {
                Text(
                    text = formatValue(sliderPosition),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (enabled) DashGreen else MidnightTextSecondary,
                    fontWeight = FontWeight.Bold
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showSteppers) {
                IconButton(
                    onClick = {
                        val next = snapValue(sliderPosition - stepSize)
                        sliderPosition = next
                        lastCommitted = next
                        onValueCommit(next)
                    },
                    enabled = enabled && sliderPosition > range.start,
                    modifier = if (minusTestTag != null) Modifier.testTag(minusTestTag) else Modifier
                ) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MidnightCardElevated,
                        border = BorderStroke(1.dp, MidnightOutline)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Remove,
                            contentDescription = "Decrease $label",
                            tint = if (enabled && sliderPosition > range.start) MidnightTextPrimary else MidnightTextMuted,
                            modifier = Modifier.padding(6.dp).size(18.dp)
                        )
                    }
                }
            }

            Slider(
                value = sliderPosition.coerceIn(range.start, range.endInclusive),
                onValueChange = { raw ->
                    isDragging = true
                    sliderPosition = raw.coerceIn(range.start, range.endInclusive)
                    val snapped = snapValue(raw)
                    if (snapped != lastCommitted) {
                        lastCommitted = snapped
                        onValueCommit(snapped)
                    }
                },
                onValueChangeFinished = {
                    val snapped = snapValue(sliderPosition)
                    sliderPosition = snapped
                    isDragging = false
                    if (snapped != lastCommitted) {
                        lastCommitted = snapped
                        onValueCommit(snapped)
                    }
                },
                valueRange = range,
                enabled = enabled,
                modifier = (if (sliderTestTag != null) Modifier.testTag(sliderTestTag) else Modifier)
                    .weight(1f),
                colors = SliderDefaults.colors(
                    thumbColor = DashGreen,
                    activeTrackColor = DashGreen,
                    inactiveTrackColor = MidnightCardElevated,
                    disabledThumbColor = MidnightTextMuted,
                    disabledActiveTrackColor = MidnightTextMuted,
                    disabledInactiveTrackColor = MidnightCardElevated
                )
            )

            if (showSteppers) {
                IconButton(
                    onClick = {
                        val next = snapValue(sliderPosition + stepSize)
                        sliderPosition = next
                        lastCommitted = next
                        onValueCommit(next)
                    },
                    enabled = enabled && sliderPosition < range.endInclusive,
                    modifier = if (plusTestTag != null) Modifier.testTag(plusTestTag) else Modifier
                ) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MidnightCardElevated,
                        border = BorderStroke(1.dp, MidnightOutline)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = "Increase $label",
                            tint = if (enabled && sliderPosition < range.endInclusive) MidnightTextPrimary else MidnightTextMuted,
                            modifier = Modifier.padding(6.dp).size(18.dp)
                        )
                    }
                }
            }
        }
    }

    if (showNumberDialog) {
        val minDisplay = formatEditableNumber(range.start)
        val maxDisplay = formatEditableNumber(range.endInclusive)
        val unitSuffix = if (inputUnit.isNotBlank()) " $inputUnit" else ""
        val isIntegerOnly = (stepSize * inputScale) >= 1f
        AlertDialog(
            onDismissRequest = { showNumberDialog = false },
            properties = DialogProperties(decorFitsSystemWindows = true),
            containerColor = MidnightCard,
            title = { Text(label, color = MidnightTextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Enter a value between $minDisplay and $maxDisplay$unitSuffix",
                        style = MaterialTheme.typography.bodySmall,
                        color = MidnightTextSecondary
                    )
                    OutlinedTextField(
                        value = numberInputText,
                        onValueChange = { raw ->
                            val filtered = if (isIntegerOnly) {
                                raw.filter { it.isDigit() }
                            } else {
                                var sawDot = false
                                buildString {
                                    for (ch in raw) {
                                        if (ch.isDigit()) append(ch)
                                        else if (ch == '.' && !sawDot) {
                                            sawDot = true
                                            append(ch)
                                        }
                                    }
                                }
                            }
                            numberInputText = filtered
                        },
                        singleLine = true,
                        label = { Text(if (inputUnit.isNotBlank()) "Value ($inputUnit)" else "Value") },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = if (isIntegerOnly) KeyboardType.Number else KeyboardType.Decimal,
                            imeAction = ImeAction.Done
                        ),
                        keyboardActions = KeyboardActions(onDone = { commitTypedInput() }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("slider_numeric_input_field")
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = { commitTypedInput() },
                    enabled = numberInputText.trim().toFloatOrNull() != null,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = DashGreen,
                        contentColor = MidnightBackground
                    ),
                    modifier = Modifier.testTag("btn_slider_numeric_apply")
                ) {
                    Text("Apply", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showNumberDialog = false }) {
                    Text("Cancel", color = MidnightTextSecondary)
                }
            }
        )
    }
}
