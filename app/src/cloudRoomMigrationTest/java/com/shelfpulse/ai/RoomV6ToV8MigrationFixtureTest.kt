package com.shelfpulse.ai

import android.app.Instrumentation
import android.database.sqlite.SQLiteConstraintException
import android.net.ConnectivityManager
import android.os.Build
import android.util.Log
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.data.db.ShelfPulseDatabase
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Actual Room/SQLite migration on a uniquely named synthetic DB only.
 * Compiled legacy/current schema fixtures are pinned; no user's inventory,
 * signer migration, archive import, external media or model is accessed. */
@RunWith(AndroidJUnit4::class)
class RoomV6ToV8MigrationFixtureTest {
    private val instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation()

    @get:Rule
    val helper = MigrationTestHelper(instrumentation, ShelfPulseDatabase::class.java)

    private val statuses = listOf("QUEUED", "FAILED", "SENDING", "UNCERTAIN", "LOCAL_ONLY", "SYNCED")

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun scalar(db: SupportSQLiteDatabase, sql: String): Long = db.query(sql).use {
        check(it.moveToFirst())
        val value = it.getLong(0)
        check(!it.moveToNext())
        value
    }

    private fun marker(name: String) = Log.i("ShelfPulseRoomQA", "SHELFPULSE_ROOM_MIGRATION_" + name)

    @Test fun exactV6ToV8PreservesSyntheticInventory() {
        val target = instrumentation.targetContext
        val app = target.applicationContext as ShelfPulseApplication
        check(BuildConfig.MODEL_FREE && target.packageName == "com.shelfpulse.ai.emulator")
        check(Build.VERSION.SDK_INT == 35 && Build.SUPPORTED_ABIS.first() == "x86_64")
        fun offline() = checkNotNull(app.getSystemService(ConnectivityManager::class.java)).activeNetwork == null
        fun nativeUnmapped() = File("/proc/self/maps").useLines { lines ->
            lines.none { it.contains("lib_shelfpulse_native.so") }
        }
        check(offline() && nativeUnmapped() && !app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null)
        check(File(app.applicationInfo.nativeLibraryDir, "lib_shelfpulse_native.so").isFile)
        val assetRoot = "com.shelfpulse.ai.data.db.ShelfPulseDatabase"
        val testAssets = instrumentation.context.assets
        for ((version, expected) in mapOf(
            6 to "2756c58f896cd01c542c11c7e33a0ada6b6a87e6a08316877b3c7cf87556f1a2",
            8 to "d875a72c2267ff76b3fd68c6bfbfdafdee591ca53ae0ef7d8f836fa8f6c2df5b"
        )) {
            val bytes = testAssets.open("$assetRoot/$version.json").use { it.readNBytes(65_537) }
            check(bytes.size in 1..65_536 && sha256(bytes) == expected)
        }
        marker("EXACT_SCHEMAS_VERIFIED")

        // No hardcoded production inventory database name or global
        // getInstance() call: the uniquely named file is fixture-owned.
        val dbName = "room-migration-fixture-" + UUID.randomUUID() + ".db"
        check(!target.getDatabasePath(dbName).exists())
        var created = false
        try {
            helper.createDatabase(dbName, 6).use { old ->
                created = true
                check(old.version == 6)
                statuses.forEachIndexed { index, status ->
                    val id = (index + 1).toLong()
                    old.execSQL(
                        """INSERT INTO inventory_sessions(
                            id,timestamp,shelfLocation,totalCount,operatorNotes,mode,rawBoxCount,mergedBoxCount,
                            tileCount,durationMs,barcode,productName,expectedStock,unitPrice,syncStatus,lastSyncedAt,
                            photoPath,depthMultiplier) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                        arrayOf<Any?>(id, 1000L+id, "Synthetic shelf $id", 4, "Synthetic note $id",
                            "SNAP_AND_VERIFY", 3, 2, 1, 50L, "SKU-$id", "Synthetic product $id",
                            5, 1.25, status, 2000L+id, "/synthetic-fixture/photo-$id.jpg", 2)
                    )
                    old.execSQL(
                        "INSERT INTO product_catalog(barcode,name,brand,expectedStock,unitPrice,updatedAt) VALUES(?,?,?,?,?,?)",
                        arrayOf<Any?>("SKU-$id", "Synthetic product $id", "Fixture brand", 5, 1.25, 3000L+id)
                    )
                    for (recordIndex in 0..1) {
                        old.execSQL(
                            """INSERT INTO shelf_scan_records(
                                id,sessionId,x1,y1,x2,y2,confidence,classId,trackId,isManual,skuId,embeddingBlob)
                                VALUES(?,?,?,?,?,?,?,?,?,?,?,?)""",
                            arrayOf<Any?>(id*10+recordIndex, id, 0.125, 0.25, 0.5, 0.75,
                                if (recordIndex == 0) 0.75 else 0.0, 0, if (recordIndex == 0) 12 else -1,
                                recordIndex, if (recordIndex == 0) "SKU-$id" else null,
                                if (recordIndex == 0) byteArrayOf(1, 2, 3) else null)
                        )
                    }
                }
                check(scalar(old, "SELECT COUNT(*) FROM inventory_sessions") == 6L)
                check(scalar(old, "SELECT COUNT(*) FROM shelf_scan_records") == 12L)
                check(scalar(old, "SELECT COUNT(*) FROM product_catalog") == 6L)
                marker("V6_SYNTHETIC_DATA_SEEDED")
            }
            helper.runMigrationsAndValidate(dbName, 8, true,
                ShelfPulseDatabase.MIGRATION_6_7, ShelfPulseDatabase.MIGRATION_7_8).use { migrated ->
                check(migrated.version == 8)
                marker("V8_ROOM_SCHEMA_VALIDATED")
            }
            // Reopen through the actual generated Room builder, not a
            // lightweight stand-in. No destructive fallback.
            val room = Room.databaseBuilder(target, ShelfPulseDatabase::class.java, dbName)
                .addMigrations(ShelfPulseDatabase.MIGRATION_6_7, ShelfPulseDatabase.MIGRATION_7_8)
                .build()
            try {
                    val db = room.openHelper.writableDatabase
                    check(db.version == 8)
                    db.query("SELECT * FROM inventory_sessions ORDER BY id").use { c ->
                        for ((index, status) in statuses.withIndex()) {
                            val id = (index + 1).toLong()
                            check(c.moveToNext())
                            fun col(name: String) = c.getColumnIndexOrThrow(name)
                            check(c.getLong(col("id")) == id && c.getLong(col("timestamp")) == 1000L+id)
                            check(c.getString(col("shelfLocation")) == "Synthetic shelf $id" &&
                                c.getString(col("operatorNotes")) == "Synthetic note $id" &&
                                c.getString(col("mode")) == "SNAP_AND_VERIFY")
                            check(c.getInt(col("totalCount")) == 4 && c.getInt(col("depthMultiplier")) == 2 &&
                                c.getInt(col("rawBoxCount")) == 3 && c.getInt(col("mergedBoxCount")) == 2 &&
                                c.getInt(col("tileCount")) == 1 && c.getLong(col("durationMs")) == 50L)
                            check(c.getString(col("barcode")) == "SKU-$id" &&
                                c.getString(col("productName")) == "Synthetic product $id" &&
                                c.getInt(col("expectedStock")) == 5 && c.getDouble(col("unitPrice")) == 1.25)
                            check(c.getString(col("photoPath")) == "/synthetic-fixture/photo-$id.jpg")
                            check(c.isNull(col("syncConnectionId")) && c.getLong(col("syncRevision")) == 0L &&
                                c.isNull(col("syncRecipientLabel")))
                            if (index < 4) {
                                check(c.getString(col("syncStatus")) == "UNCERTAIN" && c.isNull(col("lastSyncedAt")))
                            } else {
                                check(c.getString(col("syncStatus")) == status &&
                                    c.getLong(col("lastSyncedAt")) == 2000L+id)
                            }
                        }
                        check(!c.moveToNext())
                    }
                    db.query("SELECT * FROM shelf_scan_records ORDER BY id").use { c ->
                        for (sessionId in 1L..6L) for (recordIndex in 0..1) {
                            check(c.moveToNext())
                            fun col(name: String) = c.getColumnIndexOrThrow(name)
                            check(c.getLong(col("id")) == sessionId*10+recordIndex &&
                                c.getLong(col("sessionId")) == sessionId)
                            check(c.getDouble(col("x1")) == 0.125 && c.getDouble(col("y1")) == 0.25 &&
                                c.getDouble(col("x2")) == 0.5 && c.getDouble(col("y2")) == 0.75)
                            check(c.getDouble(col("confidence")) == (if (recordIndex == 0) 0.75 else 0.0))
                            check(c.getInt(col("classId")) == 0 && c.getInt(col("isManual")) == recordIndex)
                            if (recordIndex == 0) {
                                check(c.getInt(col("trackId")) == 12 &&
                                    c.getString(col("skuId")) == "SKU-$sessionId" &&
                                    c.getBlob(col("embeddingBlob")).contentEquals(byteArrayOf(1, 2, 3)))
                            } else {
                                check(c.getInt(col("trackId")) == -1 && c.isNull(col("skuId")) &&
                                    c.isNull(col("embeddingBlob")))
                            }
                        }
                        check(!c.moveToNext())
                    }
                    db.query("SELECT barcode,name,brand,expectedStock,unitPrice,updatedAt FROM product_catalog ORDER BY barcode").use { c ->
                        for (id in 1L..6L) {
                            check(c.moveToNext())
                            check(c.getString(0) == "SKU-$id" && c.getString(1) == "Synthetic product $id" &&
                                c.getString(2) == "Fixture brand" && c.getInt(3) == 5 &&
                                c.getDouble(4) == 1.25 && c.getLong(5) == 3000L+id)
                        }
                        check(!c.moveToNext())
                    }
                    marker("REOPEN_EXACT_SESSIONS_RECORDS_CATALOG_RETAINED")
                    db.query("SELECT sessionId,connectionKey,recipientLabel FROM sync_uncertain_recipients ORDER BY sessionId").use { c ->
                        for (id in 1L..4L) {
                            check(c.moveToNext() && c.getLong(0) == id &&
                                c.getString(1) == "<unknown>" && c.isNull(2))
                        }
                        check(!c.moveToNext())
                    }
                    check(scalar(db, "SELECT COUNT(*) FROM sync_recipient_settlements") == 0L)
                    marker("LEGACY_PENDING_DELIVERY_UNCERTAINTY_PRESERVED")
                    // A pooled read can observe another connection's per-
                    // connection FK flag. Pin the actual writer with a
                    // transaction; never set or toggle foreign_keys here.
                    val outsideForeignKeys = scalar(db, "PRAGMA foreign_keys")
                    check(outsideForeignKeys in 0L..1L)
                    db.beginTransaction()
                    try {
                        check(db.inTransaction())
                        val writerForeignKeys = scalar(db, "PRAGMA foreign_keys")
                        Log.i("ShelfPulseRoomQA", "SHELFPULSE_ROOM_MIGRATION_FK_FLAGS outside=$outsideForeignKeys writer=$writerForeignKeys")
                        check(writerForeignKeys in 0L..1L)
                        db.query("PRAGMA foreign_key_check").use { check(!it.moveToFirst()) }

                        // Isolated post-migration synthetic row for constraint proof;
                        // never delete the six historical rows we verified.
                        db.execSQL(
                            """INSERT INTO inventory_sessions(id,timestamp,shelfLocation,totalCount,operatorNotes,mode,
                                rawBoxCount,mergedBoxCount,tileCount,durationMs,syncStatus,depthMultiplier,syncRevision)
                                VALUES(99,9999,'Fixture cascade',1,'','SNAP_AND_VERIFY',0,0,0,0,'LOCAL_ONLY',1,0)"""
                        )
                        db.execSQL("INSERT INTO sync_uncertain_recipients(sessionId,connectionKey) VALUES(99,'fixture')")
                        db.execSQL("INSERT INTO sync_recipient_settlements(sessionId,connectionKey,settledRevision,reviewedStatus,settledAt) VALUES(99,'fixture',1,'SYNCED',9999)")
                        db.execSQL("INSERT INTO shelf_scan_records(id,sessionId,x1,y1,x2,y2,confidence,classId,trackId,isManual) VALUES(999,99,0,0,1,1,0,0,-1,1)")
                        check(scalar(db, "SELECT COUNT(*) FROM inventory_sessions WHERE id=99") == 1L)
                        check(scalar(db, "SELECT COUNT(*) FROM shelf_scan_records WHERE sessionId=99") == 1L)
                        check(scalar(db, "SELECT COUNT(*) FROM sync_uncertain_recipients WHERE sessionId=99") == 1L)
                        check(scalar(db, "SELECT COUNT(*) FROM sync_recipient_settlements WHERE sessionId=99") == 1L)
                        db.execSQL("DELETE FROM inventory_sessions WHERE id=99")
                        val parentRemaining = scalar(db, "SELECT COUNT(*) FROM inventory_sessions WHERE id=99")
                        val scanRemaining = scalar(db, "SELECT COUNT(*) FROM shelf_scan_records WHERE sessionId=99")
                        val uncertainRemaining = scalar(db, "SELECT COUNT(*) FROM sync_uncertain_recipients WHERE sessionId=99")
                        val settlementRemaining = scalar(db, "SELECT COUNT(*) FROM sync_recipient_settlements WHERE sessionId=99")
                        var rejected = false
                        try {
                            db.execSQL("INSERT INTO sync_uncertain_recipients(sessionId,connectionKey) VALUES(9999,'fixture')")
                        } catch (_: SQLiteConstraintException) { rejected = true }
                        val orphanRows = scalar(db, "SELECT COUNT(*) FROM sync_uncertain_recipients WHERE sessionId=9999")
                        val violations = db.query("PRAGMA foreign_key_check").use { it.count }
                        // Record both actual write effects, even if a writer
                        // flag query said zero. Any failure rolls back this
                        // isolated probe transaction; never repair the flag.
                        Log.i("ShelfPulseRoomQA", "SHELFPULSE_ROOM_MIGRATION_FK_EFFECTS parent=$parentRemaining scan=$scanRemaining uncertain=$uncertainRemaining settlement=$settlementRemaining orphanRejected=$rejected orphanRows=$orphanRows violations=$violations")
                        check(writerForeignKeys == 1L && parentRemaining == 0L && scanRemaining == 0L &&
                            uncertainRemaining == 0L && settlementRemaining == 0L && rejected &&
                            orphanRows == 0L && violations == 0) { "Actual writer foreign key probe failed; rollback" }
                        check(scalar(db, "SELECT COUNT(*) FROM inventory_sessions") == 6L)
                        check(scalar(db, "SELECT COUNT(*) FROM shelf_scan_records") == 12L)
                        check(scalar(db, "SELECT COUNT(*) FROM sync_uncertain_recipients") == 4L)
                        check(scalar(db, "SELECT COUNT(*) FROM sync_recipient_settlements") == 0L)
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                    check(!db.inTransaction())
                    // Independently read committed postconditions, not only
                    // the transaction's own uncommitted view.
                    check(scalar(db, "SELECT COUNT(*) FROM inventory_sessions") == 6L)
                    check(scalar(db, "SELECT COUNT(*) FROM shelf_scan_records") == 12L)
                    check(scalar(db, "SELECT COUNT(*) FROM sync_uncertain_recipients") == 4L)
                    check(scalar(db, "SELECT COUNT(*) FROM sync_recipient_settlements") == 0L)
                    db.query("PRAGMA foreign_key_check").use { check(!it.moveToFirst()) }
                    check(offline() && nativeUnmapped() && !app.nativeEngine.modelReady.value && app.nativeEngine.detectorEpoch() == null)
                    marker("FOREIGN_KEYS_CASCADE_NO_MODEL_COMPLETE")
            } finally { room.close() }
        } finally {
            // Delete only this unique fixture DB after all explicit connections
            // close; a fresh disposable emulator is also destroyed by CI.
            if (created) check(target.deleteDatabase(dbName))
        }
    }
}
