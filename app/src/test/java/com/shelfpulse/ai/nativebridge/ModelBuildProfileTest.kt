package com.shelfpulse.ai.nativebridge

import com.shelfpulse.ai.BuildConfig
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ModelBuildProfileTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun legacyAndDormantBuildProfilesRemainDistinct() {
        val packaged = ModelBuildProfile.fromFlags(false, false)
        val manual = ModelBuildProfile.fromFlags(true, false)
        val downloadable = ModelBuildProfile.fromFlags(false, true)
        assertEquals(ModelBuildProfile.PACKAGED, packaged)
        assertEquals(ModelBuildProfile.MANUAL_ONLY, manual)
        assertEquals(ModelBuildProfile.DOWNLOADABLE_ENGINE_DORMANT, downloadable)
        assertFalse(packaged.manualWorkspace)
        assertTrue(packaged.permitsBundledModel)
        assertTrue(packaged.permitsLegacyNativeDispatch)
        for (profile in listOf(manual, downloadable)) {
            assertTrue(profile.manualWorkspace)
            assertFalse(profile.permitsBundledModel)
            assertFalse(profile.permitsLegacyNativeDispatch)
        }
        try {
            ModelBuildProfile.fromFlags(true, true)
            fail("Conflicting build flags admitted")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun dormantAndManualProfilesDoNotReadOrOverwriteExistingModelFiles() {
        // Test-owned inert bytes only; no actual weights and no user path.
        val oldModel = File(temporary.root, "existing-model")
        val oldBytes = byteArrayOf(7, 5, 3)
        oldModel.writeBytes(oldBytes)
        val expectedNames = temporary.root.listFiles()!!.map { it.name }.toSet()
        for (profile in listOf(ModelBuildProfile.MANUAL_ONLY, ModelBuildProfile.DOWNLOADABLE_ENGINE_DORMANT)) {
            var prepareCalls = 0
            repeat(2) {
                val result = profile.prepareBundledIfAllowed {
                    prepareCalls++
                    oldModel.writeBytes(byteArrayOf(9))
                    error("Packaged callback unavailable")
                }
                assertFalse(result.isReady)
                assertNull(result.paramPath)
                assertNull(result.binPath)
            }
            assertEquals(0, prepareCalls)
            assertArrayEquals(oldBytes, oldModel.readBytes())
            assertEquals(expectedNames, temporary.root.listFiles()!!.map { it.name }.toSet())
        }
    }

    @Test fun packagedProfileStillDelegatesExactlyToExistingAdmission() {
        val missing = ModelStatus(isReady = false, errorMessage = "synthetic missing")
        val failed = ModelStatus(isReady = false, errorMessage = "synthetic failed",
            failure = ModelAssetFailure.REPAIR_SLOTS_EXHAUSTED)
        var calls = 0
        for (expected in listOf(missing,failed)) {
            val actual = ModelBuildProfile.PACKAGED.prepareBundledIfAllowed {
                calls++
                expected
            }
            assertSame(expected, actual)
        }
        assertEquals(2, calls)
    }

    @Test fun selectedActualManualDevelopmentFlagsCannotLoadOrDispatchLegacyNative() {
        val profile = ModelBuildProfile.current
        assertEquals(ModelBuildProfile.fromFlags(BuildConfig.MODEL_FREE, BuildConfig.DOWNLOADABLE_ENGINE), profile)
        // Run this test under the existing manual and new downloadable
        // build flags as separate hosted tasks. Ordinary packaged CI does
        // not claim dormant native constructor coverage.
        if (profile == ModelBuildProfile.PACKAGED) return
        var loads = 0
        val engine = ShelfPulseNativeEngine(true) { loads++ }
        assertEquals(0, loads)
        assertFalse(engine.modelReady.value)
        assertFalse(engine.initialize("synthetic-param", "synthetic-bin", false))
        assertFalse(engine.setBackend(false))
        engine.release()
        assertFalse(engine.modelReady.value)
        assertEquals(0, loads)
    }
}
