package com.shelfpulse.ai.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        InventorySessionEntity::class,
        ShelfScanRecordEntity::class,
        ProductCatalogEntity::class,
        SyncUncertainRecipientEntity::class,
        SyncRecipientSettlementEntity::class
    ],
    version = 8,
    exportSchema = false
)
abstract class ShelfPulseDatabase : RoomDatabase() {

    abstract fun inventoryDao(): InventoryDao
    abstract fun productCatalogDao(): ProductCatalogDao
    abstract fun portableInventoryDao(): PortableInventoryDao

    companion object {
        @Volatile
        private var INSTANCE: ShelfPulseDatabase? = null

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE inventory_sessions ADD COLUMN rawBoxCount INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE inventory_sessions ADD COLUMN mergedBoxCount INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE inventory_sessions ADD COLUMN tileCount INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE inventory_sessions ADD COLUMN durationMs INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS product_catalog (
                        barcode TEXT NOT NULL PRIMARY KEY,
                        name TEXT NOT NULL,
                        brand TEXT NOT NULL DEFAULT '',
                        expectedStock INTEGER NOT NULL DEFAULT 0,
                        unitPrice REAL NOT NULL DEFAULT 0.0,
                        updatedAt INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
                database.execSQL("ALTER TABLE inventory_sessions ADD COLUMN barcode TEXT DEFAULT NULL")
                database.execSQL("ALTER TABLE inventory_sessions ADD COLUMN productName TEXT DEFAULT NULL")
                database.execSQL("ALTER TABLE inventory_sessions ADD COLUMN expectedStock INTEGER DEFAULT NULL")
                database.execSQL("ALTER TABLE inventory_sessions ADD COLUMN unitPrice REAL DEFAULT NULL")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE inventory_sessions ADD COLUMN syncStatus TEXT NOT NULL DEFAULT 'LOCAL_ONLY'")
                database.execSQL("ALTER TABLE inventory_sessions ADD COLUMN lastSyncedAt INTEGER")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE inventory_sessions ADD COLUMN photoPath TEXT")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE inventory_sessions ADD COLUMN depthMultiplier INTEGER NOT NULL DEFAULT 1")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE inventory_sessions ADD COLUMN syncConnectionId TEXT")
                database.execSQL("ALTER TABLE inventory_sessions ADD COLUMN syncRevision INTEGER NOT NULL DEFAULT 0")
                database.execSQL("ALTER TABLE inventory_sessions ADD COLUMN syncRecipientLabel TEXT")
                database.execSQL("CREATE TABLE IF NOT EXISTS sync_uncertain_recipients (sessionId INTEGER NOT NULL, connectionKey TEXT NOT NULL, recipientLabel TEXT, PRIMARY KEY(sessionId, connectionKey), FOREIGN KEY(sessionId) REFERENCES inventory_sessions(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_sync_uncertain_recipients_sessionId ON sync_uncertain_recipients(sessionId)")
                // v6 could retry queued/failed sends with no recorded recipient.
                // Keep their possible prior delivery visible after any future requeue.
                database.execSQL("INSERT INTO sync_uncertain_recipients(sessionId, connectionKey, recipientLabel) SELECT id, '<unknown>', NULL FROM inventory_sessions WHERE syncStatus IN ('QUEUED','FAILED','SENDING','UNCERTAIN')")
                database.execSQL("UPDATE inventory_sessions SET syncStatus = 'UNCERTAIN', lastSyncedAt = NULL WHERE syncStatus IN ('QUEUED','FAILED','SENDING','UNCERTAIN')")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("CREATE TABLE IF NOT EXISTS sync_recipient_settlements (sessionId INTEGER NOT NULL, connectionKey TEXT NOT NULL, settledRevision INTEGER NOT NULL, recipientLabel TEXT, reviewedStatus TEXT NOT NULL, settledAt INTEGER NOT NULL, PRIMARY KEY(sessionId, connectionKey, settledRevision), FOREIGN KEY(sessionId) REFERENCES inventory_sessions(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                database.execSQL("CREATE INDEX IF NOT EXISTS index_sync_recipient_settlements_sessionId ON sync_recipient_settlements(sessionId)")
            }
        }

        fun getInstance(context: Context): ShelfPulseDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    ShelfPulseDatabase::class.java,
                    "shelfpulse_inventory.db"
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)
                 .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
