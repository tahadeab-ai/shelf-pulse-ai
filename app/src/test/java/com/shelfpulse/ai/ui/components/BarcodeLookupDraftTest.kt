package com.shelfpulse.ai.ui.components

import com.shelfpulse.ai.data.remote.ProductLookupResult
import com.shelfpulse.ai.data.remote.ProductNotFoundException
import com.shelfpulse.ai.data.remote.InvalidProductLookupResponse
import com.shelfpulse.ai.data.remote.ProductLookupFailure
import com.shelfpulse.ai.data.remote.LookupFailureReason
import org.junit.Assert.*
import org.junit.Test

class BarcodeLookupDraftTest {
    private fun product(barcode: String, name: String = "Product $barcode", brand: String = "Brand $barcode") =
        ProductLookupResult(barcode, name, brand)

    @Test fun oldBarcodeResponseCannotOverwriteNewerPendingLookup() {
        val a = requireNotNull(BarcodeLookupDraft("A").beginLookup())
        val ticketA = requireNotNull(a.pending)
        val b = requireNotNull(a.editBarcode("B").beginLookup())
        val ticketB = requireNotNull(b.pending)
        assertNull(b.finishLookup(ticketA, product("A")))
        assertEquals(ticketB, b.pending)
        assertNull(b.finishLookup(ticketA, null))
        assertEquals(ticketB, b.pending)
        val result = requireNotNull(b.finishLookup(ticketB, product("B")))
        assertEquals("B", result.barcode)
        assertEquals("Product B", result.productName)
        assertEquals("Brand B", result.brand)
        assertNull(result.pending)
    }

    @Test fun barcodeRoundTripStillRejectsOldTicket() {
        val first = requireNotNull(BarcodeLookupDraft("A").beginLookup())
        val original = requireNotNull(first.pending)
        val second = requireNotNull(first.editBarcode("B").editBarcode("A").beginLookup())
        val fresh = requireNotNull(second.pending)
        assertNotEquals(original, fresh)
        assertNull(second.finishLookup(original, product("A")))
        assertEquals(fresh, second.pending)
        val result = requireNotNull(second.finishLookup(fresh, product("A")))
        assertEquals("Product A", result.productName)
    }

    @Test fun manualMetadataEditsInvalidateLookupWithoutErasingManualValues() {
        val pending = requireNotNull(BarcodeLookupDraft("A", "Manual original", "Manual brand").beginLookup())
        val ticket = requireNotNull(pending.pending)
        val name = pending.editName("Corrected name")
        assertNull(name.pending)
        assertNull(name.finishLookup(ticket, product("A")))
        assertEquals("Corrected name", name.productName)
        assertEquals("Manual brand", name.brand)
        val brand = pending.editBrand("Corrected brand")
        assertNull(brand.pending)
        assertNull(brand.finishLookup(ticket, product("A")))
        assertEquals("Manual original", brand.productName)
        assertEquals("Corrected brand", brand.brand)
    }

    @Test fun barcodeChangeOnlyClearsValuesStillOwnedByPreviousOnlineLookup() {
        val started = requireNotNull(BarcodeLookupDraft("A").beginLookup())
        val applied = requireNotNull(started.finishLookup(requireNotNull(started.pending), product("A")))
        val moved = applied.editBarcode("B")
        assertEquals("", moved.productName)
        assertEquals("", moved.brand)
        val edited = applied.editName("Manual name").editBarcode("B")
        assertEquals("Manual name", edited.productName)
        assertEquals("", edited.brand)
        val manual = BarcodeLookupDraft("A", "Manual name", "Manual brand").editBarcode("B")
        assertEquals("Manual name", manual.productName)
        assertEquals("Manual brand", manual.brand)
    }

    @Test fun mismatchedResponseAndFailureClearOnlyCurrentTicketWithoutApplyingMetadata() {
        val started = requireNotNull(BarcodeLookupDraft("A", "Manual name", "Manual brand").beginLookup())
        val ticket = requireNotNull(started.pending)
        val wrong = requireNotNull(started.finishLookup(ticket, product("B")))
        assertNull(wrong.pending)
        assertEquals("Manual name", wrong.productName)
        assertEquals("Manual brand", wrong.brand)
        val failed = requireNotNull(started.finishLookup(ticket, null))
        assertEquals(wrong, failed)
    }

    @Test fun normalizedWhitespaceDoesNotChangeRequestIdentityAndDuplicateIsBlocked() {
        val started = requireNotNull(BarcodeLookupDraft(" A ").beginLookup())
        val ticket = requireNotNull(started.pending)
        assertEquals("A", ticket.barcode)
        assertNull(started.beginLookup())
        val edited = started.editBarcode("A ")
        assertEquals(ticket, edited.pending)
        val accepted = requireNotNull(edited.finishLookup(ticket, product("A")))
        assertEquals("Product A", accepted.productName)
        assertNull(BarcodeLookupDraft("   ").beginLookup())
    }
    @Test fun currentTicketFailureClassificationDoesNotClaimAbsenceOrAlterManualData() {
        val started = requireNotNull(BarcodeLookupDraft("A", "Manual name", "Manual brand").beginLookup())
        val ticket = requireNotNull(started.pending)
        val failures = listOf(
            Result.failure<ProductLookupResult>(ProductNotFoundException()) to BarcodeLookupFailure.NOT_FOUND,
            Result.failure<ProductLookupResult>(InvalidProductLookupResponse()) to BarcodeLookupFailure.INVALID_RESPONSE,
            Result.failure<ProductLookupResult>(java.io.IOException("private network detail")) to BarcodeLookupFailure.UNAVAILABLE,
            Result.failure<ProductLookupResult>(RuntimeException("HTTP 503")) to BarcodeLookupFailure.UNAVAILABLE,
            Result.failure<ProductLookupResult>(NoSuchElementException("unconfirmed")) to BarcodeLookupFailure.UNAVAILABLE,
            Result.failure<ProductLookupResult>(ProductLookupFailure(LookupFailureReason.INVALID_BARCODE)) to BarcodeLookupFailure.INVALID_BARCODE,
            Result.failure<ProductLookupResult>(ProductLookupFailure(LookupFailureReason.BUSY)) to BarcodeLookupFailure.BUSY,
            Result.failure<ProductLookupResult>(ProductLookupFailure(LookupFailureReason.UNAVAILABLE)) to BarcodeLookupFailure.UNAVAILABLE,
            Result.success(product("B")) to BarcodeLookupFailure.INVALID_RESPONSE
        )
        for ((result, expected) in failures) {
            val matching = result.getOrNull()?.takeIf { it.barcode.trim() == ticket.barcode }
            assertNull(matching)
            val settled = requireNotNull(started.finishLookup(ticket, matching))
            assertEquals(expected, classifyBarcodeLookupFailure(result))
            assertNull(settled.pending)
            assertEquals("Manual name", settled.productName)
            assertEquals("Manual brand", settled.brand)
            val newer = requireNotNull(started.editBarcode("B").beginLookup())
            // The UI must return before setting any message for this old ticket.
            assertNull(newer.finishLookup(ticket, matching))
        }
    }
}
