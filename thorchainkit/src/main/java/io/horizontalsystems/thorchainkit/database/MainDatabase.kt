package io.horizontalsystems.thorchainkit.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import io.horizontalsystems.thorchainkit.models.Balance
import io.horizontalsystems.thorchainkit.models.Bond
import io.horizontalsystems.thorchainkit.models.LastBlockHeight
import io.horizontalsystems.thorchainkit.models.Transaction
import io.horizontalsystems.thorchainkit.models.TransactionSyncState

@Database(
    entities = [
        LastBlockHeight::class,
        Balance::class,
        Transaction::class,
        TransactionSyncState::class,
        Bond::class,
    ],
    version = 5,
    exportSchema = false
)
@TypeConverters(RoomTypeConverters::class)
abstract class MainDatabase : RoomDatabase() {

    abstract fun lastBlockHeightDao(): LastBlockHeightDao
    abstract fun balanceDao(): BalanceDao
    abstract fun transactionDao(): TransactionDao
    abstract fun bondDao(): BondDao

    companion object {

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE TransactionSyncState ADD COLUMN backfillPageToken TEXT")
            }
        }

        // timestamps were stored in milliseconds (Midgard nanoseconds / 1_000_000)
        // while consumers expect unix seconds
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("UPDATE `Transaction` SET timestamp = timestamp / 1000")
                db.execSQL("UPDATE TransactionSyncState SET lastTimestamp = lastTimestamp / 1000")
            }
        }

        // failed actions were stored with Midgard's indexing status "success"
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("UPDATE `Transaction` SET status = 'failed' WHERE type = 'failed'")
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS `Bond` (`nodeAddress` TEXT NOT NULL, `amount` TEXT NOT NULL, `status` TEXT NOT NULL, PRIMARY KEY(`nodeAddress`))")
            }
        }

        fun getInstance(context: Context, databaseName: String): MainDatabase {
            return Room.databaseBuilder(context, MainDatabase::class.java, databaseName)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                // last resort only: everything stored is a re-syncable cache (no keys)
                .fallbackToDestructiveMigration()
                .allowMainThreadQueries()
                .build()
        }
    }
}
