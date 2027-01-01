package com.example.dashwise

import android.app.Application
import android.content.Context
import com.example.dashwise.addon.AddonOrderManager
import com.example.dashwise.automation.AutomationStateMachine
import com.example.dashwise.capture.OfferSoundAlertManager
import com.example.dashwise.capture.PlatformAdapterRegistry
import com.example.dashwise.data.DashWiseBackupManager
import com.example.dashwise.data.DashWiseRepository
import com.example.dashwise.data.SettingsDataStore
import com.example.dashwise.data.db.DashWiseDatabase
import com.example.dashwise.diagnostics.PerformanceMonitor
import com.example.dashwise.earnings.EarningsReconciliationEngine
import com.example.dashwise.intelligence.AdaptiveIntelligenceEngine
import com.example.dashwise.lifecycle.DeliveryLifecycleEngine
import com.example.dashwise.ocr.MlKitOcrEngine
import com.example.dashwise.parser.OfferParser
import com.example.dashwise.rating.SmartRatingEngine
import com.example.dashwise.rules.RuleEvaluator
import com.example.dashwise.services.AndroidReminderNotificationPoster
import com.example.dashwise.services.DataStoreMultiAppReminderStore
import com.example.dashwise.services.FloatingOfferOverlayManager
import com.example.dashwise.services.LiveAutomationCoordinator
import com.example.dashwise.services.MultiAppReminderManager
import com.example.dashwise.stacked.StackedOrderManager
import kotlinx.coroutines.flow.first

class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext
    val database: DashWiseDatabase = DashWiseDatabase.build(appContext)
    val repository: DashWiseRepository = DashWiseRepository(database)
    val settingsDataStore: SettingsDataStore = SettingsDataStore(appContext)
    val backupManager: DashWiseBackupManager = DashWiseBackupManager(
        context = appContext,
        repository = repository,
        settingsStore = settingsDataStore
    )

    val ocrEngine: MlKitOcrEngine = MlKitOcrEngine()
    val offerParser: OfferParser = OfferParser()
    val platformRegistry: PlatformAdapterRegistry = PlatformAdapterRegistry()
    val ratingEngine: SmartRatingEngine = SmartRatingEngine()
    val ruleEvaluator: RuleEvaluator = RuleEvaluator()
    val automationStateMachine: AutomationStateMachine = AutomationStateMachine(
        cancellationIntervalMs = 900L,
        declineVerificationIntervalMs = 1_800L
    )
    val lifecycleEngine: DeliveryLifecycleEngine = DeliveryLifecycleEngine()
    val stackedOrderManager: StackedOrderManager = StackedOrderManager(lifecycleEngine)
    val addonOrderManager: AddonOrderManager = AddonOrderManager(ratingEngine, stackedOrderManager)
    val earningsEngine: EarningsReconciliationEngine = EarningsReconciliationEngine()
    val performanceMonitor: PerformanceMonitor = PerformanceMonitor(repository, appContext)
    val adaptiveIntelligence: AdaptiveIntelligenceEngine = AdaptiveIntelligenceEngine()
    val soundAlertManager: OfferSoundAlertManager = OfferSoundAlertManager()
    val floatingOverlayManager: FloatingOfferOverlayManager = FloatingOfferOverlayManager(appContext)
    val multiAppReminderManager: MultiAppReminderManager = MultiAppReminderManager(
        store = DataStoreMultiAppReminderStore(appContext),
        poster = AndroidReminderNotificationPoster(appContext),
        isEnabled = { settingsDataStore.settingsFlow.first().multiAppRemindersEnabled }
    )

    val liveCoordinator: LiveAutomationCoordinator = LiveAutomationCoordinator(
        context = appContext,
        repository = repository,
        settingsStore = settingsDataStore,
        ocrEngine = ocrEngine,
        offerParser = offerParser,
        platformRegistry = platformRegistry,
        ratingEngine = ratingEngine,
        ruleEvaluator = ruleEvaluator,
        automationMachine = automationStateMachine,
        lifecycleEngine = lifecycleEngine,
        stackedManager = stackedOrderManager,
        addonManager = addonOrderManager,
        earningsEngine = earningsEngine,
        performanceMonitor = performanceMonitor,
        daiEngine = adaptiveIntelligence,
        soundManager = soundAlertManager,
        floatingOverlay = floatingOverlayManager,
        multiAppReminderManager = multiAppReminderManager
    )
}

class DashWiseApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
