package com.example.dashwise.data

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.dashwise.data.db.DeliveryStopEntity
import com.example.dashwise.data.db.EarningsAdjustmentEntity
import com.example.dashwise.data.db.MerchantObservationEntity
import com.example.dashwise.data.db.OfferEntity
import com.example.dashwise.data.db.RuleProfileEntity
import com.example.dashwise.model.AutomationMode
import com.example.dashwise.model.DashWiseSettings
import com.example.dashwise.model.DeliveryPlatform
import com.example.dashwise.model.DeliveryWorkflowType
import com.example.dashwise.model.OfferStatus
import com.example.dashwise.model.RatingCategory
import com.example.dashwise.model.StopStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class BackupStatus(
    val lastBackupAt: Long? = null,
    val locationLabel: String = "Downloads/DashWise/dashwise_auto_backup.json",
    val profileCount: Int = 0,
    val offerCount: Int = 0,
    val completedOfferCount: Int = 0,
    val adjustmentCount: Int = 0,
    val totalGrossEarnings: Double = 0.0,
    val totalMileage: Double = 0.0,
    val settingsIncluded: Boolean = true,
    val lastError: String? = null
)

data class RestoreSummary(
    val profileCount: Int,
    val offerCount: Int,
    val stopCount: Int,
    val adjustmentCount: Int,
    val observationCount: Int,
    val settingsRestored: Boolean
)

/**
 * Lossless local backup & restore engine for DashWise.
 *
 * Automatically mirrors all rule profiles, sliders, settings, order history, stops, earnings
 * adjustments, and DAI merchant observations to `Downloads/DashWise/dashwise_auto_backup.json`
 * via Android scoped storage (zero permissions on API 29+) so data survives uninstall/reinstall
 * even if an APK signature or version change prevents an in-place update.
 */
class DashWiseBackupManager(
    private val context: Context,
    private val repository: DashWiseRepository,
    private val settingsStore: SettingsDataStore
) {
    companion object {
        const val BACKUP_VERSION = 1
        const val AUTO_BACKUP_FILENAME = "dashwise_auto_backup.json"
        const val AUTO_BACKUP_RELATIVE_DIR = "Download/DashWise"
    }

    private val ioMutex = Mutex()
    private val _backupStatus = MutableStateFlow(BackupStatus())
    val backupStatus: StateFlow<BackupStatus> = _backupStatus.asStateFlow()

    suspend fun createBackupJson(): String = withContext(Dispatchers.IO) {
        val profiles = repository.getAllProfilesSnapshot()
        val offers = repository.getAllOffersSnapshot()
        val stops = repository.getAllStopsSnapshot()
        val adjustments = repository.getAllAdjustments()
        val observations = repository.getAllMerchantObservations()
        val settings = settingsStore.settingsFlow.first()

        val root = JSONObject().apply {
            put("backupVersion", BACKUP_VERSION)
            put("backupType", "full_financial_and_settings")
            put("exportedAt", System.currentTimeMillis())
            put("settings", encodeSettings(settings))
            put("profiles", JSONArray().apply { profiles.forEach { put(encodeProfile(it)) } })
            put("offers", JSONArray().apply { offers.forEach { put(encodeOffer(it)) } })
            put("stops", JSONArray().apply { stops.forEach { put(encodeStop(it)) } })
            put("adjustments", JSONArray().apply { adjustments.forEach { put(encodeAdjustment(it)) } })
            put("observations", JSONArray().apply { observations.forEach { put(encodeObservation(it)) } })
        }
        root.toString(2)
    }

    private fun computeFinancialSummary(
        offers: List<OfferEntity>,
        adjustments: List<EarningsAdjustmentEntity>
    ): Triple<Int, Double, Double> {
        val completed = offers.filter {
            !it.isSimulated &&
                it.status.isCompletedOrReconciled() &&
                !(it.isAddOn && it.parentSessionId != null)
        }
        val gross = completed.sumOf { it.effectivePayout } + adjustments.sumOf { it.amount }
        val miles = completed.sumOf { it.effectiveMileage }
        return Triple(completed.size, gross, miles)
    }

    private fun existingBackupHasFinancialData(): Boolean {
        val mirror = File(context.filesDir, AUTO_BACKUP_FILENAME)
        if (!mirror.exists()) return false
        return runCatching {
            val root = JSONObject(mirror.readText(Charsets.UTF_8))
            val offersLen = root.optJSONArray("offers")?.length() ?: 0
            val adjLen = root.optJSONArray("adjustments")?.length() ?: 0
            offersLen > 0 || adjLen > 0
        }.getOrDefault(false)
    }

    /**
     * Writes an immutable timestamped safety snapshot before any destructive erase so
     * yearly tax and financial records can always be recovered even after a full wipe.
     */
    suspend fun savePreWipeSafetySnapshot(): String? = ioMutex.withLock {
        withContext(Dispatchers.IO) {
            val offers = repository.getAllOffersSnapshot()
            val adjustments = repository.getAllAdjustments()
            if (offers.isEmpty() && adjustments.isEmpty()) return@withContext null
            runCatching {
                val json = createBackupJson()
                val stamp = java.text.SimpleDateFormat("yyyy-MM-dd_HHmmss", java.util.Locale.US)
                    .format(java.util.Date())
                val safetyName = "dashwise_tax_safety_$stamp.json"
                File(context.filesDir, safetyName).writeText(json, Charsets.UTF_8)
                // Also preserve as the latest internal mirror when non-empty
                File(context.filesDir, AUTO_BACKUP_FILENAME).writeText(json, Charsets.UTF_8)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    writeToMediaStoreDownloads(json, fileName = safetyName)
                }
                safetyName
            }.getOrNull()
        }
    }

    /**
     * Checks whether the current installation contains user-authored data or customized rules/settings,
     * preventing a brand-new empty install from overwriting an existing backup in Downloads/DashWise.
     */
    suspend fun hasMeaningfulUserData(): Boolean = withContext(Dispatchers.IO) {
        val offers = repository.getAllOffersSnapshot()
        if (offers.isNotEmpty()) return@withContext true
        val adjustments = repository.getAllAdjustments()
        if (adjustments.isNotEmpty()) return@withContext true
        val observations = repository.getAllMerchantObservations()
        if (observations.isNotEmpty()) return@withContext true

        val settings = settingsStore.settingsFlow.first()
        if (settings != DashWiseSettings()) return@withContext true

        val profiles = repository.getAllProfilesSnapshot()
        val defaultIds = setOf("profile_weekday", "profile_weekend")
        if (profiles.size != 2 || profiles.any { it.id !in defaultIds }) return@withContext true

        val defaults = DashWiseRepository.defaultProfiles(0L).associateBy { it.id }
        profiles.any { p ->
            val d = defaults[p.id] ?: return@any true
            p.copy(createdAt = 0L, updatedAt = 0L) != d.copy(createdAt = 0L, updatedAt = 0L)
        }
    }

    /**
     * Writes an up-to-date backup snapshot to `Downloads/DashWise/dashwise_auto_backup.json`
     * (Android 10+ scoped storage, zero permissions) plus an internal mirror file.
     */
    suspend fun autoBackupToDownloads(force: Boolean = false): BackupStatus = ioMutex.withLock {
        withContext(Dispatchers.IO) {
            if (!force && !hasMeaningfulUserData()) {
                return@withContext _backupStatus.value
            }
            val profiles = repository.getAllProfilesSnapshot()
            val offers = repository.getAllOffersSnapshot()
            val adjustments = repository.getAllAdjustments()
            if (!force && offers.isEmpty() && adjustments.isEmpty() && existingBackupHasFinancialData()) {
                // Never overwrite a populated financial/tax backup with an empty database automatically
                return@withContext _backupStatus.value
            }
            val (completedCount, grossTotal, totalMiles) = computeFinancialSummary(offers, adjustments)
            val now = System.currentTimeMillis()
            runCatching {
                val json = createBackupJson()

                // Always update internal mirror first
                File(context.filesDir, AUTO_BACKUP_FILENAME).writeText(json, Charsets.UTF_8)

                var locationLabel = "App Storage/$AUTO_BACKUP_FILENAME"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val savedFileName = writeToMediaStoreDownloads(json)
                    if (savedFileName != null) {
                        locationLabel = "Downloads/DashWise/$savedFileName"
                    }
                }
                val status = BackupStatus(
                    lastBackupAt = now,
                    locationLabel = locationLabel,
                    profileCount = profiles.size,
                    offerCount = offers.size,
                    completedOfferCount = completedCount,
                    adjustmentCount = adjustments.size,
                    totalGrossEarnings = grossTotal,
                    totalMileage = totalMiles,
                    settingsIncluded = true,
                    lastError = null
                )
                _backupStatus.value = status
                status
            }.getOrElse { err ->
                val failed = _backupStatus.value.copy(
                    lastError = err.message ?: "Auto-backup write failed"
                )
                _backupStatus.value = failed
                failed
            }
        }
    }

    suspend fun exportBackupToUri(uri: Uri): BackupStatus = ioMutex.withLock {
        withContext(Dispatchers.IO) {
            val json = createBackupJson()
            val profiles = repository.getAllProfilesSnapshot()
            val offers = repository.getAllOffersSnapshot()
            val adjustments = repository.getAllAdjustments()
            val (completedCount, grossTotal, totalMiles) = computeFinancialSummary(offers, adjustments)
            context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: error("Unable to open backup destination")
            val status = BackupStatus(
                lastBackupAt = System.currentTimeMillis(),
                locationLabel = "Exported backup file",
                profileCount = profiles.size,
                offerCount = offers.size,
                completedOfferCount = completedCount,
                adjustmentCount = adjustments.size,
                totalGrossEarnings = grossTotal,
                totalMileage = totalMiles,
                settingsIncluded = true,
                lastError = null
            )
            _backupStatus.value = status
            status
        }
    }

    suspend fun restoreFromUri(uri: Uri): RestoreSummary = ioMutex.withLock {
        withContext(Dispatchers.IO) {
            val raw = context.contentResolver.openInputStream(uri)?.use { input ->
                input.bufferedReader(Charsets.UTF_8).readText()
            } ?: error("Unable to read selected backup file")
            restoreFromJsonLocked(raw)
        }
    }

    suspend fun restoreFromJson(json: String): RestoreSummary = ioMutex.withLock {
        withContext(Dispatchers.IO) {
            restoreFromJsonLocked(json)
        }
    }

    private suspend fun restoreFromJsonLocked(json: String): RestoreSummary {
        val root = JSONObject(json)
        val hasDashWiseKeys = root.has("profiles") || root.has("offers") || root.has("settings")
        require(hasDashWiseKeys) { "File is not a valid DashWise backup" }

        val profiles = root.optJSONArray("profiles")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                runCatching { decodeProfile(arr.getJSONObject(i)) }.getOrNull()
            }
        } ?: emptyList()

        val offers = root.optJSONArray("offers")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                runCatching { decodeOffer(arr.getJSONObject(i)) }.getOrNull()
            }
        } ?: emptyList()

        val stops = root.optJSONArray("stops")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                runCatching { decodeStop(arr.getJSONObject(i)) }.getOrNull()
            }
        } ?: emptyList()

        val adjustments = root.optJSONArray("adjustments")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                runCatching { decodeAdjustment(arr.getJSONObject(i)) }.getOrNull()
            }
        } ?: emptyList()

        val observations = root.optJSONArray("observations")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                runCatching { decodeObservation(arr.getJSONObject(i)) }.getOrNull()
            }
        } ?: emptyList()

        repository.restoreFromBackup(
            profiles = profiles,
            offers = offers,
            stops = stops,
            adjustments = adjustments,
            observations = observations
        )

        var settingsRestored = false
        root.optJSONObject("settings")?.let { settingsJson ->
            val decoded = decodeSettings(settingsJson)
            settingsStore.updateSettings { decoded }
            settingsRestored = true
        }

        return RestoreSummary(
            profileCount = profiles.size,
            offerCount = offers.size,
            stopCount = stops.size,
            adjustmentCount = adjustments.size,
            observationCount = observations.size,
            settingsRestored = settingsRestored
        )
    }

    private fun writeToMediaStoreDownloads(json: String, fileName: String = AUTO_BACKUP_FILENAME): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching {
            val resolver = context.contentResolver
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/DashWise/"

            // Reuse existing entry owned by this install only for the rolling auto-backup file
            var existingUri: Uri? = null
            var existingDisplayName: String? = null
            if (fileName == AUTO_BACKUP_FILENAME) {
                resolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
                    "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
                    arrayOf("dashwise_auto_backup%", relativePath),
                    "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(0)
                        existingUri = ContentUris.withAppendedId(collection, id)
                        existingDisplayName = cursor.getString(1)
                    }
                }
            }

            if (existingUri != null) {
                val updated = runCatching {
                    resolver.openOutputStream(existingUri!!, "wt")?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                    true
                }.getOrDefault(false)
                if (updated) return@runCatching existingDisplayName ?: fileName
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val insertedUri = resolver.insert(collection, values) ?: return@runCatching null
            resolver.openOutputStream(insertedUri, "wt")?.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(insertedUri, values, null, null)

            var actualName: String? = null
            resolver.query(
                insertedUri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst()) {
                    actualName = c.getString(0)
                }
            }
            actualName ?: AUTO_BACKUP_FILENAME
        }.getOrNull()
    }

    private fun encodeSettings(s: DashWiseSettings): JSONObject = JSONObject().apply {
        put("automationMode", s.automationMode.name)
        put("isPaused", s.isPaused)
        put("autoDeclineConfirmation", s.autoDeclineConfirmation)
        put("autoAcceptanceVerification", s.autoAcceptanceVerification)
        put("deliveryCompletionTracking", s.deliveryCompletionTracking)
        put("addOnRecognition", s.addOnRecognition)
        put("offerSoundsEnabled", s.offerSoundsEnabled)
        put("warningSoundsEnabled", s.warningSoundsEnabled)
        put("soundVolume", s.soundVolume.toDouble())
        put("diagnosticRecordingEnabled", s.diagnosticRecordingEnabled)
        put("daiObservationEnabled", s.daiObservationEnabled)
        put("daiAdaptiveRatingEnabled", s.daiAdaptiveRatingEnabled)
        put("daiPredictiveInsightsEnabled", s.daiPredictiveInsightsEnabled)
        put("dailyEarningsGoal", s.dailyEarningsGoal)
        put("weeklyEarningsGoal", s.weeklyEarningsGoal)
        put("autoPauseDoorDashOnUber", s.autoPauseDoorDashOnUber)
        put("autoStopUberOnDoorDash", s.autoStopUberOnDoorDash)
        put("autoResumeOtherAppAfterDelivery", s.autoResumeOtherAppAfterDelivery)
        put("multiAppRemindersEnabled", s.multiAppRemindersEnabled)
        put("blockedMerchants", JSONArray().apply {
            s.blockedMerchants.forEach { bm ->
                put(JSONObject().apply {
                    put("name", bm.name)
                    put("autoDecline", bm.autoDecline)
                })
            }
        })
    }

    private fun decodeSettings(j: JSONObject): DashWiseSettings = DashWiseSettings(
        automationMode = runCatching {
            AutomationMode.valueOf(j.optString("automationMode", AutomationMode.MONITORING_ONLY.name))
        }.getOrDefault(AutomationMode.MONITORING_ONLY),
        isPaused = j.optBoolean("isPaused", false),
        autoDeclineConfirmation = j.optBoolean("autoDeclineConfirmation", true),
        autoAcceptanceVerification = j.optBoolean("autoAcceptanceVerification", true),
        deliveryCompletionTracking = j.optBoolean("deliveryCompletionTracking", true),
        addOnRecognition = j.optBoolean("addOnRecognition", true),
        offerSoundsEnabled = j.optBoolean("offerSoundsEnabled", true),
        warningSoundsEnabled = j.optBoolean("warningSoundsEnabled", true),
        soundVolume = j.optDouble("soundVolume", 0.8).toFloat().coerceIn(0f, 1f),
        diagnosticRecordingEnabled = j.optBoolean("diagnosticRecordingEnabled", true),
        daiObservationEnabled = j.optBoolean("daiObservationEnabled", true),
        daiAdaptiveRatingEnabled = j.optBoolean("daiAdaptiveRatingEnabled", false),
        daiPredictiveInsightsEnabled = j.optBoolean("daiPredictiveInsightsEnabled", true),
        dailyEarningsGoal = j.optDouble("dailyEarningsGoal", 200.0),
        weeklyEarningsGoal = j.optDouble("weeklyEarningsGoal", 1000.0),
        autoPauseDoorDashOnUber = j.optBoolean("autoPauseDoorDashOnUber", false),
        autoStopUberOnDoorDash = j.optBoolean("autoStopUberOnDoorDash", false),
        autoResumeOtherAppAfterDelivery = j.optBoolean("autoResumeOtherAppAfterDelivery", false),
        multiAppRemindersEnabled = j.optBoolean("multiAppRemindersEnabled", true),
        blockedMerchants = j.optJSONArray("blockedMerchants")?.let { arr ->
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "").trim()
                    if (name.isNotEmpty()) {
                        add(
                            com.example.dashwise.model.BlockedMerchant(
                                name = name,
                                autoDecline = obj.optBoolean("autoDecline", true)
                            )
                        )
                    }
                }
            }
        } ?: emptyList()
    )

    private fun encodeProfile(p: RuleProfileEntity): JSONObject = JSONObject().apply {
        put("id", p.id)
        put("name", p.name)
        put("isSelected", p.isSelected)
        put("useCustomRules", p.useCustomRules)
        put("autoAcceptEnabled", p.autoAcceptEnabled)
        put("autoDeclineEnabled", p.autoDeclineEnabled)
        put("deliveryMinPayout", p.deliveryMinPayout)
        put("deliveryTargetDollarsPerMile", p.deliveryTargetDollarsPerMile)
        put("deliveryTargetHourly", p.deliveryTargetHourly)
        put("deliveryIdealDistance", p.deliveryIdealDistance)
        put("deliveryMaxDistance", p.deliveryMaxDistance)
        put("deliveryIdealDuration", p.deliveryIdealDuration)
        put("deliveryMaxDuration", p.deliveryMaxDuration)
        put("deliveryMaxPickups", p.deliveryMaxPickups)
        put("deliveryMaxDropoffs", p.deliveryMaxDropoffs)
        put("deliveryMinSmartRating", p.deliveryMinSmartRating)
        put("vehicleExpensePerMile", p.vehicleExpensePerMile)
        put("returnTravelAdjustmentPercent", p.returnTravelAdjustmentPercent)
        put("returnTravelSpeedMph", p.returnTravelSpeedMph)
        put("vehicleMpg", p.vehicleMpg)
        put("gasPricePerGallon", p.gasPricePerGallon)
        put("fareBenchmark", p.fareBenchmark)
        put("autoAcceptMinScore", p.autoAcceptMinScore)
        put("autoDeclineBelowScore", p.autoDeclineBelowScore)
        put("shoppingMinPayout", p.shoppingMinPayout)
        put("shoppingTargetHourly", p.shoppingTargetHourly)
        put("shoppingTargetDollarsPerMile", p.shoppingTargetDollarsPerMile)
        put("shoppingIdealMileage", p.shoppingIdealMileage)
        put("shoppingMaxMileage", p.shoppingMaxMileage)
        put("shoppingIdealItemCount", p.shoppingIdealItemCount)
        put("shoppingMaxItemCount", p.shoppingMaxItemCount)
        put("shoppingMaxUnitCount", p.shoppingMaxUnitCount)
        put("shoppingMaxDuration", p.shoppingMaxDuration)
        put("shoppingMinutesPerUniqueItem", p.shoppingMinutesPerUniqueItem)
        put("shoppingMinutesPerAdditionalUnit", p.shoppingMinutesPerAdditionalUnit)
        put("shoppingCheckoutMinutes", p.shoppingCheckoutMinutes)
        put("quickShoppingProtectionEnabled", p.quickShoppingProtectionEnabled)
        put("heavyItemPenaltyPoints", p.heavyItemPenaltyPoints)
        put("customRatingBalanceEnabled", p.customRatingBalanceEnabled)
        put("deliveryWeightHourly", p.deliveryWeightHourly)
        put("deliveryWeightMileage", p.deliveryWeightMileage)
        put("deliveryWeightPayout", p.deliveryWeightPayout)
        put("deliveryWeightFuel", p.deliveryWeightFuel)
        put("shoppingWeightItems", p.shoppingWeightItems)
        put("shoppingWeightHourly", p.shoppingWeightHourly)
        put("shoppingWeightMileage", p.shoppingWeightMileage)
        put("shoppingWeightPayout", p.shoppingWeightPayout)
        put("shoppingWeightEfficiency", p.shoppingWeightEfficiency)
        put("shoppingWeightFuel", p.shoppingWeightFuel)
        putNullableDouble("filterMinPayout", p.filterMinPayout)
        putNullableDouble("filterMinEffectiveHourly", p.filterMinEffectiveHourly)
        putNullableDouble("filterMinEffectiveDpm", p.filterMinEffectiveDpm)
        putNullableDouble("filterMaxListedDistance", p.filterMaxListedDistance)
        putNullableInt("filterMaxListedDuration", p.filterMaxListedDuration)
        putNullableInt("filterMaxShoppingItems", p.filterMaxShoppingItems)
        put("createdAt", p.createdAt)
        put("updatedAt", p.updatedAt)
    }

    private fun decodeProfile(j: JSONObject): RuleProfileEntity = RuleProfileEntity(
        id = j.getString("id"),
        name = j.getString("name"),
        isSelected = j.optBoolean("isSelected", false),
        useCustomRules = j.optBoolean("useCustomRules", false),
        autoAcceptEnabled = j.optBoolean("autoAcceptEnabled", false),
        autoDeclineEnabled = j.optBoolean("autoDeclineEnabled", false),
        deliveryMinPayout = j.optDouble("deliveryMinPayout", 7.0),
        deliveryTargetDollarsPerMile = j.optDouble("deliveryTargetDollarsPerMile", 2.0),
        deliveryTargetHourly = j.optDouble("deliveryTargetHourly", 20.0),
        deliveryIdealDistance = j.optDouble("deliveryIdealDistance", 5.0),
        deliveryMaxDistance = j.optDouble("deliveryMaxDistance", 15.0),
        deliveryIdealDuration = j.optInt("deliveryIdealDuration", 20),
        deliveryMaxDuration = j.optInt("deliveryMaxDuration", 60),
        deliveryMaxPickups = j.optInt("deliveryMaxPickups", 2),
        deliveryMaxDropoffs = j.optInt("deliveryMaxDropoffs", 2),
        deliveryMinSmartRating = j.optInt("deliveryMinSmartRating", 70),
        vehicleExpensePerMile = j.optDouble("vehicleExpensePerMile", 0.35),
        returnTravelAdjustmentPercent = j.optDouble("returnTravelAdjustmentPercent", 70.0),
        returnTravelSpeedMph = j.optDouble("returnTravelSpeedMph", 25.0),
        vehicleMpg = j.optDouble("vehicleMpg", 22.0),
        gasPricePerGallon = j.optDouble("gasPricePerGallon", 3.41),
        fareBenchmark = j.optDouble("fareBenchmark", 7.0),
        autoAcceptMinScore = j.optInt("autoAcceptMinScore", 80),
        autoDeclineBelowScore = j.optInt("autoDeclineBelowScore", 70),
        shoppingMinPayout = j.optDouble("shoppingMinPayout", 7.0),
        shoppingTargetHourly = j.optDouble("shoppingTargetHourly", 20.0),
        shoppingTargetDollarsPerMile = j.optDouble("shoppingTargetDollarsPerMile", 2.0),
        shoppingIdealMileage = j.optDouble("shoppingIdealMileage", 5.0),
        shoppingMaxMileage = j.optDouble("shoppingMaxMileage", 15.0),
        shoppingIdealItemCount = j.optInt("shoppingIdealItemCount", 5),
        shoppingMaxItemCount = j.optInt("shoppingMaxItemCount", 30),
        shoppingMaxUnitCount = j.optInt("shoppingMaxUnitCount", 50),
        shoppingMaxDuration = j.optInt("shoppingMaxDuration", 45),
        shoppingMinutesPerUniqueItem = j.optDouble("shoppingMinutesPerUniqueItem", 2.0),
        shoppingMinutesPerAdditionalUnit = j.optDouble("shoppingMinutesPerAdditionalUnit", 0.5),
        shoppingCheckoutMinutes = j.optDouble("shoppingCheckoutMinutes", 5.0),
        quickShoppingProtectionEnabled = j.optBoolean("quickShoppingProtectionEnabled", true),
        heavyItemPenaltyPoints = j.optInt("heavyItemPenaltyPoints", 10),
        customRatingBalanceEnabled = j.optBoolean("customRatingBalanceEnabled", false),
        deliveryWeightHourly = j.optInt("deliveryWeightHourly", 35),
        deliveryWeightMileage = j.optInt("deliveryWeightMileage", 40),
        deliveryWeightPayout = j.optInt("deliveryWeightPayout", 20),
        deliveryWeightFuel = j.optInt("deliveryWeightFuel", 5),
        shoppingWeightItems = j.optInt("shoppingWeightItems", 35),
        shoppingWeightHourly = j.optInt("shoppingWeightHourly", 25),
        shoppingWeightMileage = j.optInt("shoppingWeightMileage", 20),
        shoppingWeightPayout = j.optInt("shoppingWeightPayout", 10),
        shoppingWeightEfficiency = j.optInt("shoppingWeightEfficiency", 5),
        shoppingWeightFuel = j.optInt("shoppingWeightFuel", 5),
        filterMinPayout = j.optNullableDouble("filterMinPayout"),
        filterMinEffectiveHourly = j.optNullableDouble("filterMinEffectiveHourly"),
        filterMinEffectiveDpm = j.optNullableDouble("filterMinEffectiveDpm"),
        filterMaxListedDistance = j.optNullableDouble("filterMaxListedDistance"),
        filterMaxListedDuration = j.optNullableInt("filterMaxListedDuration"),
        filterMaxShoppingItems = j.optNullableInt("filterMaxShoppingItems"),
        createdAt = j.optLong("createdAt", System.currentTimeMillis()),
        updatedAt = j.optLong("updatedAt", System.currentTimeMillis())
    )

    private fun encodeOffer(o: OfferEntity): JSONObject = JSONObject().apply {
        put("id", o.id)
        put("anonymousOrderId", o.anonymousOrderId)
        put("fingerprint", o.fingerprint)
        put("platform", o.platform.name)
        put("merchantName", o.merchantName)
        put("merchantLocationId", o.merchantLocationId)
        put("offeredPayout", o.offeredPayout)
        putNullableDouble("verifiedFinalPayout", o.verifiedFinalPayout)
        put("additionalTip", o.additionalTip)
        put("tipIdempotencyKeys", o.tipIdempotencyKeys)
        put("listedMileage", o.listedMileage)
        putNullableDouble("actualMileage", o.actualMileage)
        put("estimatedMinutes", o.estimatedMinutes)
        putNullableInt("actualMinutes", o.actualMinutes)
        put("pickupCount", o.pickupCount)
        put("dropoffCount", o.dropoffCount)
        put("isShopping", o.isShopping)
        put("shoppingItemCount", o.shoppingItemCount)
        put("shoppingUnitCount", o.shoppingUnitCount)
        put("isStacked", o.isStacked)
        put("isAddOn", o.isAddOn)
        putNullableString("parentSessionId", o.parentSessionId)
        put("isMixedStack", o.isMixedStack)
        put("smartRating", o.smartRating)
        put("ratingCategory", o.ratingCategory.name)
        put("dollarsPerMile", o.dollarsPerMile)
        put("estimatedHourly", o.estimatedHourly)
        put("estimatedExpense", o.estimatedExpense)
        put("estimatedProfit", o.estimatedProfit)
        put("status", o.status.name)
        put("workflowType", o.workflowType.name)
        put("requirementsCsv", o.requirementsCsv)
        put("potentialAdditionalTip", o.potentialAdditionalTip)
        put("isHeavyItem", o.isHeavyItem)
        put("isSimulated", o.isSimulated)
        put("isHistoryCleared", o.isHistoryCleared)
        put("notes", o.notes)
        put("createdAt", o.createdAt)
        putNullableLong("decisionRequestedAt", o.decisionRequestedAt)
        putNullableLong("nativeTapDispatchedAt", o.nativeTapDispatchedAt)
        putNullableLong("confirmationDispatchedAt", o.confirmationDispatchedAt)
        putNullableLong("outcomeVerifiedAt", o.outcomeVerifiedAt)
        putNullableLong("arrivedAtMerchantAt", o.arrivedAtMerchantAt)
        putNullableLong("pickedUpAt", o.pickedUpAt)
        putNullableLong("completedAt", o.completedAt)
        putNullableInt("merchantWaitSeconds", o.merchantWaitSeconds)
    }

    private fun decodeOffer(j: JSONObject): OfferEntity = OfferEntity(
        id = j.getString("id"),
        anonymousOrderId = j.optString("anonymousOrderId", "ORD-RESTORED"),
        fingerprint = j.optString("fingerprint", ""),
        platform = runCatching { DeliveryPlatform.valueOf(j.optString("platform", "DOORDASH")) }
            .getOrDefault(DeliveryPlatform.DOORDASH),
        merchantName = j.optString("merchantName", "Unknown Merchant"),
        merchantLocationId = j.optString("merchantLocationId", ""),
        offeredPayout = j.optDouble("offeredPayout", 0.0),
        verifiedFinalPayout = j.optNullableDouble("verifiedFinalPayout"),
        additionalTip = j.optDouble("additionalTip", 0.0),
        tipIdempotencyKeys = j.optString("tipIdempotencyKeys", ""),
        listedMileage = j.optDouble("listedMileage", 0.0),
        actualMileage = j.optNullableDouble("actualMileage"),
        estimatedMinutes = j.optInt("estimatedMinutes", 15),
        actualMinutes = j.optNullableInt("actualMinutes"),
        pickupCount = j.optInt("pickupCount", 1),
        dropoffCount = j.optInt("dropoffCount", 1),
        isShopping = j.optBoolean("isShopping", false),
        shoppingItemCount = j.optInt("shoppingItemCount", 0),
        shoppingUnitCount = j.optInt("shoppingUnitCount", 0),
        isStacked = j.optBoolean("isStacked", false),
        isAddOn = j.optBoolean("isAddOn", false),
        parentSessionId = j.optNullableString("parentSessionId"),
        isMixedStack = j.optBoolean("isMixedStack", false),
        smartRating = j.optInt("smartRating", 0),
        ratingCategory = runCatching { RatingCategory.valueOf(j.optString("ratingCategory", "MARGINAL")) }
            .getOrDefault(RatingCategory.MARGINAL),
        dollarsPerMile = j.optDouble("dollarsPerMile", 0.0),
        estimatedHourly = j.optDouble("estimatedHourly", 0.0),
        estimatedExpense = j.optDouble("estimatedExpense", 0.0),
        estimatedProfit = j.optDouble("estimatedProfit", 0.0),
        status = runCatching { OfferStatus.valueOf(j.optString("status", "OFFER_VERIFIED")) }
            .getOrDefault(OfferStatus.OFFER_VERIFIED),
        workflowType = runCatching { DeliveryWorkflowType.valueOf(j.optString("workflowType", "STANDARD")) }
            .getOrDefault(DeliveryWorkflowType.STANDARD),
        requirementsCsv = j.optString("requirementsCsv", ""),
        potentialAdditionalTip = j.optBoolean("potentialAdditionalTip", false),
        isHeavyItem = j.optBoolean("isHeavyItem", false),
        isSimulated = j.optBoolean("isSimulated", false),
        isHistoryCleared = j.optBoolean("isHistoryCleared", false),
        notes = j.optString("notes", ""),
        createdAt = j.optLong("createdAt", System.currentTimeMillis()),
        decisionRequestedAt = j.optNullableLong("decisionRequestedAt"),
        nativeTapDispatchedAt = j.optNullableLong("nativeTapDispatchedAt"),
        confirmationDispatchedAt = j.optNullableLong("confirmationDispatchedAt"),
        outcomeVerifiedAt = j.optNullableLong("outcomeVerifiedAt"),
        arrivedAtMerchantAt = j.optNullableLong("arrivedAtMerchantAt"),
        pickedUpAt = j.optNullableLong("pickedUpAt"),
        completedAt = j.optNullableLong("completedAt"),
        merchantWaitSeconds = j.optNullableInt("merchantWaitSeconds")
    )

    private fun encodeStop(s: DeliveryStopEntity): JSONObject = JSONObject().apply {
        put("id", s.id)
        put("sessionId", s.sessionId)
        put("stopIndex", s.stopIndex)
        put("merchantName", s.merchantName)
        put("customerLabel", s.customerLabel)
        put("isShoppingStop", s.isShoppingStop)
        put("shoppingItemCount", s.shoppingItemCount)
        put("workflowType", s.workflowType.name)
        put("status", s.status.name)
        putNullableString("evidenceKey", s.evidenceKey)
        putNullableLong("completedAt", s.completedAt)
        put("sourceOfferId", s.sourceOfferId)
    }

    private fun decodeStop(j: JSONObject): DeliveryStopEntity = DeliveryStopEntity(
        id = j.getString("id"),
        sessionId = j.getString("sessionId"),
        stopIndex = j.optInt("stopIndex", 0),
        merchantName = j.optString("merchantName", ""),
        customerLabel = j.optString("customerLabel", "Customer"),
        isShoppingStop = j.optBoolean("isShoppingStop", false),
        shoppingItemCount = j.optInt("shoppingItemCount", 0),
        workflowType = runCatching { DeliveryWorkflowType.valueOf(j.optString("workflowType", "STANDARD")) }
            .getOrDefault(DeliveryWorkflowType.STANDARD),
        status = runCatching { StopStatus.valueOf(j.optString("status", "PENDING")) }
            .getOrDefault(StopStatus.PENDING),
        evidenceKey = j.optNullableString("evidenceKey"),
        completedAt = j.optNullableLong("completedAt"),
        sourceOfferId = j.optString("sourceOfferId", "")
    )

    private fun encodeAdjustment(a: EarningsAdjustmentEntity): JSONObject = JSONObject().apply {
        put("id", a.id)
        put("amount", a.amount)
        put("dateEpochMillis", a.dateEpochMillis)
        putNullableString("merchantName", a.merchantName)
        put("reason", a.reason)
        putNullableString("reconciledOfferId", a.reconciledOfferId)
        put("createdAt", a.createdAt)
    }

    private fun decodeAdjustment(j: JSONObject): EarningsAdjustmentEntity = EarningsAdjustmentEntity(
        id = j.getString("id"),
        amount = j.optDouble("amount", 0.0),
        dateEpochMillis = j.optLong("dateEpochMillis", System.currentTimeMillis()),
        merchantName = j.optNullableString("merchantName"),
        reason = j.optString("reason", ""),
        reconciledOfferId = j.optNullableString("reconciledOfferId"),
        createdAt = j.optLong("createdAt", System.currentTimeMillis())
    )

    private fun encodeObservation(o: MerchantObservationEntity): JSONObject = JSONObject().apply {
        put("offerId", o.offerId)
        put("merchantName", o.merchantName)
        put("merchantLocationId", o.merchantLocationId)
        put("zoneId", o.zoneId)
        put("dayOfWeek", o.dayOfWeek)
        put("hourOfDay", o.hourOfDay)
        put("waitSeconds", o.waitSeconds)
        put("isShopping", o.isShopping)
        put("shoppingItems", o.shoppingItems)
        put("estimatedMinutes", o.estimatedMinutes)
        put("actualMinutes", o.actualMinutes)
        put("offeredPayout", o.offeredPayout)
        put("finalPayout", o.finalPayout)
        put("listedMileage", o.listedMileage)
        putNullableDouble("actualMileage", o.actualMileage)
        put("observedAt", o.observedAt)
    }

    private fun decodeObservation(j: JSONObject): MerchantObservationEntity = MerchantObservationEntity(
        id = 0L,
        offerId = j.optString("offerId", ""),
        merchantName = j.optString("merchantName", ""),
        merchantLocationId = j.optString("merchantLocationId", ""),
        zoneId = j.optString("zoneId", "Primary Zone"),
        dayOfWeek = j.optInt("dayOfWeek", 1),
        hourOfDay = j.optInt("hourOfDay", 12),
        waitSeconds = j.optInt("waitSeconds", 0),
        isShopping = j.optBoolean("isShopping", false),
        shoppingItems = j.optInt("shoppingItems", 0),
        estimatedMinutes = j.optInt("estimatedMinutes", 15),
        actualMinutes = j.optInt("actualMinutes", 15),
        offeredPayout = j.optDouble("offeredPayout", 0.0),
        finalPayout = j.optDouble("finalPayout", 0.0),
        listedMileage = j.optDouble("listedMileage", 0.0),
        actualMileage = j.optNullableDouble("actualMileage"),
        observedAt = j.optLong("observedAt", System.currentTimeMillis())
    )

    private fun JSONObject.putNullableDouble(key: String, value: Double?) {
        if (value != null) put(key, value) else put(key, JSONObject.NULL)
    }

    private fun JSONObject.putNullableInt(key: String, value: Int?) {
        if (value != null) put(key, value) else put(key, JSONObject.NULL)
    }

    private fun JSONObject.putNullableLong(key: String, value: Long?) {
        if (value != null) put(key, value) else put(key, JSONObject.NULL)
    }

    private fun JSONObject.putNullableString(key: String, value: String?) {
        if (value != null) put(key, value) else put(key, JSONObject.NULL)
    }

    private fun JSONObject.optNullableDouble(key: String): Double? =
        if (!has(key) || isNull(key)) null else optDouble(key)

    private fun JSONObject.optNullableInt(key: String): Int? =
        if (!has(key) || isNull(key)) null else optInt(key)

    private fun JSONObject.optNullableLong(key: String): Long? =
        if (!has(key) || isNull(key)) null else optLong(key)

    private fun JSONObject.optNullableString(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key)
}
