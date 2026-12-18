package com.shelfpulse.ai

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shelfpulse.ai.data.db.ShelfPulseDatabase
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShelfPulseRoomMigrationTest {
    @Test fun version1To6() = verifyMigration(1)
    @Test fun version2To6() = verifyMigration(2)
    @Test fun version3To6() = verifyMigration(3)
    @Test fun version4To6() = verifyMigration(4)
    @Test fun version5To6() = verifyMigration(5)

    @Test fun version2ChainedTo6() = verifyMigration(2, chained = true)
    @Test fun version3ChainedTo6() = verifyMigration(3, chained = true)
    @Test fun version4ChainedTo6() = verifyMigration(4, chained = true)
    @Test fun version5ChainedTo6() = verifyMigration(5, chained = true)

    private fun verifyMigration(version: Int, chained: Boolean = false) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val suffix = if (chained) "-chained" else ""
        val name = "migration-fixture-v$version$suffix-${UUID.randomUUID()}.db"
        val file = context.getDatabasePath(name)
        assertFalse(file.exists())
        try {
            val parent = requireNotNull(file.parentFile)
            check(parent.isDirectory || parent.mkdirs())
            instrumentation.context.assets.open("room-migration/room-v$version$suffix.db").use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { legacy ->
                assertEquals(version, legacy.version)
                if (version >= 2) {
                    legacy.rawQuery("PRAGMA table_info(inventory_sessions)", null).use { rows ->
                        val nameColumn = rows.getColumnIndexOrThrow("name")
                        val defaultColumn = rows.getColumnIndexOrThrow("dflt_value")
                        var found = false
                        while (rows.moveToNext()) {
                            if (rows.getString(nameColumn) == "rawBoxCount") {
                                assertEquals(if (chained) "0" else null, rows.getString(defaultColumn))
                                found = true
                            }
                        }
                        assertTrue(found)
                    }
                }
                legacy.rawQuery("SELECT totalCount FROM inventory_sessions WHERE id=7", null).use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals(11, rows.getInt(0))
                    assertFalse(rows.moveToNext())
                }
            }
            val database = Room.databaseBuilder(context, ShelfPulseDatabase::class.java, name)
                .addMigrations(
                    ShelfPulseDatabase.MIGRATION_1_2, ShelfPulseDatabase.MIGRATION_2_3,
                    ShelfPulseDatabase.MIGRATION_3_4, ShelfPulseDatabase.MIGRATION_4_5,
                    ShelfPulseDatabase.MIGRATION_5_6,
                )
                .build()
            try {
                val db = database.openHelper.writableDatabase
                assertEquals(6, db.version)
                db.query(
                    "SELECT id,totalCount,operatorNotes,rawBoxCount,barcode,syncStatus,lastSyncedAt," +
                        "photoPath,depthMultiplier FROM inventory_sessions"
                ).use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals(7, rows.getInt(0))
                    assertEquals(11, rows.getInt(1))
                    assertEquals("Keep me", rows.getString(2))
                    assertEquals(if (version >= 2) 14 else 0, rows.getInt(3))
                    assertEquals(if (version >= 3) "SKU-1" else null, rows.getString(4))
                    assertEquals(if (version >= 4) "SYNCED" else "LOCAL_ONLY", rows.getString(5))
                    if (version >= 4) assertEquals(4567, rows.getInt(6)) else assertTrue(rows.isNull(6))
                    assertEquals(if (version >= 5) "synthetic/photo.jpg" else null, rows.getString(7))
                    assertEquals(1, rows.getInt(8))
                    assertFalse(rows.moveToNext())
                }
                db.query("SELECT id,sessionId,skuId,embeddingBlob FROM shelf_scan_records").use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals(9, rows.getInt(0))
                    assertEquals(7, rows.getInt(1))
                    assertEquals("SKU-1", rows.getString(2))
                    assertArrayEquals(byteArrayOf(1, 2), rows.getBlob(3))
                    assertFalse(rows.moveToNext())
                }
                db.query("SELECT barcode,name FROM product_catalog").use { rows ->
                    if (version >= 3) {
                        assertTrue(rows.moveToFirst())
                        assertEquals("SKU-1", rows.getString(0))
                        assertEquals("Synthetic item", rows.getString(1))
                    }
                    assertFalse(rows.moveToNext())
                }
                db.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
            } finally {
                database.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
