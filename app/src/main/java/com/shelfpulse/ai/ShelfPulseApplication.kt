package com.shelfpulse.ai

import android.app.Application
import com.shelfpulse.ai.data.db.ShelfPulseDatabase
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

    lateinit var database: ShelfPulseDatabase
        private set

    lateinit var repository: InventoryRepository
        private set

    lateinit var nativeEngine: ShelfPulseNativeEngine
        private set

    override fun onCreate() {
        super.onCreate()
        database = ShelfPulseDatabase.getInstance(this)
        repository = InventoryRepository(database.inventoryDao(), database.productCatalogDao())
        nativeEngine = ShelfPulseNativeEngine()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { SyncPreferences(this@ShelfPulseApplication).readState() }
    }
}
