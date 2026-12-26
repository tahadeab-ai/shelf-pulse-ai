package com.shelfpulse.ai.data.backup

import com.shelfpulse.ai.data.db.ProductCatalogEntity
import com.shelfpulse.ai.data.db.ShelfScanRecordEntity
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/**
 * Internal metadata frame for a future authenticated portable archive.
 * Not an export format on its own: only authenticated plaintext may be decoded.
 * Fixed positional fields (no maps, paths, extensible keys or duplicate fields).
 * Every allocation is bounded by the remaining frame and an independent limit.
 * Photo bytes are deliberately outside this frame.
 */
internal object PortableInventoryMetadataCodec {
    private const val MAGIC = 0x5350494D // SPIM
    const val MAX_METADATA_BYTES = 8 * 1024 * 1024
    private const val MAX_TEXT_BYTES = PortableInventorySnapshot.MAX_TEXT * 4

    fun encode(snapshot: PortableInventorySnapshot): ByteArray {
        snapshot.validate()
        val buffer = ByteArrayOutputStream()
        val bounded = object : OutputStream() {
            override fun write(value: Int) {
                require(buffer.size() < MAX_METADATA_BYTES) { "Backup metadata exceeds size limit" }
                buffer.write(value)
            }
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                require(length <= MAX_METADATA_BYTES - buffer.size()) { "Backup metadata exceeds size limit" }
                buffer.write(bytes, offset, length)
            }
        }
        DataOutputStream(bounded).use { out ->
            out.writeInt(MAGIC)
            // Re-exporting a legacy experimental manual-v1 graph must never
            // recreate a frame an older reader can silently mislabel.
            out.writeInt(PortableInventorySnapshot.canonicalVersion(snapshot.sessions))
            out.writeInt(snapshot.sessions.size)
            snapshot.sessions.forEach { s ->
                out.writeLong(s.id)
                out.writeLong(s.timestamp)
                out.text(s.shelfLocation)
                out.writeInt(s.totalCount)
                out.text(s.operatorNotes)
                out.text(s.mode)
                out.writeInt(s.rawBoxCount)
                out.writeInt(s.mergedBoxCount)
                out.writeInt(s.tileCount)
                out.writeLong(s.durationMs)
                out.optional(s.barcode) { out.text(it) }
                out.optional(s.productName) { out.text(it) }
                out.optional(s.expectedStock) { out.writeInt(it) }
                out.optional(s.unitPrice) { out.writeDouble(it) }
                out.writeInt(s.depthMultiplier)
                out.writeBoolean(s.hasPhoto)
                out.writeBoolean(s.priorDeliveryPossible)
            }
            out.writeInt(snapshot.records.size)
            snapshot.records.forEach { r ->
                out.writeLong(r.id)
                out.writeLong(r.sessionId)
                out.writeFloat(r.x1)
                out.writeFloat(r.y1)
                out.writeFloat(r.x2)
                out.writeFloat(r.y2)
                out.writeFloat(r.confidence)
                out.writeInt(r.classId)
                out.writeInt(r.trackId)
                out.writeBoolean(r.isManual)
                out.optional(r.skuId) { out.text(it) }
                out.optional(r.embeddingBlob) { out.writeInt(it.size); out.write(it) }
            }
            out.writeInt(snapshot.catalog.size)
            snapshot.catalog.forEach { c ->
                out.text(c.barcode)
                out.text(c.name)
                out.text(c.brand)
                out.writeInt(c.expectedStock)
                out.writeDouble(c.unitPrice)
                out.writeLong(c.updatedAt)
            }
            out.writeInt(snapshot.photos.size)
            snapshot.photos.forEach { p ->
                out.writeLong(p.sessionId)
                out.writeLong(p.byteCount)
                out.text(p.sha256)
            }
        }
        return buffer.toByteArray()
    }

    fun decodeAuthenticatedFrame(frame: ByteArray): PortableInventorySnapshot {
        require(frame.size <= MAX_METADATA_BYTES) { "Backup metadata exceeds size limit" }
        try {
            return DataInputStream(ByteArrayInputStream(frame)).use { input ->
                require(input.readInt() == MAGIC) { "Invalid backup metadata" }
                val version = input.readInt()
                require(PortableInventorySnapshot.isSupportedVersion(version)) { "Unsupported backup version" }
                val sessions = List(input.count(PortableInventorySnapshot.MAX_SESSIONS, 62)) {
                    PortableSession(
                        id = input.readLong(), timestamp = input.readLong(),
                        shelfLocation = input.text(), totalCount = input.readInt(),
                        operatorNotes = input.text(), mode = input.text(),
                        rawBoxCount = input.readInt(), mergedBoxCount = input.readInt(),
                        tileCount = input.readInt(), durationMs = input.readLong(),
                        barcode = input.optional { input.text() },
                        productName = input.optional { input.text() },
                        expectedStock = input.optional { input.readInt() },
                        unitPrice = input.optional { input.readDouble() },
                        depthMultiplier = input.readInt(), hasPhoto = input.strictBoolean(),
                        priorDeliveryPossible = input.strictBoolean()
                    )
                }
                val records = List(input.count(PortableInventorySnapshot.MAX_RECORDS, 47)) {
                    ShelfScanRecordEntity(
                        id = input.readLong(), sessionId = input.readLong(),
                        x1 = input.readFloat(), y1 = input.readFloat(), x2 = input.readFloat(),
                        y2 = input.readFloat(), confidence = input.readFloat(),
                        classId = input.readInt(), trackId = input.readInt(),
                        isManual = input.strictBoolean(), skuId = input.optional { input.text() },
                        embeddingBlob = input.optional { input.bytes(PortableInventorySnapshot.MAX_EMBEDDING_BYTES) }
                    )
                }
                val catalog = List(input.count(PortableInventorySnapshot.MAX_CATALOG, 32)) {
                    ProductCatalogEntity(
                        barcode = input.text(), name = input.text(), brand = input.text(),
                        expectedStock = input.readInt(), unitPrice = input.readDouble(),
                        updatedAt = input.readLong()
                    )
                }
                val photos = List(input.count(PortableInventorySnapshot.MAX_SESSIONS, 84)) {
                    PortablePhoto(input.readLong(), input.readLong(), input.text())
                }
                require(input.read() == -1) { "Unexpected trailing backup metadata" }
                PortableInventorySnapshot(version, sessions, records, catalog, photos).also { it.validate() }
            }
        } catch (_: IOException) {
            throw IllegalArgumentException("Invalid or truncated backup metadata")
        }
    }

    // The stream is always a ByteArrayInputStream; available() is exact here.
    private fun DataInputStream.count(max: Int, minBytesPerRecord: Int): Int {
        val count = readInt()
        require(count in 0..max && count <= available() / minBytesPerRecord) { "Invalid backup record count" }
        return count
    }

    private fun DataInputStream.bytes(max: Int): ByteArray {
        val length = readInt()
        require(length in 0..max && length <= available()) { "Invalid backup field length" }
        return ByteArray(length).also { readFully(it) }
    }

    private fun DataOutputStream.text(value: String) {
        require(value.length <= PortableInventorySnapshot.MAX_TEXT) { "Backup text exceeds size limit" }
        val encoded = Charsets.UTF_8.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .encode(CharBuffer.wrap(value))
        require(encoded.remaining() <= MAX_TEXT_BYTES) { "Backup text exceeds size limit" }
        val bytes = ByteArray(encoded.remaining())
        encoded.get(bytes)
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.text(): String {
        val value = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes(MAX_TEXT_BYTES))).toString()
        require(value.length <= PortableInventorySnapshot.MAX_TEXT) { "Backup text exceeds size limit" }
        return value
    }

    private fun DataInputStream.strictBoolean(): Boolean = when (readUnsignedByte()) {
        0 -> false
        1 -> true
        else -> throw IllegalArgumentException("Invalid backup boolean")
    }

    private fun <T : Any> DataOutputStream.optional(value: T?, writeValue: (T) -> Unit) {
        writeBoolean(value != null)
        if (value != null) writeValue(value)
    }

    private fun <T : Any> DataInputStream.optional(readValue: () -> T): T? =
        if (strictBoolean()) readValue() else null
}
