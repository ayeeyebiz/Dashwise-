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
    @TypeConverter fun toRatingCategory(v: String): RatingCategory =
        runCatching { RatingCategory.valueOf(v) }.getOrDefault(RatingCategory.AVERAGE)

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
    version = 2,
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

        /**
         * Preserves all historical earnings, offers, profiles, adjustments, and diagnostics
         * across application schema upgrades (v1 -> v2 adds zoneId to merchant_observations
         * and reconciledOfferId to earnings_adjustments without losing any rows).
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                if (!hasColumn(db, "merchant_observations", "zoneId")) {
                    db.execSQL(
                        "ALTER TABLE merchant_observations ADD COLUMN zoneId TEXT NOT NULL DEFAULT 'Primary Zone'"
                    )
                }
                if (!hasColumn(db, "earnings_adjustments", "reconciledOfferId")) {
                    db.execSQL(
                        "ALTER TABLE earnings_adjustments ADD COLUMN reconciledOfferId TEXT"
                    )
                }
            }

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
        }

        fun build(context: Context): DashWiseDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                DashWiseDatabase::class.java,
                DATABASE_NAME
            )
                .addMigrations(MIGRATION_1_2)
                .build()
        }

        fun buildInMemory(context: Context): DashWiseDatabase {
            return Room.inMemoryDatabaseBuilder(
                context.applicationContext,
                DashWiseDatabase::class.java
            )
                .allowMainThreadQueries()
                .addMigrations(MIGRATION_1_2)
                .build()
        }
    }
}
