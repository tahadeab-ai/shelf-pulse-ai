package com.shelfpulse.ai

import android.app.Application
import android.util.Log
import com.shelfpulse.ai.data.backup.PortableBackupStagingRegistry
import com.shelfpulse.ai.data.backup.RoomPortableInventoryRestore
import com.shelfpulse.ai.data.db.ShelfPulseDatabase
import com.shelfpulse.ai.data.export.AnnotatedShareCache
import com.shelfpulse.ai.data.repository.InventoryRepository
import com.shelfpulse.ai.nativebridge.ModelStartupGate
import com.shelfpulse.ai.nativebridge.ShelfPulseNativeEngine
import com.shelfpulse.ai.data.sync.SyncPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class ShelfPulseApplication : Application() {

    val modelStartupGate = ModelStartupGate()
    internal val appUpdater by lazy { com.shelfpulse.ai.update.AppUpdater(this) }

    lateinit var database: ShelfPulseDatabase
        private set

    lateinit var repository: InventoryRepository
        private set

    lateinit var nativeEngine: ShelfPulseNativeEngine
        private set

    override fun onCreate() {
        super.onCreate()
        database = ShelfPulseDatabase.getInstance(this)
        repository = InventoryRepository(database.inventoryDao(), database.productCatalogDao(), database, filesDir)
        nativeEngine = ShelfPulseNativeEngine()
        val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        applicationScope.launch {
            val prefs = SyncPreferences(this@ShelfPulseApplication)
            prefs.readState()
            runCatching { repository.reconcileRetiredQueuedRows(prefs) }
                .onFailure { Log.w("ShelfPulseSync", "Local queue reconciliation incomplete") }
        }
        applicationScope.launch {
            runCatching { AnnotatedShareCache.pruneExpired(cacheDir) }
                .onFailure { Log.w("ShelfPulseExport", "Annotated share cache cleanup incomplete") }
            runCatching { AnnotatedShareCache.pruneExpiredReports(cacheDir) }
                .onFailure { Log.w("ShelfPulseExport", "Text report share cache cleanup incomplete") }
        }
        applicationScope.launch {
            runCatching { PortableBackupStagingRegistry.reapOrphans(noBackupFilesDir) }
                .onFailure { Log.w("ShelfPulseBackup", "Private backup staging cleanup incomplete") }
        }
        applicationScope.launch {
            runCatching { repository.reconcileUnreferencedSessionPhotos() }
                .onFailure { Log.w("ShelfPulseBackup", "Private session photo cleanup incomplete") }
        }
        applicationScope.launch {
            runCatching { RoomPortableInventoryRestore(database, filesDir).reconcileUnreferencedPhotos() }
                .onFailure { Log.w("ShelfPulseBackup", "Private restore photo cleanup incomplete") }
        }
    }
}
