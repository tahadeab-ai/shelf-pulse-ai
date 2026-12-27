package com.shelfpulse.ai.nativebridge

import com.shelfpulse.ai.BuildConfig
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class NativeManualBuildBoundaryTest {

    @Test
    fun constructionHonorsBuildFlagEvenWhenNativeWasRequested() {
        var loads = 0
        val engine = ShelfPulseNativeEngine(nativeRequested = true) { loads++ }
        assertEquals(if (BuildConfig.MODEL_FREE) 0 else 1, loads)
        assertFalse(engine.modelReady.value)
        assertNull(engine.detectorEpoch())
        assertNull(engine.modelEpoch())
    }

    @Test
    fun disabledEngineNeverLoadsOrAdmitsNativeInference() {
        val engine = ShelfPulseNativeEngine(nativeRequested = false) {
            fail("Disabled native engine must not load a shared library")
        }
        val bytes = ByteBuffer.allocateDirect(4)

        assertFalse(engine.initialize("unused.param", "unused.bin", useGpu = false))
        assertFalse(engine.setBackend(useGpu = true))
        assertNull(engine.detectRgba(bytes, 1, 1, 4, 0))
        val error = runCatching {
            engine.detectYuv(bytes, bytes, bytes, 1, 1, 1, 1, 1, 0)
        }.exceptionOrNull()
        assertTrue("Unavailable YUV inference must fail, not produce an empty result", error is IllegalStateException)
        assertEquals("AI inference unavailable in manual-only mode", error?.message)

        val owner = engine.claimFreshLiveOwner()
        assertNull(engine.modelEpochForLiveOwner(owner))
        assertNull(engine.claimFreshLiveOwner(1L) { error("Unavailable tracker was admitted") })
        assertNull(engine.claimVideoTracker(1L) { error("Unavailable video tracker was admitted") })
        assertNull(engine.runForModelEpoch(1L) { error("Unavailable model epoch ran") })
        assertNull(engine.runForDetectorEpoch(1L) { error("Unavailable detector epoch ran") })
        engine.resetTracker()
        engine.release()
        assertFalse(engine.modelReady.value)
        assertNull(engine.detectorEpoch())
        assertNull(engine.modelEpoch())
        assertNull(engine.activeVideoTrackerEpoch.value)
    }
}
