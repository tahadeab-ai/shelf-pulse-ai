package com.shelfpulse.ai

import com.shelfpulse.ai.nativebridge.ModelAssetFailure
import com.shelfpulse.ai.nativebridge.ModelStartupGate
import com.shelfpulse.ai.nativebridge.ModelStartupResult
import com.shelfpulse.ai.nativebridge.ModelStatus
import com.shelfpulse.ai.nativebridge.PackagedModelCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelStartupGateTest {
    private val usable = ModelStatus(true, "/model.param", "/model.bin")

    @Test
    fun unavailableOrIncompleteAssetsNeverInitializeNativeEngine() {
        val gate = ModelStartupGate()
        for (assets in listOf(ModelStatus(false), ModelStatus(true), usable.copy(binPath = ""))) {
            assertEquals(ModelStartupResult.ASSETS_UNAVAILABLE, gate.start({ assets }, { false }) { _, _ ->
                error("Incomplete assets must not start inference")
            })
        }
    }

    @Test
    fun preparationExceptionReturnsRetryableFailure() {
        val gate = ModelStartupGate()
        assertEquals(ModelStartupResult.ASSETS_UNAVAILABLE,
            gate.start({ throw java.io.IOException("unavailable") }, { false }) { _, _ ->
                error("Failed asset preparation must not start inference")
            })
        assertEquals(ModelStartupResult.READY, gate.start({ usable }, { false }) { _, _ -> true })
    }

    @Test
    fun exhaustedRepairSlotsAreDistinctAndNeverInitializeNativeEngine() {
        val gate = ModelStartupGate()
        for (assets in listOf(
            ModelStatus(false, failure = ModelAssetFailure.REPAIR_SLOTS_EXHAUSTED),
            usable.copy(failure = ModelAssetFailure.REPAIR_SLOTS_EXHAUSTED)
        )) {
            assertEquals(ModelStartupResult.REPAIR_SLOTS_EXHAUSTED,
                gate.start({ assets }, { false }) { _, _ -> error("Exhausted slots must not initialize") })
        }
        assertEquals(ModelStartupResult.REPAIR_SLOTS_EXHAUSTED,
            gate.start({ throw PackagedModelCache.RepairSlotsExhausted() }, { false }) { _, _ ->
                error("Exhausted slot exception must not initialize")
            })
        assertFalse(ModelStartupResult.REPAIR_SLOTS_EXHAUSTED.canRetry)
        assertTrue(ModelStartupResult.ASSETS_UNAVAILABLE.canRetry)
        assertTrue(ModelStartupResult.NATIVE_INIT_FAILED.canRetry)
        assertFalse(ModelStartupResult.READY.canRetry)
        // A future valid compatible bundle can still initialize; this typed
        // outcome is not a permanent process-wide veto.
        assertEquals(ModelStartupResult.READY, gate.start({ usable }, { false }) { _, _ -> true })
    }

    @Test
    fun failedNativeInitializationCanRetryWithSamePaths() {
        val gate = ModelStartupGate()
        assertEquals(ModelStartupResult.NATIVE_INIT_FAILED, gate.start({ usable }, { false }) { _, _ -> false })
        assertEquals(ModelStartupResult.READY, gate.start({ usable }, { false }) { param, bin ->
            assertEquals(usable.paramPath, param)
            assertEquals(usable.binPath, bin)
            true
        })
    }

    @Test
    fun successfulStartupIsReusedAcrossActivityRecreation() {
        val gate = ModelStartupGate()
        assertEquals(ModelStartupResult.READY, gate.start({ usable }, { false }) { _, _ -> true })
        assertEquals(ModelStartupResult.READY, gate.start({ error("Already prepared") }, { true }) { _, _ ->
            error("Do not replace a running native engine")
        })
    }

    @Test
    fun lostEngineReadinessRequiresRealReinitialization() {
        val gate = ModelStartupGate()
        var engineReady = false
        assertEquals(ModelStartupResult.READY, gate.start({ usable }, { engineReady }) { _, _ ->
            engineReady = true
            true
        })
        engineReady = false
        assertEquals(ModelStartupResult.NATIVE_INIT_FAILED,
            gate.start({ usable }, { engineReady }) { _, _ -> false })
        assertEquals(ModelStartupResult.READY, gate.start({ usable }, { engineReady }) { _, _ ->
            engineReady = true
            true
        })
    }
}
