package com.shelfpulse.ai.data.backup

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlin.coroutines.cancellation.CancellationException

/** Only user-selected SAF documents can cross the private backup boundary. */
internal class PortableInventoryDocuments(private val context: Context) {
    private val resolver = context.contentResolver

    /**
     * Called only for the result of CreateDocument, never OpenDocument or an
     * automatic destination. Request truncation; providers can differ, so
     * close the output then verify the exact ciphertext by reading it back.
     * No automatic delete/retry on failure: a provider may retain a partial
     * document. Never report a verified backup if read-back is unavailable.
     */
    suspend fun writeNewDocument(
        selectedDocument: Uri,
        prepared: PreparedEncryptedInventoryBackup
    ) = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()
        try {
            requireSelectedDocument(selectedDocument)
            VerifiedBackupDocumentCopy.copy(
                prepared,
                openOutput = { resolver.openOutputStream(selectedDocument, "wt")
                    ?: throw IOException("Backup destination unavailable") },
                openInput = { resolver.openInputStream(selectedDocument)
                    ?: throw IOException("Backup verification unavailable") },
                checkCancelled = { job.ensureActive() }
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Provider exceptions can contain user-selected names or URIs.
            throw BackupDocumentWriteException()
        }
    }

    suspend fun prepareSelectedImport(
        selectedDocument: Uri, passphrase: CharArray, onCleanupFailure: () -> Unit = {}
    ): PreparedInventoryRestore {
        var prepared: PreparedInventoryRestore? = null
        try {
            return withContext(Dispatchers.IO) {
                requireSelectedDocument(selectedDocument)
                val job = currentCoroutineContext()
                val input = resolver.openInputStream(selectedDocument)
                    ?: throw IOException("Backup source unavailable")
                input.use {
                    PortableInventoryImport.prepare(context, it, passphrase, onCleanupFailure) { job.ensureActive() }
                        .also { result -> prepared = result }
                }
            }
        } catch (failure: Throwable) {
            // A cancelled withContext return must not strand plaintext import
            // staging after authentication succeeded but the handle was lost.
            try {
                withContext(NonCancellable + Dispatchers.IO) { prepared?.close() }
            } catch (_: Exception) {
                // Startup reaper may reclaim the known orphan. No raw
                // provider/path details are exposed to the UI.
                onCleanupFailure()
                android.util.Log.w("ShelfPulseBackup", "Private import staging cleanup incomplete")
            }
            if (failure is CancellationException) throw failure
            if (failure is Exception) throw IllegalArgumentException("Backup could not be authenticated or read")
            throw failure
        }
    }

    private fun requireSelectedDocument(uri: Uri) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isDocumentUri(context, uri)) {
            "Select a document using the system picker"
        }
    }
}

/** The caller should warn that an incomplete/unverified document may remain. */
internal class BackupDocumentWriteException :
    IOException("Backup document could not be written and verified")

/** Pure stream boundary, exercised without a real provider in unit tests. */
internal object VerifiedBackupDocumentCopy {
    fun copy(
        prepared: PreparedEncryptedInventoryBackup,
        openOutput: () -> OutputStream,
        openInput: () -> InputStream,
        checkCancelled: () -> Unit = {}
    ) {
        checkCancelled()
        openOutput().use { output -> prepared.copyTo(output, checkCancelled) }
        checkCancelled()
        openInput().use { input -> verify(input, prepared.sizeBytes, prepared.sha256, checkCancelled) }
        checkCancelled()
    }

    internal fun verify(
        input: InputStream,
        expectedBytes: Long,
        expectedSha256: String,
        checkCancelled: () -> Unit = {}
    ) {
        require(expectedBytes > 0 && expectedSha256.matches(Regex("[0-9a-f]{64}")))
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var count = 0L
        while (true) {
            checkCancelled()
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) throw IOException("Backup verification stopped")
            count += read.toLong()
            require(count <= expectedBytes) { "Backup size mismatch" }
            digest.update(buffer, 0, read)
        }
        val hash = digest.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        require(count == expectedBytes && hash == expectedSha256) { "Backup document verification failed" }
    }
}
