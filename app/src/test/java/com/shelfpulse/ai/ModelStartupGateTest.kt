package com.shelfpulse.ai

import com.shelfpulse.ai.nativebridge.ModelStartupGate
import com.shelfpulse.ai.nativebridge.ModelStartupResult
import com.shelfpulse.ai.nativebridge.ModelStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelStartupGateTest {
    private val usable = ModelStatus(true, "/model.param", "/model.bin")

    @Test
    fun unavailableOrIncompleteAssetsNeverInitializeNativeEngine() {
        val gate = ModelStartupGate()
        for (assets in listOf(ModelStatus(false), ModelStatus(true), usable.copy(binPath = ""))) {
            assertEquals(ModelStartupResult.ASSETS_UNAVAILABLE, gate.start({ assets }) { _, _ ->
                error("Incomplete assets must not start inference")
            })
        }
    }

    @Test
    fun preparationExceptionReturnsRetryableFailure() {
        val gate = ModelStartupGate()
        assertEquals(ModelStartupResult.ASSETS_UNAVAILABLE,
            gate.start({ throw java.io.IOException("unavailable") }) { _, _ ->
                error("Failed asset preparation must not start inference")
            })
        assertEquals(ModelStartupResult.READY, gate.start({ usable }) { _, _ -> true })
    }

    @Test
    fun failedNativeInitializationCanRetryWithSamePaths() {
        val gate = ModelStartupGate()
        assertEquals(ModelStartupResult.NATIVE_INIT_FAILED, gate.start({ usable }) { _, _ -> false })
        assertEquals(ModelStartupResult.READY, gate.start({ usable }) { param, bin ->
            assertEquals(usable.paramPath, param)
            assertEquals(usable.binPath, bin)
            true
        })
    }

    @Test
    fun successfulStartupIsReusedAcrossActivityRecreation() {
        val gate = ModelStartupGate()
        assertEquals(ModelStartupResult.READY, gate.start({ usable }) { _, _ -> true })
        assertEquals(ModelStartupResult.READY, gate.start({ error("Already prepared") }) { _, _ ->
            error("Do not replace a running native engine")
        })
    }
}
