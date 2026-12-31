package com.example.dashwise.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.dashwise.data.BackupStatus
import com.example.dashwise.data.db.DiagnosticSessionEntity
import com.example.dashwise.data.db.LifecycleEventEntity
import com.example.dashwise.model.AutomationMode
import com.example.dashwise.model.DashWiseSettings
import com.example.dashwise.services.LiveServiceStatus
import com.example.dashwise.ui.components.MetricPill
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun LiveSetupScreen(
    settings: DashWiseSettings,
    liveServiceStatus: LiveServiceStatus,
    activeDiagnosticSession: DiagnosticSessionEntity?,
    diagnosticSessions: List<DiagnosticSessionEntity>,
    recentEvents: List<LifecycleEventEntity>,
    onRefreshServiceStatus: () -> Unit,
    onSetAutomationMode: (AutomationMode) -> Unit,
    onUpdateSettings: ((DashWiseSettings) -> DashWiseSettings) -> Unit,
    onScanOfferScreenshot: () -> Unit,
    onStartDiagnosticSession: () -> Unit,
    onEndDiagnosticSession: () -> Unit,
    onCopyDiagnosticReport: (DiagnosticSessionEntity) -> Unit,
    onPreviewAutoAcceptSound: () -> Unit = {},
    onPreviewAutoDeclineSound: () -> Unit = {},
    backupStatus: BackupStatus = BackupStatus(),
    onBackupNow: () -> Unit = {},
    onExportBackup: () -> Unit = {},
    onRestoreBackup: () -> Unit = {}
) {
    var showPerformanceMonitor by remember { mutableStateOf(false) }

    if (showPerformanceMonitor) {
        BackHandler { showPerformanceMonitor = false }
        PerformanceMonitorSubScreen(
            activeSession = activeDiagnosticSession,
            sessions = diagnosticSessions,
            recentEvents = recentEvents,
            onBack = { showPerformanceMonitor = false },
            onStartSession = onStartDiagnosticSession,
            onEndSession = onEndDiagnosticSession,
            onCopyReport = onCopyDiagnosticReport
        )
        return
    }

    val context = LocalContext.current
    var notifPermissionGranted by remember {
        mutableStateOf(isPostNotificationsGranted(context))
    }
    val notifLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        notifPermissionGranted = granted
        onRefreshServiceStatus()
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MidnightBackground)
            .testTag("live_setup_list"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Setup & Permission Status Cards (honest live runtime status — never fakes Connected/Running)
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "LIVE ANDROID PERMISSIONS & SERVICES",
                    style = MaterialTheme.typography.labelMedium,
                    color = MidnightTextSecondary,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                OutlinedButton(
                    onClick = {
                        notifPermissionGranted = isPostNotificationsGranted(context)
                        onRefreshServiceStatus()
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Text("Refresh", color = DashCyan, textAlign = TextAlign.Center, maxLines = 2)
                }
            }
        }

        item {
            SetupStatusCard(
                title = "1. Accessibility Service",
                subtitle = "Reads live DoorDash, Uber Eats, and Shipt offers and dispatches verified Accept/Decline actions.",
                statusText = if (liveServiceStatus.accessibilityConnected) "Connected" else "Off",
                isEnabled = liveServiceStatus.accessibilityConnected,
                actionLabel = "Open Accessibility Settings",
                icon = Icons.Filled.Security,
                onAction = { openSettingsSafe(context, Settings.ACTION_ACCESSIBILITY_SETTINGS) }
            )
        }

        item {
            SetupStatusCard(
                title = "2. Notification Access",
                subtitle = "Wakes live offer capture immediately and reconciles post-delivery additional tip alerts.",
                statusText = if (liveServiceStatus.notificationListenerConnected) "Connected" else "Off",
                isEnabled = liveServiceStatus.notificationListenerConnected,
                actionLabel = "Open Notification Access",
                icon = Icons.Filled.Notifications,
                onAction = { openSettingsSafe(context, Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) }
            )
        }

        item {
            SetupStatusCard(
                title = "3. Floating Overlay Access",
                subtitle = "Displays the color-coded Smart Rating card on top of DoorDash without blocking navigation.",
                statusText = if (liveServiceStatus.overlayPermissionGranted) "Enabled" else "Off",
                isEnabled = liveServiceStatus.overlayPermissionGranted,
                actionLabel = "Open Overlay Settings",
                icon = Icons.Filled.Warning,
                onAction = { openOverlaySettings(context) }
            )
        }

        item {
            SetupStatusCard(
                title = "4. Battery Optimization",
                subtitle = "Unrestricted battery mode keeps live offer recognition fast and uninterrupted on Pixel 9a.",
                statusText = if (liveServiceStatus.batteryUnrestricted) "Unrestricted" else "Optimized",
                isEnabled = liveServiceStatus.batteryUnrestricted,
                actionLabel = "Open Battery Settings",
                icon = Icons.Filled.BatteryChargingFull,
                onAction = { openBatterySettings(context) }
            )
        }

        item {
            SetupStatusCard(
                title = "5. Automatic Screen Capture (OCR Fallback)",
                subtitle = "On Android 11+ (Pixel 9a), Accessibility takeScreenshot runs ML Kit OCR automatically when accessibility text is incomplete.",
                statusText = if (liveServiceStatus.screenCaptureCapable) "Ready (API 30+)" else "Requires Accessibility",
                isEnabled = liveServiceStatus.screenCaptureCapable,
                actionLabel = "Manual OCR Scan",
                icon = Icons.Filled.DocumentScanner,
                onAction = onScanOfferScreenshot
            )
        }

        item {
            val running = liveServiceStatus.isCapturePipelineRunning && !settings.isPaused
            SetupStatusCard(
                title = "6. Capture Service Status",
                subtitle = if (running) {
                    val activePlat = liveServiceStatus.activePlatform?.displayName
                    if (activePlat != null) "Monitoring $activePlat in foreground." else "Connected and waiting for delivery platform window."
                } else if (settings.isPaused) {
                    "Automation and live capture are paused."
                } else {
                    "Enable Accessibility Service above to start live automatic offer recognition."
                },
                statusText = when {
                    running -> "Running"
                    settings.isPaused -> "Paused"
                    else -> "Stopped"
                },
                isEnabled = running,
                actionLabel = "Performance Monitor",
                icon = Icons.Filled.Speed,
                onAction = { showPerformanceMonitor = true }
            )
        }

        if (!notifPermissionGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            item {
                SetupStatusCard(
                    title = "Local Alert Notifications",
                    subtitle = "Optional permission so DashWise can show local status notifications.",
                    statusText = "Off",
                    isEnabled = false,
                    actionLabel = "Grant Notification Permission",
                    icon = Icons.Filled.Notifications,
                    onAction = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
                )
            }
        }

        // 2. Automation Modes
        item {
            Text(
                text = "AUTOMATION MODE",
                style = MaterialTheme.typography.labelMedium,
                color = MidnightTextSecondary,
                modifier = Modifier.padding(top = 4.dp)
            )
        }

        item {
            MidnightCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val modes = listOf(
                        AutomationMode.MONITORING_ONLY,
                        AutomationMode.AUTO_ACCEPT,
                        AutomationMode.AUTO_DECLINE,
                        AutomationMode.FULL_AUTOMATION
                    )
                    modes.chunked(2).forEach { rowModes ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            rowModes.forEach { mode ->
                                val selected = !settings.isPaused && settings.automationMode == mode
                                OutlinedButton(
                                    onClick = { onSetAutomationMode(mode) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("mode_${mode.name.lowercase()}"),
                                    shape = RoundedCornerShape(12.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                                    border = BorderStroke(1.5.dp, if (selected) DashGreen else MidnightOutline),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        containerColor = if (selected) DashGreen.copy(alpha = 0.16f) else MidnightCardElevated,
                                        contentColor = if (selected) DashGreen else MidnightTextSecondary
                                    )
                                ) {
                                    Text(
                                        text = when (mode) {
                                            AutomationMode.MONITORING_ONLY -> "Monitoring Only"
                                            AutomationMode.AUTO_ACCEPT -> "Auto Accept"
                                            AutomationMode.AUTO_DECLINE -> "Auto Decline"
                                            AutomationMode.FULL_AUTOMATION -> "Full Auto"
                                            AutomationMode.PAUSED -> "Paused"
                                        },
                                        style = MaterialTheme.typography.labelLarge,
                                        textAlign = TextAlign.Center,
                                        maxLines = 2
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))
                    SetupToggleRow(
                        title = "Pause All Automation",
                        subtitle = "Immediately halts automated decisions while keeping monitoring available",
                        checked = settings.isPaused,
                        onCheckedChange = { paused -> onUpdateSettings { it.copy(isPaused = paused) } }
                    )
                }
            }
        }

        // 2b. Multi-App Cross-Pause (DoorDash <-> Uber Driver)
        item {
            MidnightCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("multi_app_auto_pause_card"),
                borderColor = DashCyan.copy(alpha = 0.35f)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "MULTI-APP AUTO-PAUSE",
                        style = MaterialTheme.typography.labelMedium,
                        color = DashCyan
                    )

                    SetupToggleRow(
                        title = "Pause DoorDash on Uber delivery",
                        subtitle = "Automatically opens DoorDash, taps Pause Orders (never End Dash), and returns to Uber Driver",
                        checked = settings.autoPauseDoorDashOnUber,
                        onCheckedChange = { enabled ->
                            onUpdateSettings { it.copy(autoPauseDoorDashOnUber = enabled) }
                        },
                        testTag = "toggle_auto_pause_dd_on_uber"
                    )

                    SetupToggleRow(
                        title = "Stop Uber requests on DoorDash delivery",
                        subtitle = "Automatically stops new Uber Driver requests or goes offline, then returns to DoorDash",
                        checked = settings.autoStopUberOnDoorDash,
                        onCheckedChange = { enabled ->
                            onUpdateSettings { it.copy(autoStopUberOnDoorDash = enabled) }
                        },
                        testTag = "toggle_auto_stop_uber_on_dd"
                    )

                    SetupToggleRow(
                        title = "Pause DoorDash & Uber on Shipt order",
                        subtitle = "Automatically pauses DoorDash and stops Uber Driver requests after claiming a Shipt order, then returns to Shipt",
                        checked = settings.autoPauseOtherAppsOnShipt,
                        onCheckedChange = { enabled ->
                            onUpdateSettings { it.copy(autoPauseOtherAppsOnShipt = enabled) }
                        },
                        testTag = "toggle_auto_pause_others_on_shipt"
                    )

                    SetupToggleRow(
                        title = "Auto-resume paused apps when done",
                        subtitle = "Automatically resumes paused DoorDash or Uber Driver apps after verified delivery completion",
                        checked = settings.autoResumeOtherAppAfterDelivery,
                        onCheckedChange = { enabled ->
                            onUpdateSettings { it.copy(autoResumeOtherAppAfterDelivery = enabled) }
                        },
                        testTag = "toggle_auto_resume_other_app"
                    )
                }
            }
        }

        // 3. Automation, Tracking & Audio Controls
        item {
            MidnightCard(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("CONTROLS & AUDIO ALERTS", style = MaterialTheme.typography.labelMedium, color = DashGreen)

                    SetupToggleRow(
                        title = "Automatic decline confirmation",
                        subtitle = "Verify and confirm decline dialog + dual foreground exit checks",
                        checked = settings.autoDeclineConfirmation,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(autoDeclineConfirmation = v) } }
                    )
                    SetupToggleRow(
                        title = "Automatic acceptance verification",
                        subtitle = "Record Accepted only after positive pickup transition evidence",
                        checked = settings.autoAcceptanceVerification,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(autoAcceptanceVerification = v) } }
                    )
                    SetupToggleRow(
                        title = "Delivery completion tracking",
                        subtitle = "Track single, stacked, photo, handoff, PIN & signature workflows",
                        checked = settings.deliveryCompletionTracking,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(deliveryCompletionTracking = v) } }
                    )
                    SetupToggleRow(
                        title = "Add-on recognition",
                        subtitle = "Rate incremental route offers and link to active session",
                        checked = settings.addOnRecognition,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(addOnRecognition = v) } }
                    )
                    SetupToggleRow(
                        title = "Offer & Auto-Accept sounds",
                        subtitle = "Cash register ka-ching on Auto Accept & positive chime for 80+ offers",
                        checked = settings.offerSoundsEnabled,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(offerSoundsEnabled = v) } }
                    )
                    SetupToggleRow(
                        title = "Warning & Auto-Decline sounds",
                        subtitle = "Negative failure sound on Auto Decline & warning tone below 60",
                        checked = settings.warningSoundsEnabled,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(warningSoundsEnabled = v) } }
                    )
                    Column {
                        var isDraggingVolume by remember { mutableStateOf(false) }
                        var volumeSlider by remember { mutableFloatStateOf(settings.soundVolume.coerceIn(0f, 1f)) }
                        var showVolumeInputDialog by remember { mutableStateOf(false) }
                        var volumeInputText by remember { mutableStateOf("") }
                        LaunchedEffect(settings.soundVolume, isDraggingVolume) {
                            if (!isDraggingVolume) {
                                volumeSlider = settings.soundVolume.coerceIn(0f, 1f)
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Alert sound volume", style = MaterialTheme.typography.bodyMedium, color = MidnightTextPrimary)
                            Surface(
                                onClick = {
                                    volumeInputText = (volumeSlider * 100f).roundToInt().toString()
                                    showVolumeInputDialog = true
                                },
                                shape = RoundedCornerShape(10.dp),
                                color = MidnightCardElevated,
                                border = BorderStroke(1.dp, DashGreen.copy(alpha = 0.45f)),
                                modifier = Modifier.testTag("badge_sound_volume")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = "${(volumeSlider * 100f).roundToInt()}%",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = DashGreen,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Icon(
                                        imageVector = Icons.Filled.Edit,
                                        contentDescription = "Type exact alert sound volume",
                                        tint = DashGreen.copy(alpha = 0.8f),
                                        modifier = Modifier.size(12.dp)
                                    )
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(
                                onClick = {
                                    val next = ((volumeSlider * 20f).roundToInt() - 1).coerceIn(0, 20) / 20f
                                    volumeSlider = next
                                    onUpdateSettings { it.copy(soundVolume = next) }
                                },
                                enabled = volumeSlider > 0f,
                                modifier = Modifier.testTag("btn_volume_minus")
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MidnightCardElevated,
                                    border = BorderStroke(1.dp, MidnightOutline)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Remove,
                                        contentDescription = "Decrease alert sound volume",
                                        tint = if (volumeSlider > 0f) MidnightTextPrimary else MidnightTextMuted,
                                        modifier = Modifier.padding(6.dp).size(18.dp)
                                    )
                                }
                            }
                            Slider(
                                value = volumeSlider,
                                onValueChange = { v ->
                                    isDraggingVolume = true
                                    volumeSlider = v.coerceIn(0f, 1f)
                                },
                                onValueChangeFinished = {
                                    isDraggingVolume = false
                                    val committed = volumeSlider
                                    onUpdateSettings { it.copy(soundVolume = committed) }
                                },
                                valueRange = 0f..1f,
                                modifier = Modifier.weight(1f).testTag("slider_sound_volume"),
                                colors = SliderDefaults.colors(
                                    thumbColor = DashGreen,
                                    activeTrackColor = DashGreen,
                                    inactiveTrackColor = MidnightCardElevated
                                )
                            )
                            IconButton(
                                onClick = {
                                    val next = ((volumeSlider * 20f).roundToInt() + 1).coerceIn(0, 20) / 20f
                                    volumeSlider = next
                                    onUpdateSettings { it.copy(soundVolume = next) }
                                },
                                enabled = volumeSlider < 1f,
                                modifier = Modifier.testTag("btn_volume_plus")
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MidnightCardElevated,
                                    border = BorderStroke(1.dp, MidnightOutline)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.Add,
                                        contentDescription = "Increase alert sound volume",
                                        tint = if (volumeSlider < 1f) MidnightTextPrimary else MidnightTextMuted,
                                        modifier = Modifier.padding(6.dp).size(18.dp)
                                    )
                                }
                            }
                        }
                        if (showVolumeInputDialog) {
                            val commitVolume = {
                                val pct = volumeInputText.trim().toIntOrNull()?.coerceIn(0, 100)
                                if (pct != null) {
                                    val next = pct / 100f
                                    volumeSlider = next
                                    onUpdateSettings { it.copy(soundVolume = next) }
                                }
                                showVolumeInputDialog = false
                            }
                            AlertDialog(
                                onDismissRequest = { showVolumeInputDialog = false },
                                containerColor = MidnightCard,
                                title = { Text("Alert sound volume", color = MidnightTextPrimary) },
                                text = {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(
                                            text = "Enter a value between 0 and 100%",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MidnightTextSecondary
                                        )
                                        OutlinedTextField(
                                            value = volumeInputText,
                                            onValueChange = { raw -> volumeInputText = raw.filter { it.isDigit() } },
                                            singleLine = true,
                                            label = { Text("Volume (%)") },
                                            keyboardOptions = KeyboardOptions(
                                                keyboardType = KeyboardType.Number,
                                                imeAction = ImeAction.Done
                                            ),
                                            keyboardActions = KeyboardActions(onDone = { commitVolume() }),
                                            modifier = Modifier.fillMaxWidth().testTag("volume_numeric_input_field")
                                        )
                                    }
                                },
                                confirmButton = {
                                    Button(
                                        onClick = commitVolume,
                                        enabled = volumeInputText.trim().toIntOrNull() != null,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = DashGreen,
                                            contentColor = MidnightBackground
                                        ),
                                        modifier = Modifier.testTag("btn_volume_numeric_apply")
                                    ) {
                                        Text("Apply", fontWeight = FontWeight.Bold)
                                    }
                                },
                                dismissButton = {
                                    TextButton(onClick = { showVolumeInputDialog = false }) {
                                        Text("Cancel", color = MidnightTextSecondary)
                                    }
                                }
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = onPreviewAutoAcceptSound,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("btn_preview_accept_sound"),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                                border = BorderStroke(1.dp, DashGreen.copy(alpha = 0.6f))
                            ) {
                                Text("Test Ka-Ching", color = DashGreen, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center, maxLines = 2)
                            }
                            OutlinedButton(
                                onClick = onPreviewAutoDeclineSound,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("btn_preview_decline_sound"),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                                border = BorderStroke(1.dp, DashRed.copy(alpha = 0.6f))
                            ) {
                                Text("Test Decline", color = DashRed, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center, maxLines = 2)
                            }
                        }
                    }
                    SetupToggleRow(
                        title = "Diagnostic recording",
                        subtitle = "Collect anonymous performance latencies & event timelines",
                        checked = settings.diagnosticRecordingEnabled,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(diagnosticRecordingEnabled = v) } }
                    )
                }
            }
        }

        // 3b. Automatic Data Retention & Local Backup / Restore
        item {
            val backupFmt = remember { SimpleDateFormat("MMM d, h:mm a", Locale.US) }
            MidnightCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("data_backup_card"),
                borderColor = DashGreen.copy(alpha = 0.35f)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
                                imageVector = Icons.Filled.Backup,
                                contentDescription = null,
                                tint = DashGreen,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "DATA RETENTION & AUTO-BACKUP",
                                style = MaterialTheme.typography.labelMedium,
                                color = DashGreen
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        StatusPill(
                            text = if (backupStatus.lastBackupAt != null) "SAVED" else "AUTO ON",
                            color = DashGreen
                        )
                    }
                    Text(
                        text = if (backupStatus.lastBackupAt != null) {
                            "Auto-synced ${backupFmt.format(Date(backupStatus.lastBackupAt))} • app settings, ${backupStatus.profileCount} profiles, ${backupStatus.offerCount} orders saved to ${backupStatus.locationLabel}."
                        } else {
                            "Android Auto Backup + automatic mirror to Downloads/DashWise/dashwise_auto_backup.json keep all app settings, profiles, rules, and earnings safe across app updates and reinstalls."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MidnightTextSecondary
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onBackupNow,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("btn_backup_now"),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            border = BorderStroke(1.dp, DashGreen.copy(alpha = 0.65f))
                        ) {
                            Icon(Icons.Filled.Save, contentDescription = null, tint = DashGreen, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Backup Now", color = DashGreen, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, maxLines = 2)
                        }
                        Button(
                            onClick = onRestoreBackup,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("btn_restore_backup"),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = DashCyan,
                                contentColor = MidnightBackground
                            )
                        ) {
                            Icon(Icons.Filled.Restore, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Restore", fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 2)
                        }
                    }
                    OutlinedButton(
                        onClick = onExportBackup,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("btn_export_backup"),
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        border = BorderStroke(1.dp, MidnightOutline)
                    ) {
                        Text(
                            text = "Export Backup Copy to Custom Folder",
                            color = MidnightTextPrimary,
                            textAlign = TextAlign.Center,
                            maxLines = 2
                        )
                    }
                }
            }
        }

        // 4. Performance Monitor Access Card
        item {
            MidnightCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("open_performance_monitor_card"),
                borderColor = DashCyan.copy(alpha = 0.5f),
                onClick = { showPerformanceMonitor = true }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Filled.Speed, contentDescription = null, tint = DashCyan, modifier = Modifier.size(28.dp))
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text("Performance Monitor", style = MaterialTheme.typography.titleMedium, color = MidnightTextPrimary)
                            Text(
                                text = if (activeDiagnosticSession != null) {
                                    "Session active • ${activeDiagnosticSession.recognizedOffers} recognized offers"
                                } else {
                                    "Inspect latencies, memory, CPU, battery & timelines"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MidnightTextSecondary
                            )
                        }
                    }
                    StatusPill(
                        text = if (activeDiagnosticSession != null) "LIVE" else "OPEN",
                        color = DashCyan
                    )
                }
            }
        }

        item { Spacer(modifier = Modifier.height(16.dp)) }
    }
}

@Composable
private fun PerformanceMonitorSubScreen(
    activeSession: DiagnosticSessionEntity?,
    sessions: List<DiagnosticSessionEntity>,
    recentEvents: List<LifecycleEventEntity>,
    onBack: () -> Unit,
    onStartSession: () -> Unit,
    onEndSession: () -> Unit,
    onCopyReport: (DiagnosticSessionEntity) -> Unit
) {
    var selectedSessionId by remember(activeSession, sessions) {
        mutableStateOf(activeSession?.id ?: sessions.firstOrNull()?.id)
    }
    val inspected = sessions.firstOrNull { it.id == selectedSessionId } ?: activeSession ?: sessions.firstOrNull()
    val groupedEvents = remember(recentEvents) {
        recentEvents.groupBy { it.anonymousOrderId }.entries.take(10).toList()
    }
    val sessionDateFmt = remember { SimpleDateFormat("MMM d, h:mm a", Locale.US) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MidnightBackground)
            .testTag("performance_monitor_screen"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.testTag("perf_back_button")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to Live Setup", tint = MidnightTextPrimary)
                }
                Spacer(modifier = Modifier.width(6.dp))
                Column {
                    Text("Performance Monitor", style = MaterialTheme.typography.titleLarge, color = MidnightTextPrimary)
                    Text("Anonymous diagnostics • Zero PII stored", style = MaterialTheme.typography.bodySmall, color = MidnightTextSecondary)
                }
            }
        }

        // Session Controls
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onStartSession,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("btn_start_diag_session"),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = DashGreen, contentColor = MidnightBackground)
                ) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Start Session", fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 2)
                }
                OutlinedButton(
                    onClick = onEndSession,
                    enabled = activeSession != null,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("btn_end_diag_session"),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    border = BorderStroke(1.dp, if (activeSession != null) DashRed else MidnightOutline)
                ) {
                    Icon(Icons.Filled.Stop, contentDescription = null, tint = if (activeSession != null) DashRed else MidnightTextSecondary, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("End Session", color = if (activeSession != null) DashRed else MidnightTextSecondary, textAlign = TextAlign.Center, maxLines = 2)
                }
            }
        }

        if (inspected != null) {
            item {
                Button(
                    onClick = { onCopyReport(inspected) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("btn_copy_diag_report"),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = DashCyan, contentColor = MidnightBackground)
                ) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Copy Diagnostic Report", fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 2)
                }
            }

            item {
                MidnightCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("SESSION TELEMETRY (${inspected.id})", style = MaterialTheme.typography.labelMedium, color = DashCyan)
                        Text("${inspected.deviceModel} • v${inspected.appVersion}", style = MaterialTheme.typography.bodySmall, color = MidnightTextSecondary)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MetricPill("Memory", String.format(Locale.US, "%.1f MB", inspected.memoryUsageMb), modifier = Modifier.weight(1f))
                            MetricPill("CPU Est.", String.format(Locale.US, "%.1f%%", inspected.cpuUsagePercent), modifier = Modifier.weight(1f))
                            MetricPill("Battery", "${inspected.batteryPercent}%", modifier = Modifier.weight(1f))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MetricPill("Signals", "${inspected.uniqueSignals}", modifier = Modifier.weight(1f))
                            MetricPill("Recognized", "${inspected.recognizedOffers}", DashGreen, modifier = Modifier.weight(1f))
                            MetricPill("Overlays", "${inspected.offersWithOverlays}", modifier = Modifier.weight(1f))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MetricPill("Auto Accept", "${inspected.verifiedAccepts}", DashGreen, modifier = Modifier.weight(1f))
                            MetricPill("Auto Decline", "${inspected.verifiedDeclines}", DashOrange, modifier = Modifier.weight(1f))
                            MetricPill("Errors", "${inspected.serviceErrors}", if (inspected.serviceErrors > 0) DashRed else MidnightTextPrimary, modifier = Modifier.weight(1f))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MetricPill("OCR Avg/Max", "${inspected.avgOcrLatencyMs}/${inspected.maxOcrLatencyMs}ms", modifier = Modifier.weight(1f))
                            MetricPill("Parse Avg/Max", "${inspected.avgParsingLatencyMs}/${inspected.maxParsingLatencyMs}ms", modifier = Modifier.weight(1f))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MetricPill("Commit Avg/Max", "${inspected.avgCommitLatencyMs}/${inspected.maxCommitLatencyMs}ms", modifier = Modifier.weight(1f))
                            MetricPill("Recovered OCR", "${inspected.recoveredOcrReadings}", DashYellow, modifier = Modifier.weight(1f))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            MetricPill("Single Done", "${inspected.singleCompletionSuccess}", modifier = Modifier.weight(1f))
                            MetricPill("Stacked Done", "${inspected.stackedCompletionSuccess}", modifier = Modifier.weight(1f))
                            MetricPill("Add-ons", "${inspected.addonCaptureSuccess}", modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        } else {
            item {
                MidnightCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Start a Monitoring Session above to record live recognition, OCR, parsing, and automation latencies without affecting business earnings or history.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MidnightTextSecondary,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        }

        // Anonymous Offer Event Timelines
        if (groupedEvents.isNotEmpty()) {
            item {
                Text("ANONYMOUS OFFER EVENT TIMELINES", style = MaterialTheme.typography.labelMedium, color = MidnightTextSecondary)
            }
            items(groupedEvents, key = { it.key }) { (anonId, evs) ->
                val chain = remember(evs) {
                    evs.sortedBy { it.timestamp }.joinToString(" → ") { it.eventType }
                }
                MidnightCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(anonId, style = MaterialTheme.typography.labelMedium, color = DashGreen, fontWeight = FontWeight.Bold)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = chain,
                            style = MaterialTheme.typography.bodySmall,
                            color = MidnightTextPrimary
                        )
                    }
                }
            }
        }

        // Previous Sessions
        if (sessions.size > 1) {
            item {
                Text("PREVIOUS SESSIONS", style = MaterialTheme.typography.labelMedium, color = MidnightTextSecondary)
            }
            items(sessions, key = { it.id }) { s ->
                MidnightCard(
                    modifier = Modifier.fillMaxWidth(),
                    borderColor = if (s.id == inspected?.id) DashCyan else MidnightOutline,
                    onClick = { selectedSessionId = s.id }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(s.id, style = MaterialTheme.typography.titleSmall, color = MidnightTextPrimary)
                            Text(sessionDateFmt.format(Date(s.startedAt)), style = MaterialTheme.typography.bodySmall, color = MidnightTextSecondary)
                        }
                        StatusPill(
                            text = if (s.endedAt == null) "ACTIVE" else "${s.recognizedOffers} offers",
                            color = if (s.endedAt == null) DashGreen else DashCyan
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupStatusCard(
    title: String,
    subtitle: String,
    statusText: String,
    isEnabled: Boolean,
    actionLabel: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onAction: () -> Unit
) {
    MidnightCard(
        modifier = Modifier.fillMaxWidth(),
        borderColor = if (isEnabled) DashGreen.copy(alpha = 0.35f) else MidnightOutline
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Icon(
                        imageVector = if (isEnabled) Icons.Filled.CheckCircle else icon,
                        contentDescription = null,
                        tint = if (isEnabled) DashGreen else MidnightTextSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(title, style = MaterialTheme.typography.titleSmall, color = MidnightTextPrimary, fontWeight = FontWeight.SemiBold)
                }
                Spacer(modifier = Modifier.width(8.dp))
                StatusPill(text = statusText, color = if (isEnabled) DashGreen else DashOrange)
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MidnightTextSecondary)
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedButton(
                onClick = onAction,
                modifier = Modifier.heightIn(min = 48.dp),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                border = BorderStroke(1.dp, MidnightOutline)
            ) {
                Text(actionLabel, color = MidnightTextPrimary, textAlign = TextAlign.Center, maxLines = 2)
            }
        }
    }
}

@Composable
private fun SetupToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .let { if (testTag != null) it.testTag(testTag) else it },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .clickable { onCheckedChange(!checked) }
                .padding(end = 10.dp, top = 4.dp, bottom = 4.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MidnightTextPrimary)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MidnightTextSecondary)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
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

private fun isPostNotificationsGranted(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    } else {
        true
    }
}

private fun openOverlaySettings(context: Context) {
    runCatching {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }.onFailure {
        openSettingsSafe(context, Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
    }
}

private fun openBatterySettings(context: Context) {
    runCatching {
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }.onFailure {
        openSettingsSafe(context, Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    }
}

private fun openSettingsSafe(context: Context, action: String) {
    runCatching {
        val intent = Intent(action).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (action == Settings.ACTION_APP_NOTIFICATION_SETTINGS) {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
        }
        context.startActivity(intent)
    }.onFailure {
        runCatching {
            val fallback = Intent(Settings.ACTION_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            context.startActivity(fallback)
        }
    }
}
