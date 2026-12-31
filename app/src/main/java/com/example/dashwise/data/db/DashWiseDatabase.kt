package com.example.dashwise.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.dashwise.model.DeliveryPlatform
import com.example.dashwise.model.DeliveryWorkflowType
import com.example.dashwise.model.OfferStatus
import com.example.dashwise.model.RatingCategory
import com.example.dashwise.model.StopStatus

class DashWiseTypeConverters {
    @TypeConverter fun fromPlatform(v: DeliveryPlatform): String = v.name
    @TypeConverter fun toPlatform(v: String): DeliveryPlatform =
        runCatching { DeliveryPlatform.valueOf(v) }.getOrDefault(DeliveryPlatform.DOORDASH)

    @TypeConverter fun fromRatingCategory(v: RatingCategory): String = v.name
    @TypeConverter fun toRatingCategory(v: String): RatingCategory = when (v) {
        "AVERAGE" -> RatingCategory.MARGINAL
        "VERY_POOR" -> RatingCategory.REJECT
        else -> runCatching { RatingCategory.valueOf(v) }.getOrDefault(RatingCategory.MARGINAL)
    }

    @TypeConverter fun fromOfferStatus(v: OfferStatus): String = v.name
    @TypeConverter fun toOfferStatus(v: String): OfferStatus =
        runCatching { OfferStatus.valueOf(v) }.getOrDefault(OfferStatus.OFFER_RECEIVED)

    @TypeConverter fun fromStopStatus(v: StopStatus): String = v.name
    @TypeConverter fun toStopStatus(v: String): StopStatus =
        runCatching { StopStatus.valueOf(v) }.getOrDefault(StopStatus.PENDING)

    @TypeConverter fun fromWorkflowType(v: DeliveryWorkflowType): String = v.name
    @TypeConverter fun toWorkflowType(v: String): DeliveryWorkflowType =
        runCatching { DeliveryWorkflowType.valueOf(v) }.getOrDefault(DeliveryWorkflowType.STANDARD)
}

@Database(
    entities = [
        OfferEntity::class,
        DeliveryStopEntity::class,
        RuleProfileEntity::class,
        EarningsAdjustmentEntity::class,
        LifecycleEventEntity::class,
        DiagnosticSessionEntity::class,
        MerchantObservationEntity::class
    ],
    version = 3,
    exportSchema = false
)
@TypeConverters(DashWiseTypeConverters::class)
abstract class DashWiseDatabase : RoomDatabase() {
    abstract fun offerDao(): OfferDao
    abstract fun deliveryStopDao(): DeliveryStopDao
    abstract fun ruleProfileDao(): RuleProfileDao
    abstract fun earningsAdjustmentDao(): EarningsAdjustmentDao
    abstract fun lifecycleEventDao(): LifecycleEventDao
    abstract fun diagnosticSessionDao(): DiagnosticSessionDao
    abstract fun merchantObservationDao(): MerchantObservationDao

    companion object {
        const val DATABASE_NAME = "dashwise_local.db"

        private fun hasColumn(
            db: SupportSQLiteDatabase,
            tableName: String,
            columnName: String
        ): Boolean {
            db.query("PRAGMA table_info($tableName)").use { cursor ->
                val nameIdx = cursor.getColumnIndex("name")
                while (cursor.moveToNext()) {
                    if (nameIdx >= 0 && cursor.getString(nameIdx) == columnName) {
                        return true
                    }
                }
            }
            return false
        }

        private fun addColumnIfMissing(
            db: SupportSQLiteDatabase,
            table: String,
            column: String,
            definition: String
        ) {
            if (!hasColumn(db, table, column)) {
                db.execSQL("ALTER TABLE $table ADD COLUMN $column $definition")
            }
        }

        /**
         * Preserves all historical earnings, offers, profiles, adjustments, and diagnostics
         * across application schema upgrades (v1 -> v2).
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(db, "merchant_observations", "zoneId", "TEXT NOT NULL DEFAULT 'Primary Zone'")
                addColumnIfMissing(db, "earnings_adjustments", "reconciledOfferId", "TEXT")
            }
        }

        /**
         * Lossless v2 -> v3 migration adding Smart Rating Engine parameters, custom weight balance,
         * optional filters, fuel/return travel settings, and heavy-item tracking without erasing any rows.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                addColumnIfMissing(db, "offers", "isHeavyItem", "INTEGER NOT NULL DEFAULT 0")

                addColumnIfMissing(db, "rule_profiles", "returnTravelSpeedMph", "REAL NOT NULL DEFAULT 25.0")
                addColumnIfMissing(db, "rule_profiles", "vehicleMpg", "REAL NOT NULL DEFAULT 22.0")
                addColumnIfMissing(db, "rule_profiles", "gasPricePerGallon", "REAL NOT NULL DEFAULT 3.41")
                addColumnIfMissing(db, "rule_profiles", "fareBenchmark", "REAL NOT NULL DEFAULT 7.0")
                addColumnIfMissing(db, "rule_profiles", "autoAcceptMinScore", "INTEGER NOT NULL DEFAULT 80")
                addColumnIfMissing(db, "rule_profiles", "autoDeclineBelowScore", "INTEGER NOT NULL DEFAULT 70")
                addColumnIfMissing(db, "rule_profiles", "shoppingMinutesPerUniqueItem", "REAL NOT NULL DEFAULT 2.0")
                addColumnIfMissing(db, "rule_profiles", "shoppingMinutesPerAdditionalUnit", "REAL NOT NULL DEFAULT 0.5")
                addColumnIfMissing(db, "rule_profiles", "shoppingCheckoutMinutes", "REAL NOT NULL DEFAULT 5.0")
                addColumnIfMissing(db, "rule_profiles", "quickShoppingProtectionEnabled", "INTEGER NOT NULL DEFAULT 1")
                addColumnIfMissing(db, "rule_profiles", "heavyItemPenaltyPoints", "INTEGER NOT NULL DEFAULT 10")
                addColumnIfMissing(db, "rule_profiles", "customRatingBalanceEnabled", "INTEGER NOT NULL DEFAULT 0")
                addColumnIfMissing(db, "rule_profiles", "deliveryWeightHourly", "INTEGER NOT NULL DEFAULT 35")
                addColumnIfMissing(db, "rule_profiles", "deliveryWeightMileage", "INTEGER NOT NULL DEFAULT 40")
                addColumnIfMissing(db, "rule_profiles", "deliveryWeightPayout", "INTEGER NOT NULL DEFAULT 20")
                addColumnIfMissing(db, "rule_profiles", "deliveryWeightFuel", "INTEGER NOT NULL DEFAULT 5")
                addColumnIfMissing(db, "rule_profiles", "shoppingWeightItems", "INTEGER NOT NULL DEFAULT 35")
                addColumnIfMissing(db, "rule_profiles", "shoppingWeightHourly", "INTEGER NOT NULL DEFAULT 25")
                addColumnIfMissing(db, "rule_profiles", "shoppingWeightMileage", "INTEGER NOT NULL DEFAULT 20")
                addColumnIfMissing(db, "rule_profiles", "shoppingWeightPayout", "INTEGER NOT NULL DEFAULT 10")
                addColumnIfMissing(db, "rule_profiles", "shoppingWeightEfficiency", "INTEGER NOT NULL DEFAULT 5")
                addColumnIfMissing(db, "rule_profiles", "shoppingWeightFuel", "INTEGER NOT NULL DEFAULT 5")
                addColumnIfMissing(db, "rule_profiles", "filterMinPayout", "REAL")
                addColumnIfMissing(db, "rule_profiles", "filterMinEffectiveHourly", "REAL")
                addColumnIfMissing(db, "rule_profiles", "filterMinEffectiveDpm", "REAL")
                addColumnIfMissing(db, "rule_profiles", "filterMaxListedDistance", "REAL")
                addColumnIfMissing(db, "rule_profiles", "filterMaxListedDuration", "INTEGER")
                addColumnIfMissing(db, "rule_profiles", "filterMaxShoppingItems", "INTEGER")
            }
        }

        fun build(context: Context): DashWiseDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                DashWiseDatabase::class.java,
                DATABASE_NAME
            )
                .setJournalMode(JournalMode.TRUNCATE)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .build()
        }

        fun buildInMemory(context: Context): DashWiseDatabase {
            return Room.inMemoryDatabaseBuilder(
                context.applicationContext,
                DashWiseDatabase::class.java
            )
                .allowMainThreadQueries()
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .build()
        }
    }
}
