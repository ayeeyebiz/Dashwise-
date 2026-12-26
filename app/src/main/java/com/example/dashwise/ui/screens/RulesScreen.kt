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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.LocalShipping
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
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
import androidx.compose.ui.unit.dp
import com.example.dashwise.data.db.RuleProfileEntity
import com.example.dashwise.ui.components.MidnightCard
import com.example.ui.theme.DashGreen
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
    onCreateProfile: (String) -> Unit,
    onDuplicateProfile: (RuleProfileEntity) -> Unit,
    onRenameProfile: (RuleProfileEntity, String) -> Unit,
    onDeleteProfile: (RuleProfileEntity) -> Unit
) {
    var selectedSection by remember { mutableIntStateOf(0) } // 0 = Delivery, 1 = Shopping
    var showCreateDialog by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var profileNameInput by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MidnightBackground)
            .testTag("rules_screen_list"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Profile Selector & Management
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "RULE PROFILES",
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
        }

        // Custom Rules Toggle & Per-Profile Automation Toggles
        item {
            MidnightCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ToggleRow(
                        title = "Use Custom Rules",
                        subtitle = if (selectedProfile.useCustomRules) {
                            "Evaluating offers with custom sliders below"
                        } else {
                            "Off — using default Smart Rating ($2/mi, $25/hr, ≤5 mi)"
                        },
                        checked = selectedProfile.useCustomRules,
                        testTag = "switch_custom_rules",
                        onCheckedChange = { onSaveProfile(selectedProfile.copy(useCustomRules = it)) }
                    )
                    ToggleRow(
                        title = "Profile Auto-Accept",
                        subtitle = "Allow automatic acceptance for '${selectedProfile.name}'",
                        checked = selectedProfile.autoAcceptEnabled,
                        testTag = "switch_profile_auto_accept",
                        onCheckedChange = { onSaveProfile(selectedProfile.copy(autoAcceptEnabled = it)) }
                    )
                    ToggleRow(
                        title = "Profile Auto-Decline",
                        subtitle = "Allow automatic decline for '${selectedProfile.name}'",
                        checked = selectedProfile.autoDeclineEnabled,
                        testTag = "switch_profile_auto_decline",
                        onCheckedChange = { onSaveProfile(selectedProfile.copy(autoDeclineEnabled = it)) }
                    )
                }
            }
        }

        // Delivery vs Shopping Section Selector
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                SectionToggleButton(
                    label = "Delivery Rules",
                    icon = Icons.Filled.LocalShipping,
                    selected = selectedSection == 0,
                    onClick = { selectedSection = 0 },
                    modifier = Modifier.weight(1f).testTag("tab_delivery_rules")
                )
                SectionToggleButton(
                    label = "Shopping Rules",
                    icon = Icons.Filled.ShoppingCart,
                    selected = selectedSection == 1,
                    onClick = { selectedSection = 1 },
                    modifier = Modifier.weight(1f).testTag("tab_shopping_rules")
                )
            }
        }

        if (!selectedProfile.useCustomRules) {
            item {
                MidnightCard(
                    modifier = Modifier.fillMaxWidth(),
                    borderColor = DashYellow.copy(alpha = 0.4f)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "Intelligent Default Engine Active",
                            style = MaterialTheme.typography.titleMedium,
                            color = DashYellow,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Custom rule sliders are paused for '${selectedProfile.name}'. DashWise evaluates offers using balanced Smart Rating weights (35% Hourly, 30% $/mi, 15% Distance, 10% Payout, 10% Complexity). Turn on 'Use Custom Rules' above to apply your own thresholds.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MidnightTextSecondary
                        )
                    }
                }
            }
        }

        if (selectedSection == 0) {
            // Delivery Rules Sliders
            item {
                MidnightCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("DELIVERY TARGETS & LIMITS", style = MaterialTheme.typography.labelMedium, color = DashGreen)

                        RuleSlider(
                            label = "Minimum payout",
                            valueText = String.format(Locale.US, "$%.2f", selectedProfile.deliveryMinPayout),
                            value = selectedProfile.deliveryMinPayout.toFloat(),
                            range = 3f..25f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(deliveryMinPayout = (it * 4).roundToInt() / 4.0)) }
                        )
                        RuleSlider(
                            label = "Target dollars per mile",
                            valueText = String.format(Locale.US, "$%.2f/mi", selectedProfile.deliveryTargetDollarsPerMile),
                            value = selectedProfile.deliveryTargetDollarsPerMile.toFloat(),
                            range = 1f..5f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(deliveryTargetDollarsPerMile = (it * 20).roundToInt() / 20.0)) }
                        )
                        RuleSlider(
                            label = "Target hourly earnings",
                            valueText = String.format(Locale.US, "$%.0f/hr", selectedProfile.deliveryTargetHourly),
                            value = selectedProfile.deliveryTargetHourly.toFloat(),
                            range = 15f..55f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(deliveryTargetHourly = it.roundToInt().toDouble())) }
                        )
                        RuleSlider(
                            label = "Ideal distance",
                            valueText = String.format(Locale.US, "%.1f mi", selectedProfile.deliveryIdealDistance),
                            value = selectedProfile.deliveryIdealDistance.toFloat(),
                            range = 1f..15f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(deliveryIdealDistance = (it * 2).roundToInt() / 2.0)) }
                        )
                        RuleSlider(
                            label = "Maximum distance (hard limit)",
                            valueText = String.format(Locale.US, "%.1f mi", selectedProfile.deliveryMaxDistance),
                            value = selectedProfile.deliveryMaxDistance.toFloat(),
                            range = 2f..30f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(deliveryMaxDistance = (it * 2).roundToInt() / 2.0)) }
                        )
                        RuleSlider(
                            label = "Ideal duration",
                            valueText = "${selectedProfile.deliveryIdealDuration} min",
                            value = selectedProfile.deliveryIdealDuration.toFloat(),
                            range = 10f..45f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(deliveryIdealDuration = it.roundToInt())) }
                        )
                        RuleSlider(
                            label = "Maximum duration (hard limit)",
                            valueText = "${selectedProfile.deliveryMaxDuration} min",
                            value = selectedProfile.deliveryMaxDuration.toFloat(),
                            range = 15f..90f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(deliveryMaxDuration = it.roundToInt())) }
                        )
                        RuleSlider(
                            label = "Maximum pickup count",
                            valueText = "${selectedProfile.deliveryMaxPickups}",
                            value = selectedProfile.deliveryMaxPickups.toFloat(),
                            range = 1f..4f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(deliveryMaxPickups = it.roundToInt())) }
                        )
                        RuleSlider(
                            label = "Maximum drop-off count",
                            valueText = "${selectedProfile.deliveryMaxDropoffs}",
                            value = selectedProfile.deliveryMaxDropoffs.toFloat(),
                            range = 1f..4f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(deliveryMaxDropoffs = it.roundToInt())) }
                        )
                        RuleSlider(
                            label = "Minimum Smart Rating",
                            valueText = "${selectedProfile.deliveryMinSmartRating}/100",
                            value = selectedProfile.deliveryMinSmartRating.toFloat(),
                            range = 40f..95f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(deliveryMinSmartRating = it.roundToInt())) }
                        )
                        RuleSlider(
                            label = "Vehicle operating expense / mile",
                            valueText = String.format(Locale.US, "$%.2f/mi", selectedProfile.vehicleExpensePerMile),
                            value = selectedProfile.vehicleExpensePerMile.toFloat(),
                            range = 0.10f..1.00f,
                            enabled = true,
                            onValueChange = { onSaveProfile(selectedProfile.copy(vehicleExpensePerMile = (it * 100).roundToInt() / 100.0)) }
                        )
                        RuleSlider(
                            label = "Return travel mileage adjustment",
                            valueText = "+${selectedProfile.returnTravelAdjustmentPercent.roundToInt()}%",
                            value = selectedProfile.returnTravelAdjustmentPercent.toFloat(),
                            range = 0f..100f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(returnTravelAdjustmentPercent = (it / 5f).roundToInt() * 5.0)) }
                        )
                    }
                }
            }
        } else {
            // Shopping Rules Sliders
            item {
                MidnightCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("SHOPPING TARGETS & LIMITS", style = MaterialTheme.typography.labelMedium, color = DashGreen)

                        RuleSlider(
                            label = "Minimum shopping payout",
                            valueText = String.format(Locale.US, "$%.2f", selectedProfile.shoppingMinPayout),
                            value = selectedProfile.shoppingMinPayout.toFloat(),
                            range = 5f..40f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(shoppingMinPayout = (it * 4).roundToInt() / 4.0)) }
                        )
                        RuleSlider(
                            label = "Target shopping hourly",
                            valueText = String.format(Locale.US, "$%.0f/hr", selectedProfile.shoppingTargetHourly),
                            value = selectedProfile.shoppingTargetHourly.toFloat(),
                            range = 18f..60f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(shoppingTargetHourly = it.roundToInt().toDouble())) }
                        )
                        RuleSlider(
                            label = "Target shopping $/mile",
                            valueText = String.format(Locale.US, "$%.2f/mi", selectedProfile.shoppingTargetDollarsPerMile),
                            value = selectedProfile.shoppingTargetDollarsPerMile.toFloat(),
                            range = 1f..5f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(shoppingTargetDollarsPerMile = (it * 20).roundToInt() / 20.0)) }
                        )
                        RuleSlider(
                            label = "Ideal shopping mileage",
                            valueText = String.format(Locale.US, "%.1f mi", selectedProfile.shoppingIdealMileage),
                            value = selectedProfile.shoppingIdealMileage.toFloat(),
                            range = 1f..12f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(shoppingIdealMileage = (it * 2).roundToInt() / 2.0)) }
                        )
                        RuleSlider(
                            label = "Maximum shopping mileage",
                            valueText = String.format(Locale.US, "%.1f mi", selectedProfile.shoppingMaxMileage),
                            value = selectedProfile.shoppingMaxMileage.toFloat(),
                            range = 2f..25f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(shoppingMaxMileage = (it * 2).roundToInt() / 2.0)) }
                        )
                        RuleSlider(
                            label = "Ideal item count",
                            valueText = "${selectedProfile.shoppingIdealItemCount} items",
                            value = selectedProfile.shoppingIdealItemCount.toFloat(),
                            range = 1f..40f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(shoppingIdealItemCount = it.roundToInt())) }
                        )
                        RuleSlider(
                            label = "Maximum item count",
                            valueText = "${selectedProfile.shoppingMaxItemCount} items",
                            value = selectedProfile.shoppingMaxItemCount.toFloat(),
                            range = 5f..80f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(shoppingMaxItemCount = it.roundToInt())) }
                        )
                        RuleSlider(
                            label = "Maximum unit count",
                            valueText = "${selectedProfile.shoppingMaxUnitCount} units",
                            value = selectedProfile.shoppingMaxUnitCount.toFloat(),
                            range = 5f..120f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(shoppingMaxUnitCount = it.roundToInt())) }
                        )
                        RuleSlider(
                            label = "Maximum shopping duration",
                            valueText = "${selectedProfile.shoppingMaxDuration} min",
                            value = selectedProfile.shoppingMaxDuration.toFloat(),
                            range = 15f..120f,
                            enabled = selectedProfile.useCustomRules,
                            onValueChange = { onSaveProfile(selectedProfile.copy(shoppingMaxDuration = it.roundToInt())) }
                        )
                    }
                }
            }
        }

        item { Spacer(modifier = Modifier.height(16.dp)) }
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
        border = BorderStroke(1.5.dp, if (selected) DashGreen else MidnightOutline),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (selected) DashGreen.copy(alpha = 0.14f) else MidnightCard,
            contentColor = if (selected) DashGreen else MidnightTextSecondary
        )
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(modifier = Modifier.width(6.dp))
        Text(label, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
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
