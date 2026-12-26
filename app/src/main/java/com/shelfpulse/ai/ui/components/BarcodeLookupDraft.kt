package com.shelfpulse.ai.ui.components

import com.shelfpulse.ai.data.remote.ProductLookupResult
import com.shelfpulse.ai.data.remote.ProductNotFoundException
import com.shelfpulse.ai.data.remote.ProductLookupFailure
import com.shelfpulse.ai.data.remote.LookupFailureReason

/** One explicit online lookup, bound to the exact normalized barcode at click. */
internal data class BarcodeLookupTicket(val sequence: Long, val barcode: String)

/**
 * Pure local SKU form state. A response may update metadata only if this
 * exact request is still pending and the operator has not changed the
 * barcode or edited either lookup-owned field. Store no network response
 * beyond the visible form values.
 */
internal data class BarcodeLookupDraft(
    val barcode: String = "",
    val productName: String = "",
    val brand: String = "",
    val pending: BarcodeLookupTicket? = null,
    private val requestSequence: Long = 0,
    private val autoName: Boolean = false,
    private val autoBrand: Boolean = false
) {
    fun editBarcode(value: String): BarcodeLookupDraft {
        if (barcode == value) return this
        if (barcode.trim() == value.trim()) return copy(barcode = value)
        // Metadata populated by the prior barcode lookup must not silently
        // become associated with another SKU. Preserve explicitly typed fields.
        return copy(barcode = value, productName = if (autoName) "" else productName,
            brand = if (autoBrand) "" else brand, pending = null, autoName = false, autoBrand = false)
    }

    fun editName(value: String): BarcodeLookupDraft =
        if (productName == value) this
        else copy(productName = value, pending = null, autoName = false)

    fun editBrand(value: String): BarcodeLookupDraft =
        if (brand == value) this
        else copy(brand = value, pending = null, autoBrand = false)

    fun beginLookup(): BarcodeLookupDraft? {
        val normalized = barcode.trim()
        if (normalized.isEmpty() || pending != null) return null
        check(requestSequence < Long.MAX_VALUE)
        val ticket = BarcodeLookupTicket(requestSequence + 1, normalized)
        return copy(pending = ticket, requestSequence = ticket.sequence)
    }

    /** Null means stale: even clearing the current progress/status is forbidden. */
    fun finishLookup(ticket: BarcodeLookupTicket, result: ProductLookupResult?): BarcodeLookupDraft? {
        if (pending != ticket || barcode.trim() != ticket.barcode) return null
        if (result == null || result.barcode.trim() != ticket.barcode) return copy(pending = null)
        return copy(productName = result.productName, brand = result.brand, pending = null,
            autoName = true, autoBrand = true)
    }
}

/** The UI must distinguish remote absence, unverified responses and failures to look up. */
internal enum class BarcodeLookupFailure { NOT_FOUND, INVALID_RESPONSE, UNAVAILABLE, INVALID_BARCODE, BUSY }

internal fun classifyBarcodeLookupFailure(result: Result<ProductLookupResult>): BarcodeLookupFailure =
    when (val issue = result.exceptionOrNull()) {
        is ProductNotFoundException -> BarcodeLookupFailure.NOT_FOUND
        is ProductLookupFailure -> when (issue.reason) {
            LookupFailureReason.INVALID_BARCODE -> BarcodeLookupFailure.INVALID_BARCODE
            LookupFailureReason.BUSY -> BarcodeLookupFailure.BUSY
            LookupFailureReason.INVALID_RESPONSE -> BarcodeLookupFailure.INVALID_RESPONSE
            LookupFailureReason.UNAVAILABLE -> BarcodeLookupFailure.UNAVAILABLE
        }
        null -> BarcodeLookupFailure.INVALID_RESPONSE
        else -> BarcodeLookupFailure.UNAVAILABLE
    }
