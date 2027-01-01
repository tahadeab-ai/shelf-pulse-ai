package com.shelfpulse.ai.ui.components

import com.shelfpulse.ai.R
import com.shelfpulse.ai.modeldownload.ModelCatalogContract
import com.shelfpulse.ai.nativebridge.ModelBuildProfile
import com.shelfpulse.ai.ui.NavigationTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelDownloadDialogTest {
    @Test
    fun entryOnlyInDownloadableHistoryLiveAndVideo() {
        ModelBuildProfile.values().forEach { profile ->
            NavigationTab.values().forEach { tab ->
                val expected = profile == ModelBuildProfile.DOWNLOADABLE_ENGINE_DORMANT &&
                    tab != NavigationTab.SNAP_VERIFY
                assertEquals(expected, modelDownloadEntryVisible(profile, tab))
            }
        }
    }

    @Test
    fun keylessStatusDoesNotClaimCatalogOrDownloadAvailable() {
        assertFalse(ModelCatalogContract.trustConfigured())
        assertEquals(R.string.model_download_no_trust, modelDownloadStatus(false))
        assertEquals(R.string.model_download_no_trust, modelDownloadStatus(ModelCatalogContract.trustConfigured()))
    }

    @Test
    fun provisionedKeyAloneStillDoesNotEnableDownloadOrInference() {
        assertEquals(R.string.model_download_not_enabled, modelDownloadStatus(true))
        assertTrue(ModelBuildProfile.DOWNLOADABLE_ENGINE_DORMANT.manualWorkspace)
        assertFalse(ModelBuildProfile.DOWNLOADABLE_ENGINE_DORMANT.permitsBundledModel)
        assertFalse(ModelBuildProfile.DOWNLOADABLE_ENGINE_DORMANT.permitsLegacyNativeDispatch)
    }
}
