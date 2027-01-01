package com.example

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.LocalOffer
import androidx.compose.material.icons.filled.SettingsInputComponent
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.Analytics
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.LocalOffer
import androidx.compose.material.icons.outlined.SettingsInputComponent
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.dashwise.DashWiseApplication
import com.example.dashwise.data.db.OfferEntity
import com.example.dashwise.model.DeliveryPlatform
import com.example.dashwise.ui.DashWiseViewModel
import com.example.dashwise.ui.components.LiveOfferOverlayCard
import com.example.dashwise.ui.screens.HistoryScreen
import com.example.dashwise.ui.screens.LiveSetupScreen
import com.example.dashwise.ui.screens.OfferDetailDialog
import com.example.dashwise.ui.screens.OffersDashboardScreen
import com.example.dashwise.ui.screens.ReportsScreen
import com.example.dashwise.ui.screens.RulesScreen
import com.example.ui.theme.DashGreen
import com.example.ui.theme.DashWiseTheme
import com.example.ui.theme.MidnightBackground
import com.example.ui.theme.MidnightCard
import com.example.ui.theme.MidnightSurface
import com.example.ui.theme.MidnightTextPrimary
import com.example.ui.theme.MidnightTextSecondary
import java.io.File

import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.graphics.Color
import com.example.ui.theme.IosRowBorder

private enum class DashWiseTab(
    val titleRes: Int,
    val headerTitle: String,
    val navLabel: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val tag: String
) {
    OFFERS(R.string.tab_offers, "Offers", "Offers", Icons.Filled.LocalOffer, Icons.Outlined.LocalOffer, "nav_offers"),
    RULES(R.string.tab_rules, "Rules", "Rules", Icons.Filled.Tune, Icons.Outlined.Tune, "nav_rules"),
    LIVE_SETUP(R.string.tab_live_setup, "Live Setup", "Setup", Icons.Filled.SettingsInputComponent, Icons.Outlined.SettingsInputComponent, "nav_live_setup"),
    HISTORY(R.string.tab_history, "History", "History", Icons.Filled.History, Icons.Outlined.History, "nav_history"),
    REPORTS(R.string.tab_reports, "Reports", "Reports", Icons.Filled.Analytics, Icons.Outlined.Analytics, "nav_reports")
}

class MainActivity : ComponentActivity() {

    private val viewModel: DashWiseViewModel by viewModels {
        DashWiseViewModel.Factory((application as DashWiseApplication).container)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingShareIntent(intent)

        setContent {
            DashWiseTheme {
                DashWiseAppRoot(viewModel = viewModel)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshDayBoundary()
        viewModel.refreshLiveServiceStatus()
    }

    override fun onStop() {
        super.onStop()
        viewModel.flushAutoBackupIfNeeded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingShareIntent(intent)
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val mime = intent.type ?: return
        if (mime.startsWith("image/")) {
            val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (uri != null) {
                decodeUriAndScan(uri)
            }
        } else if (mime == "text/plain") {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!text.isNullOrBlank()) {
                viewModel.ingestOfferFromText(
                    rawText = text,
                    platformHint = DeliveryPlatform.DOORDASH
                )
            }
        }
    }

    private fun decodeUriAndScan(uri: Uri) {
        viewModel.ingestOfferFromUri(this, uri, DeliveryPlatform.DOORDASH)
    }
}

@Composable
fun DashWiseAppRoot(viewModel: DashWiseViewModel) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val liveServiceStatus by viewModel.liveServiceStatus.collectAsStateWithLifecycle()
    val backupStatus by viewModel.backupStatus.collectAsStateWithLifecycle()
    val todaySummary by viewModel.todaySummary.collectAsStateWithLifecycle()
    val selectedPeriodReport by viewModel.selectedPeriodReport.collectAsStateWithLifecycle()
    val selectedProfile by viewModel.selectedProfile.collectAsStateWithLifecycle()
    val allProfiles by viewModel.allProfiles.collectAsStateWithLifecycle()
    val activeSession by viewModel.activeDeliverySession.collectAsStateWithLifecycle()
    val activeStops by viewModel.activeSessionStops.collectAsStateWithLifecycle()
    val visibleHistory by viewModel.visibleHistoryOffers.collectAsStateWithLifecycle()
    val filteredHistory by viewModel.filteredHistoryOffers.collectAsStateWithLifecycle()
    val historyFilter by viewModel.historyFilter.collectAsStateWithLifecycle()
    val allAdjustments by viewModel.allAdjustments.collectAsStateWithLifecycle()
    val selectedReportRange by viewModel.selectedReportRange.collectAsStateWithLifecycle()
    val daiInsights by viewModel.daiInsights.collectAsStateWithLifecycle()
    val activeDiag by viewModel.activeDiagnosticSession.collectAsStateWithLifecycle()
    val diagSessions by viewModel.diagnosticSessions.collectAsStateWithLifecycle()
    val recentEvents by viewModel.recentLifecycleEvents.collectAsStateWithLifecycle()
    val liveOverlay by viewModel.liveOverlay.collectAsStateWithLifecycle()
    val isScanningOcr by viewModel.isScanningOcr.collectAsStateWithLifecycle()
    val bannerMessage by viewModel.statusBannerMessage.collectAsStateWithLifecycle()

    var currentTab by remember { mutableStateOf(DashWiseTab.OFFERS) }
    var inspectedOfferId by remember { mutableStateOf<String?>(null) }

    // Zero-permission Android Photo Picker for real on-device ML Kit OCR
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            viewModel.ingestOfferFromUri(context, uri, DeliveryPlatform.DOORDASH)
        }
    }

    val backupExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            viewModel.exportBackupToUri(uri)
        }
    }

    val backupRestoreLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.restoreBackupFromUri(uri)
        }
    }

    val launchRestoreBackup = {
        backupRestoreLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
    }

    val launchOfferOcrScan = {
        photoPickerLauncher.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
        )
    }

    LaunchedEffect(bannerMessage) {
        bannerMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            viewModel.clearBanner()
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(MidnightBackground)
    ) {
        val useRail = maxWidth >= 600.dp

        Row(modifier = Modifier.fillMaxSize()) {
            if (useRail) {
                NavigationRail(
                    containerColor = MidnightBackground,
                    modifier = Modifier.fillMaxHeight()
                ) {
                    DashWiseTab.entries.forEach { tab ->
                        val selected = currentTab == tab
                        NavigationRailItem(
                            selected = selected,
                            onClick = { currentTab = tab },
                            icon = {
                                Icon(
                                    imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                    contentDescription = stringResource(tab.titleRes)
                                )
                            },
                            label = {
                                Text(
                                    text = tab.navLabel,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                )
                            },
                            colors = NavigationRailItemDefaults.colors(
                                selectedIconColor = DashGreen,
                                selectedTextColor = DashGreen,
                                indicatorColor = Color.Transparent,
                                unselectedIconColor = MidnightTextSecondary,
                                unselectedTextColor = MidnightTextSecondary
                            ),
                            modifier = Modifier.testTag(tab.tag)
                        )
                    }
                }
            }

            Scaffold(
                modifier = Modifier.weight(1f),
                containerColor = MidnightBackground,
                contentWindowInsets = WindowInsets.safeDrawing,
                snackbarHost = { SnackbarHost(snackbarHostState) },
                topBar = {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MidnightBackground)
                            .statusBarsPadding()
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.Bottom
                    ) {
                        Text(
                            text = currentTab.headerTitle,
                            style = MaterialTheme.typography.displayMedium,
                            color = MidnightTextPrimary,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "v${BuildConfig.VERSION_NAME}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MidnightTextSecondary.copy(alpha = 0.7f),
                            modifier = Modifier
                                .padding(bottom = 6.dp)
                                .testTag("app_version_label")
                        )
                    }
                },
                bottomBar = {
                    if (!useRail) {
                        Column(modifier = Modifier.fillMaxWidth().background(MidnightBackground)) {
                            HorizontalDivider(thickness = 0.5.dp, color = IosRowBorder)
                            NavigationBar(
                                containerColor = MidnightBackground,
                                tonalElevation = 0.dp
                            ) {
                                DashWiseTab.entries.forEach { tab ->
                                    val selected = currentTab == tab
                                    NavigationBarItem(
                                        selected = selected,
                                        onClick = { currentTab = tab },
                                        icon = {
                                            Icon(
                                                imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                                contentDescription = stringResource(tab.titleRes)
                                            )
                                        },
                                        label = {
                                            Text(
                                                text = tab.navLabel,
                                                maxLines = 1,
                                                softWrap = false,
                                                textAlign = TextAlign.Center,
                                                overflow = TextOverflow.Ellipsis,
                                                style = MaterialTheme.typography.labelSmall.copy(
                                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                                )
                                            )
                                        },
                                        colors = NavigationBarItemDefaults.colors(
                                            selectedIconColor = DashGreen,
                                            selectedTextColor = DashGreen,
                                            indicatorColor = Color.Transparent,
                                            unselectedIconColor = MidnightTextSecondary,
                                            unselectedTextColor = MidnightTextSecondary
                                        ),
                                        modifier = Modifier.testTag(tab.tag)
                                    )
                                }
                            }
                        }
                    }
                }
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    when (currentTab) {
                        DashWiseTab.OFFERS -> OffersDashboardScreen(
                            todaySummary = todaySummary,
                            settings = settings,
                            selectedProfile = selectedProfile,
                            activeSession = activeSession,
                            activeStops = activeStops,
                            recentOffers = visibleHistory,
                            isScanningOcr = isScanningOcr,
                            evaluateBreakdown = { offer -> viewModel.evaluateOfferBreakdown(offer, selectedProfile) },
                            onTogglePause = viewModel::togglePauseAutomation,
                            onScanOfferScreenshot = launchOfferOcrScan,
                            onEraseTodayTotals = viewModel::eraseTodayTotals,
                            onAdvanceDeliveryStatus = viewModel::advanceActiveDeliveryStatus,
                            onVerifyStopCompleted = viewModel::verifyStopCompleted,
                            onCancelStop = viewModel::cancelStop,
                            onResetStaleDelivery = viewModel::resetStaleActiveDelivery,
                            onMergeIntoActiveStack = viewModel::mergeOfferIntoActiveStack,
                            onConfirmManualAccept = viewModel::markOfferManuallyAccepted,
                            onPauseCompanionPlatform = viewModel::pauseCompanionPlatform,
                            onRestoreBackup = launchRestoreBackup,
                            onOfferClick = { inspectedOfferId = it.id }
                        )

                        DashWiseTab.RULES -> RulesScreen(
                            profiles = allProfiles,
                            selectedProfile = selectedProfile,
                            onSelectProfile = viewModel::selectProfile,
                            onSaveProfile = viewModel::saveProfile,
                            onUpdateSelectedProfile = viewModel::updateSelectedProfile,
                            onRestoreDefaults = viewModel::restoreSmartRulesDefaults,
                            onCreateProfile = viewModel::createNewProfile,
                            onDuplicateProfile = viewModel::duplicateProfile,
                            onRenameProfile = viewModel::renameProfile,
                            onDeleteProfile = viewModel::deleteProfile,
                            blockedMerchants = settings.blockedMerchants,
                            onAddBlockedMerchant = viewModel::addOrUpdateBlockedMerchant,
                            onToggleBlockedMerchantAutoDecline = viewModel::toggleBlockedMerchantAutoDecline,
                            onRemoveBlockedMerchant = viewModel::removeBlockedMerchant
                        )

                        DashWiseTab.LIVE_SETUP -> LiveSetupScreen(
                            settings = settings,
                            liveServiceStatus = liveServiceStatus,
                            activeDiagnosticSession = activeDiag,
                            diagnosticSessions = diagSessions,
                            recentEvents = recentEvents,
                            onRefreshServiceStatus = viewModel::refreshLiveServiceStatus,
                            onSetAutomationMode = viewModel::setAutomationMode,
                            onUpdateSettings = viewModel::updateSettings,
                            onScanOfferScreenshot = launchOfferOcrScan,
                            onStartDiagnosticSession = viewModel::startDiagnosticSession,
                            onEndDiagnosticSession = viewModel::endDiagnosticSession,
                            onCopyDiagnosticReport = { session ->
                                val reportText = viewModel.formatDiagnosticReport(session)
                                copyToClipboard(context, "DashWise Diagnostic Report", reportText)
                            },
                            onPreviewAutoAcceptSound = viewModel::previewAutoAcceptSound,
                            onPreviewAutoDeclineSound = viewModel::previewAutoDeclineSound,
                            backupStatus = backupStatus,
                            onBackupNow = viewModel::backupDataNow,
                            onExportBackup = {
                                backupExportLauncher.launch(
                                    com.example.dashwise.data.DashWiseBackupManager.AUTO_BACKUP_FILENAME
                                )
                            },
                            onRestoreBackup = launchRestoreBackup
                        )

                        DashWiseTab.HISTORY -> HistoryScreen(
                            offers = filteredHistory,
                            filter = historyFilter,
                            onUpdateFilter = viewModel::updateHistoryFilter,
                            onOfferClick = { inspectedOfferId = it.id },
                            onClearHistory = viewModel::clearHistorySafely,
                            onEraseTodayTotals = viewModel::eraseTodayTotals,
                            onEraseLiveOrderHistory = viewModel::clearHistorySafely
                        )

                        DashWiseTab.REPORTS -> ReportsScreen(
                            selectedRange = selectedReportRange,
                            report = selectedPeriodReport,
                            todaySummary = todaySummary,
                            adjustments = allAdjustments,
                            daiInsights = daiInsights,
                            settings = settings,
                            onSelectDateRange = viewModel::setReportDateRange,
                            onSetCustomDaysBack = { days ->
                                val now = System.currentTimeMillis()
                                val start = now - (days.toLong() * 86_400_000L)
                                viewModel.setCustomDateRange(start, now)
                            },
                            onAddManualAdjustment = viewModel::addManualEarningsAdjustment,
                            onDeleteAdjustment = viewModel::deleteManualAdjustment,
                            onExportCsv = {
                                val csv = viewModel.generateCsvExport()
                                shareCsvExport(context, csv)
                            },
                            onEraseTodayTotals = viewModel::eraseTodayTotals,
                            onEraseLiveOrderHistory = { viewModel.eraseLiveOrderHistory(includeAdjustments = false) },
                            onClearOrderCards = viewModel::clearHistorySafely,
                            onUpdateSettings = viewModel::updateSettings
                        )
                    }

                    // Floating Live Offer Overlay (in-app compliant overlay)
                    androidx.compose.animation.AnimatedVisibility(
                        visible = liveOverlay != null,
                        enter = slideInVertically(initialOffsetY = { -it }) + fadeIn(),
                        exit = slideOutVertically(targetOffsetY = { -it }) + fadeOut(),
                        modifier = Modifier.align(Alignment.TopCenter)
                    ) {
                        liveOverlay?.let { overlay ->
                            LiveOfferOverlayCard(
                                state = overlay,
                                onAccept = viewModel::acceptOverlayOffer,
                                onDecline = viewModel::declineOverlayOffer,
                                onCancelAutomation = viewModel::cancelPendingAutomation,
                                onDismiss = viewModel::dismissOverlay
                            )
                        }
                    }
                }
            }
        }
    }

    // Offer Detail & Corrections Modal
    val activeInspectId = inspectedOfferId
    if (activeInspectId != null) {
        val inspectedOffer: OfferEntity? = visibleHistory.firstOrNull { it.id == activeInspectId }
            ?: activeSession?.takeIf { it.id == activeInspectId }
        if (inspectedOffer != null) {
            val stopsFlow = remember(inspectedOffer.id) { viewModel.observeStopsForSession(inspectedOffer.id) }
            val eventsFlow = remember(inspectedOffer.id) { viewModel.observeEventsForOffer(inspectedOffer.id) }
            val linkedAddOnsFlow = remember(inspectedOffer.id) { viewModel.observeLinkedAddOns(inspectedOffer.id) }
            val stops by stopsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
            val events by eventsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
            val linkedAddOns by linkedAddOnsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
            val detailBreakdown = remember(inspectedOffer, selectedProfile) {
                viewModel.evaluateOfferBreakdown(inspectedOffer, selectedProfile)
            }
            OfferDetailDialog(
                offer = inspectedOffer,
                stops = stops,
                events = events,
                linkedAddOns = linkedAddOns,
                breakdown = detailBreakdown,
                onDismiss = { inspectedOfferId = null },
                onSaveChanges = { status, finalPay, miles, notes ->
                    viewModel.updateOfferDetails(inspectedOffer.id, status, finalPay, miles, notes)
                },
                onAddTip = { tip -> viewModel.addAdditionalTipToOffer(inspectedOffer.id, tip) },
                onResolveStop = { stopId, st -> viewModel.resolveStopManually(inspectedOffer.id, stopId, st) },
                onDeleteOrder = {
                    viewModel.deleteOrder(inspectedOffer.id)
                    inspectedOfferId = null
                },
                isMerchantBlocked = settings.findBlockedMatch(inspectedOffer.merchantName) != null,
                onBlockMerchant = { merchantName, autoDecline ->
                    viewModel.addOrUpdateBlockedMerchant(merchantName, autoDecline)
                },
                onUnblockMerchant = { merchantName ->
                    val matched = settings.findBlockedMatch(merchantName)
                    viewModel.removeBlockedMerchant(matched?.name ?: merchantName)
                }
            )
        }
    }
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}

private fun shareCsvExport(context: Context, csvContent: String) {
    runCatching {
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val file = File(exportDir, "dashwise_earnings_${System.currentTimeMillis()}.csv")
        file.writeText(csvContent)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "DashWise Earnings Ledger CSV")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(shareIntent, "Export DashWise CSV"))
    }.onFailure {
        copyToClipboard(context, "DashWise CSV Export", csvContent)
    }
}
