// Compatibility harness: exact pre-manual source 4a7c23f569d164f13529194498d76b0d30f2bc5b.
// Only object/type names (and conflicting extension identifier) changed for co-compilation.
package com.shelfpulse.ai.data.backup

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Portable inventory-only encrypted archive v1. Uses JCA primitives; no
 * compression, archive-supplied filenames, credentials, or platform backup.
 *
 * Header: magic/version, random 128-bit salt and 64-bit nonce prefix.
 * Then bounded metadata length, authenticated metadata, one authenticated
 * photo per descriptor in metadata order, and an authenticated empty footer.
 * All frames bind the header, index, type, session ID and plaintext length.
 * The nonce is prefix || frame index; each frame uses a distinct index and
 * every export creates a new salt and prefix. No unauthenticated plaintext is
 * passed to staging. The fixed v1 KDF work factor cannot be chosen by input.
 *
 * Call off the main thread. Caller owns streams and must discard a partial
 * export. Import staging must be private and disposable; no database writes,
 * publication or use of staged photos before the whole read succeeds and the
 * user explicitly confirms restore. This is not yet wired to storage or UI.
 * Passphrase arrays are caller-owned and must be cleared by the caller.
 */
internal object LegacyPortableInventoryArchive {
    private const val MAGIC = 0x53504941 // SPIA
    private const val VERSION = 1
    private const val SALT_BYTES = 16
    private const val NONCE_PREFIX_BYTES = 8
    private const val TAG_BYTES = 16
    private const val HEADER_BYTES = 8 + SALT_BYTES + NONCE_PREFIX_BYTES
    private const val KDF_ITERATIONS = 600_000
    private const val METADATA = 1
    private const val PHOTO = 2
    private const val END = 3

    interface PhotoStaging {
        /** Synchronously copy verified bytes to isolated private staging only. */
        fun stage(descriptor: LegacyPortablePhoto, bytes: ByteArray)
        /** Remove all partial staging; must be safe even if nothing was staged. */
        fun discard()
    }

    fun write(
        output: OutputStream,
        passphrase: CharArray,
        snapshot: LegacyPortableInventorySnapshot,
        openPhoto: (Long) -> InputStream,
        checkCancelled: () -> Unit = {}
    ) {
        checkCancelled()
        val metadata = LegacyPortableInventoryMetadataCodec.encode(snapshot)
        try {
            val random = SecureRandom()
            val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
            val prefix = ByteArray(NONCE_PREFIX_BYTES).also(random::nextBytes)
            val header = ByteBuffer.allocate(HEADER_BYTES)
                .putInt(MAGIC).putInt(VERSION).put(salt).put(prefix).array()
            val key = deriveKey(passphrase, salt)
            checkCancelled()
            val out = DataOutputStream(output)
            out.write(header)
            out.writeInt(metadata.size)
            out.write(crypt(Cipher.ENCRYPT_MODE, key, header, 0, METADATA, 0L, metadata.size, metadata))
            snapshot.photos.forEachIndexed { i, descriptor ->
                checkCancelled()
                val bytes = ByteArray(descriptor.byteCount.toInt())
                try {
                    DataInputStream(openPhoto(descriptor.sessionId)).use { source ->
                        source.readFully(bytes)
                        require(source.read() == -1) { "Photo changed during backup" }
                    }
                    verifyPhoto(descriptor, bytes)
                    out.write(crypt(Cipher.ENCRYPT_MODE, key, header, i + 1, PHOTO,
                        descriptor.sessionId, bytes.size, bytes))
                } finally {
                    bytes.fill(0)
                }
            }
            checkCancelled()
            out.write(crypt(Cipher.ENCRYPT_MODE, key, header, snapshot.photos.size + 1, END,
                0L, 0, byteArrayOf()))
            out.flush()
        } finally {
            metadata.fill(0)
        }
    }

    /**
     * Returns the verified graph only after the footer and EOF are checked.
     * Wrong passphrase, malformed data, missing bytes or tampering never
     * return a graph. Every failure requests disposal of all staging.
     */
    fun read(
        input: InputStream,
        passphrase: CharArray,
        staging: PhotoStaging,
        checkCancelled: () -> Unit = {}
    ): LegacyPortableInventorySnapshot {
        try {
            checkCancelled()
            val source = DataInputStream(input)
            val header = ByteArray(HEADER_BYTES).also { source.readFully(it) }
            val fields = ByteBuffer.wrap(header)
            require(fields.int == MAGIC && fields.int == VERSION) { "Unsupported backup archive" }
            val salt = ByteArray(SALT_BYTES).also { fields.get(it) }
            val key = deriveKey(passphrase, salt)
            checkCancelled()
            val metadataSize = source.readInt()
            require(metadataSize in 1..LegacyPortableInventoryMetadataCodec.MAX_METADATA_BYTES) {
                "Invalid backup metadata length"
            }
            val metadata = readFrame(source, key, header, 0, METADATA, 0L, metadataSize)
            val snapshot = try {
                LegacyPortableInventoryMetadataCodec.decodeAuthenticatedFrame(metadata)
            } finally {
                metadata.fill(0)
            }
            snapshot.photos.forEachIndexed { i, descriptor ->
                checkCancelled()
                val bytes = readFrame(source, key, header, i + 1, PHOTO,
                    descriptor.sessionId, descriptor.byteCount.toInt())
                try {
                    verifyPhoto(descriptor, bytes)
                    staging.stage(descriptor, bytes)
                } finally {
                    bytes.fill(0)
                }
            }
            checkCancelled()
            readFrame(source, key, header, snapshot.photos.size + 1, END, 0L, 0)
            require(source.read() == -1) { "Unexpected trailing backup data" }
            checkCancelled()
            return snapshot
        } catch (failure: Throwable) {
            // Cancellation and fatal failures still request disposal. A
            // staging cleanup failure must never result in a successful read.
            val cleanupFailure = runCatching { staging.discard() }.exceptionOrNull()
            if (failure is GeneralSecurityException || failure is IOException ||
                failure is IllegalArgumentException) {
                throw IllegalArgumentException(if (cleanupFailure == null)
                    "Backup could not be authenticated or read"
                else "Backup could not be read; private staging could not be cleared")
            }
            if (cleanupFailure != null && cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
            throw failure
        }
    }

    private fun deriveKey(passphrase: CharArray, salt: ByteArray): SecretKey {
        require(passphrase.size in 12..256) { "Backup passphrase must be 12–256 characters" }
        val spec = PBEKeySpec(passphrase, salt, KDF_ITERATIONS, 256)
        try {
            val material = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return try {
                SecretKeySpec(material, "AES")
            } finally {
                material.fill(0)
            }
        } finally {
            spec.clearPassword()
        }
    }

    private fun readFrame(
        source: DataInputStream, key: SecretKey, header: ByteArray, index: Int,
        kind: Int, sessionId: Long, plaintextSize: Int
    ): ByteArray {
        require(plaintextSize in 0..LegacyPortableInventorySnapshot.MAX_PHOTO_BYTES.toInt()) {
            "Invalid backup frame length"
        }
        val encrypted = ByteArray(plaintextSize + TAG_BYTES).also { source.readFully(it) }
        val plaintext = crypt(Cipher.DECRYPT_MODE, key, header, index, kind, sessionId, plaintextSize, encrypted)
        require(plaintext.size == plaintextSize) { "Invalid backup frame length" }
        return plaintext
    }

    private fun crypt(
        mode: Int, key: SecretKey, header: ByteArray, index: Int, kind: Int,
        sessionId: Long, plaintextSize: Int, bytes: ByteArray
    ): ByteArray {
        require(index in 0..(LegacyPortableInventorySnapshot.MAX_SESSIONS + 1))
        val nonce = ByteBuffer.allocate(12)
            .put(header, HEADER_BYTES - NONCE_PREFIX_BYTES, NONCE_PREFIX_BYTES)
            .putInt(index).array()
        val aad = ByteBuffer.allocate(HEADER_BYTES + 20)
            .put(header).putInt(index).putInt(kind).putLong(sessionId).putInt(plaintextSize).array()
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, key, GCMParameterSpec(TAG_BYTES * 8, nonce))
            updateAAD(aad)
            doFinal(bytes)
        }
    }

    private fun verifyPhoto(descriptor: LegacyPortablePhoto, bytes: ByteArray) {
        val hex = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        require(bytes.size.toLong() == descriptor.byteCount && hex == descriptor.sha256) {
            "Photo does not match backup descriptor"
        }
    }
}
