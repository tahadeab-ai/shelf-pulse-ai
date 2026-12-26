package com.shelfpulse.ai.ui.screens

import com.shelfpulse.ai.update.AppUpdater.Phase
import com.shelfpulse.ai.update.AppUpdater.Status
import org.junit.Assert.*
import org.junit.Test

class OtaInstallControlsTest {
    @Test fun sharedInstallReadyOffersReverificationWithoutRemovingExplicitInstallerAction() {
        // A different resumed Activity may observe this shared status. The
        // installer call remains owner-guarded; Verify can transfer ownership.
        assertEquals(listOf(OtaInstallControl.OPEN_INSTALLER, OtaInstallControl.VERIFY_AGAIN),
            otaInstallControls(Status(Phase.INSTALL_READY, cached = true)))
    }

    @Test fun permissionAndCachedRetryNeverOfferDirectInstaller() {
        assertEquals(listOf(OtaInstallControl.OPEN_SETTINGS, OtaInstallControl.VERIFY_AGAIN),
            otaInstallControls(Status(Phase.PERMISSION, cached = true)))
        for (phase in listOf(Phase.READY, Phase.INSTALLER_OPENED, Phase.INSTALLER_UNAVAILABLE, Phase.PROTECTED,
            Phase.CANCELLED, Phase.INVALID, Phase.FAILED)) {
            assertEquals(listOf(OtaInstallControl.VERIFY_AGAIN), otaInstallControls(Status(phase, cached = true)))
        }
    }

    @Test fun busyOrCleanupBlockedCannotVerifyOrReleaseHandoffSelection() {
        for (phase in listOf(Phase.CHECKING, Phase.DOWNLOADING, Phase.VERIFYING, Phase.CLEANUP_FAILED)) {
            val status = Status(phase, cached = true, handedOff = true)
            assertTrue(otaInstallControls(status).isEmpty())
            assertFalse(otaCanReleaseSelection(status))
        }
    }

    @Test fun selectionReleaseRequiresRetainedHandoffAndNeverOrdinaryCache() {
        assertTrue(otaCanReleaseSelection(Status(Phase.INSTALLER_OPENED, cached = true, handedOff = true)))
        assertTrue(otaCanReleaseSelection(Status(Phase.INSTALL_READY, cached = true, handedOff = true)))
        assertFalse(otaCanReleaseSelection(Status(Phase.READY, cached = true)))
        val retainedWithoutSelection = Status(Phase.PROTECTED)
        assertFalse(otaCanReleaseSelection(retainedWithoutSelection))
        assertTrue(otaInstallControls(retainedWithoutSelection).isEmpty())
    }
    @Test fun retainedRetryRemainsReachableAfterFeedSelectionOrProcessRestart() {
        for (phase in listOf(Phase.IDLE, Phase.AVAILABLE, Phase.PROTECTED, Phase.NO_FEED,
            Phase.WIFI_REQUIRED, Phase.RETAINED_UNAVAILABLE)) {
            val unselected = Status(phase)
            assertTrue(otaCanRetryRetained(unselected))
            assertTrue(otaInstallControls(unselected).isEmpty())
        }
    }

    @Test fun retainedRetryDoesNotReplaceSelectedCacheOrBypassBusyCleanupGate() {
        for (phase in listOf(Phase.CHECKING, Phase.DOWNLOADING, Phase.VERIFYING, Phase.CLEANUP_FAILED))
            assertFalse(otaCanRetryRetained(Status(phase)))
        val selected = Status(Phase.READY, cached = true, handedOff = true, retainedSelection = true)
        assertFalse(otaCanRetryRetained(selected))
        assertEquals(listOf(OtaInstallControl.VERIFY_AGAIN), otaInstallControls(selected))
    }
}
