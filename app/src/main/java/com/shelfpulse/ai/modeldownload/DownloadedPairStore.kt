package com.shelfpulse.ai.modeldownload

import android.content.Context
import com.shelfpulse.ai.update.ReleaseContract
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException

/**
 * Private file transaction primitive, not an activation or network API.
 * Product code must derive the spec from the sealed VerifiedModelOffer,
 * persist its exact catalog receipt and require explicit user intent before
 * dispatching an actual transport. No such product callsite yet.
 */
private class DownloadPairSpec(
    val modelVersion: String,
    val receipt: ModelCatalogContract.Receipt,
    val paramSize: Long,
    val paramSha256: String,
    val binSize: Long,
    val binSha256: String,
    val rightsEvidenceSha256: String,
    val qualificationEvidenceSha256: String
) {
    init {
        require(Regex("(0|[1-9][0-9]{0,8})(\\.(0|[1-9][0-9]{0,8})){2}").matches(modelVersion))
        require(receipt.revision in 1..999_999_999_999_999_999L)
        require(paramSize in 1..ModelCatalogContract.MAX_PARAM && binSize in 1..ModelCatalogContract.MAX_BIN)
        for (digest in listOf(receipt.catalogSha256, paramSha256, binSha256,
                rightsEvidenceSha256, qualificationEvidenceSha256)) {
            require(Regex("[0-9a-f]{64}").matches(digest) && digest.any { it != '0' })
        }
    }

    companion object {
        fun fromVerifiedOffer(offer: VerifiedModelOffer, matchingReceipt: ModelCatalogContract.Receipt): DownloadPairSpec {
            require(offer.receipt == matchingReceipt)
            val d = offer.descriptor
            return DownloadPairSpec(d.version, matchingReceipt, d.paramSize, d.paramSha256,
                d.binSize, d.binSha256, d.rightsEvidenceSha256, d.qualificationEvidenceSha256)
        }
    }
}

/** Exact immutable downloaded paths only; not activation authority or engine-ready proof. */
internal data class PreparedDownloadedPair(val param: Path, val bin: Path, val receipt: Path)

internal object DownloadedPairStore {
    private const val ROOT = "downloaded_ncnn_v1"
    private const val LOCK = ".downloaded-pair.lock"
    private const val PENDING = "pending"
    private const val RECEIPT = "pair-receipt.txt"
    private const val MAX_RECEIPT = 1024
    private const val MAX_FINAL_PAIRS = 2
    private const val STORAGE_MARGIN = 32L * 1024L * 1024L
    private val param = ModelCatalogContract.PARAM_FILE
    private val bin = ModelCatalogContract.BIN_FILE
    private val finalName = Regex("pair-[0-9a-f]{64}-[0-9a-f]{64}")
    private val leaves = setOf(RECEIPT, param, bin)
    // Production namespace and process-level settlement are never exposed to
    // the synthetic fixture. An unconfirmed post-removal fsync cannot be
    // repaired merely by observing that the old pending path is absent.
    private class Scope(val rootName: String, val syncRoot: (Path) -> Unit) {
        val admission = AtomicBoolean(false)
        val uncertainCleanup = AtomicBoolean(false)
    }
    private val production = Scope(ROOT, ::forceDirectory)

    class CleanupPending : IllegalStateException("Downloaded model cleanup unconfirmed")
    class Rejected : IllegalStateException("Downloaded model pair not prepared")

    // Sole production admission: sealed verified offer + matching receipt.
    // Receipt equality is not proof of durable commitment; the future
    // trusted controller must persist/reprove the actual signed receipt
    // and explicit user intent before invoking this call. No consumer yet.
    fun prepare(context: Context, offer: VerifiedModelOffer, matchingReceipt: ModelCatalogContract.Receipt,
        check: () -> Unit, openParam: () -> InputStream, openBin: () -> InputStream): PreparedDownloadedPair {
        val spec = try { DownloadPairSpec.fromVerifiedOffer(offer, matchingReceipt) }
            catch (_: Exception) { throw Rejected() }
        return prepareInternal(production, context.filesDir.toPath(), spec, check, openParam, openBin)
    }

    // Explicit fixture-only inputs/results, physically distinct namespace
    // and independent process fence. They cannot issue a production offer,
    // open the real store namespace, or return PreparedDownloadedPair.
    internal data class SyntheticSpec(
        val modelVersion: String, val receipt: ModelCatalogContract.Receipt,
        val paramSize: Long, val paramSha256: String, val binSize: Long, val binSha256: String,
        val rightsEvidenceSha256: String, val qualificationEvidenceSha256: String
    )
    internal data class SyntheticPrepared(val param: Path, val bin: Path, val receipt: Path)
    internal class SyntheticFixture(private val rootSyncProbe: () -> Unit = {}) {
        private val scope = Scope("fixture_downloaded_ncnn_v1") { path ->
            rootSyncProbe()
            forceDirectory(path)
        }
        fun prepare(base: Path, fixture: SyntheticSpec, check: () -> Unit,
            openParam: () -> InputStream, openBin: () -> InputStream): SyntheticPrepared {
            val spec = try {
                DownloadPairSpec(fixture.modelVersion, fixture.receipt, fixture.paramSize, fixture.paramSha256,
                    fixture.binSize, fixture.binSha256, fixture.rightsEvidenceSha256, fixture.qualificationEvidenceSha256)
            } catch (_: Exception) { throw Rejected() }
            val result = prepareInternal(scope, base, spec, check, openParam, openBin)
            return SyntheticPrepared(result.param, result.bin, result.receipt)
        }
    }

    private fun prepareInternal(scope: Scope, filesDir: Path, spec: DownloadPairSpec, check: () -> Unit,
        openParam: () -> InputStream, openBin: () -> InputStream): PreparedDownloadedPair {
        try {
            if (scope.uncertainCleanup.get()) throw CleanupPending()
            check()
            val base = filesDir.toAbsolutePath().normalize()
            require(Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS) && base.toRealPath() == base)
            require(scope.admission.compareAndSet(false, true))
            try {
                if (scope.uncertainCleanup.get()) throw CleanupPending()
                val root = ownedDirectory(base.resolve(scope.rootName))
                return withLock(root) { prepareLocked(scope, root, spec, check, openParam, openBin) }
            } finally { scope.admission.set(false) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (pending: CleanupPending) {
            throw pending
        } catch (_: Exception) {
            // Never expose native filesystem/provider exception paths.
            if (scope.uncertainCleanup.get()) throw CleanupPending()
            throw Rejected()
        }
    }

    private fun ownedDirectory(path: Path): Path {
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
            try { Files.createDirectory(path) }
            catch (_: FileAlreadyExistsException) { /* validate actual entry */ }
        }
        directoryKey(path)
        return path
    }

    private fun attributes(path: Path): BasicFileAttributes =
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    private fun directoryKey(path: Path): Any {
        val attrs = attributes(path)
        require(attrs.isDirectory && path.toRealPath() == path)
        // Without a concrete identity, do not stage or reclaim.
        return requireNotNull(attrs.fileKey())
    }
    private fun fileKey(path: Path): Any {
        val attrs = attributes(path)
        require(attrs.isRegularFile && path.toRealPath() == path)
        // Fail closed on unsupported Unix link/identity metadata. Android
        // compatibility of this precise admission still needs qualification.
        val links = Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS) as? Number
        require(links?.toLong() == 1L)
        return requireNotNull(attrs.fileKey())
    }
    private fun forceDirectory(path: Path) {
        // Same-parent publication must be durable before success. On a
        // provider without directory fsync support, retain and HOLD.
        FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { it.force(true) }
    }

    private fun <T> withLock(root: Path, body: () -> T): T {
        val rootKey = directoryKey(root)
        val path = root.resolve(LOCK)
        if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) fileKey(path)
        FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS).use { channel ->
            val key = fileKey(path)
            val lock = requireNotNull(channel.tryLock())
            try {
                require(directoryKey(root) == rootKey && fileKey(path) == key)
                return body()
            } finally { lock.release() }
        }
    }

    private fun finalDirectoryName(spec: DownloadPairSpec) = "pair-${spec.paramSha256}-${spec.binSha256}"

    private fun rootNames(root: Path): Set<String> {
        val names = mutableSetOf<String>()
        Files.newDirectoryStream(root).use { stream ->
            for (entry in stream) {
                require(names.size < MAX_FINAL_PAIRS + 2)
                val name = entry.fileName.toString()
                require(name == LOCK || name == PENDING || finalName.matches(name))
                require(names.add(name))
                if (name == LOCK) fileKey(entry) else {
                    directoryKey(entry)
                    if (finalName.matches(name)) require(stageNames(entry) == leaves)
                }
            }
        }
        require(LOCK in names && names.count { finalName.matches(it) } <= MAX_FINAL_PAIRS)
        return names
    }
    private fun stageNames(path: Path): Set<String> {
        val names = mutableSetOf<String>()
        Files.newDirectoryStream(path).use { stream ->
            for (entry in stream) {
                require(names.size < leaves.size)
                val name = entry.fileName.toString()
                require(name in leaves && names.add(name))
                fileKey(entry)
            }
        }
        return names
    }

    // Canonical fixed-format receipt, bound to the exact signed catalog
    // revision/digest and model version, identity and both byte pins.
    private fun receiptBytes(spec: DownloadPairSpec): ByteArray =
        ("SHELFPULSE_DOWNLOADED_PAIR_V1\n" + ModelCatalogContract.MODEL_ID + "\n" +
            spec.modelVersion + "\n" + ModelCatalogContract.FORMAT + "\n" +
            ModelCatalogContract.ENGINE + "\n" + ModelCatalogContract.ABI + "\n" +
            spec.receipt.revision + "\n" + spec.receipt.catalogSha256 + "\n" +
            spec.paramSize + "\n" + spec.paramSha256 + "\n" + spec.binSize + "\n" +
            spec.binSha256 + "\n" + spec.rightsEvidenceSha256 + "\n" +
            spec.qualificationEvidenceSha256 + "\n").toByteArray(Charsets.US_ASCII)

    private fun readExactReceipt(path: Path, expected: ByteArray, check: () -> Unit) {
        require(expected.size in 1..MAX_RECEIPT && attributes(path).size() == expected.size.toLong())
        val key = fileKey(path)
        val buffer = ByteArrayOutputBounded(expected.size)
        Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { input ->
            ReleaseContract.copyExact(input, buffer, expected.size.toLong(), ReleaseContract.sha(expected), check)
        }
        require(buffer.bytes().contentEquals(expected) && fileKey(path) == key)
    }
    private class ByteArrayOutputBounded(size: Int) : java.io.ByteArrayOutputStream(size) {
        fun bytes() = toByteArray()
    }
    private object DiscardOutput : java.io.OutputStream() {
        override fun write(b: Int) = Unit
        override fun write(b: ByteArray, off: Int, len: Int) = Unit
    }
    private fun verifyFile(path: Path, expectedSize: Long, sha: String, check: () -> Unit) {
        require(attributes(path).size() == expectedSize)
        val key = fileKey(path)
        Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { input ->
            ReleaseContract.copyExact(input, DiscardOutput, expectedSize, sha, check)
        }
        require(fileKey(path) == key && attributes(path).size() == expectedSize)
    }

    // Minimal NCNN text parameter header sanity, not graph/engine
    // compatibility. Exact weight hash remains mandatory; actual load,
    // output shape, positive/negative smoke are separate gates.
    private fun verifyParamHeader(path: Path) {
        val key = fileKey(path)
        val prefix = ByteArray(128)
        val count = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { input ->
            var used = 0
            while (used < prefix.size) {
                val n = input.read(prefix, used, prefix.size - used)
                if (n == -1) break
                require(n in 1..(prefix.size - used))
                used += n
                if (prefix.take(used).count { it == 10.toByte() } >= 2) break
            }
            used
        }
        val firstTwoLF = prefix.take(count).withIndex().filter { it.value == 10.toByte() }.take(2).map { it.index }
        require(firstTwoLF.size == 2)
        val first = prefix.copyOfRange(0, firstTwoLF[0]).toString(Charsets.US_ASCII).removeSuffix("\r")
        val second = prefix.copyOfRange(firstTwoLF[0] + 1, firstTwoLF[1]).toString(Charsets.US_ASCII).removeSuffix("\r")
        require(first == "7767517" && Regex("[1-9][0-9]{0,4} [1-9][0-9]{0,4}").matches(second))
        val counts = second.split(" ").map { it.toInt() }
        require(counts.all { it in 1..4096 } && fileKey(path) == key)
    }
    private fun verifyPair(path: Path, spec: DownloadPairSpec, check: () -> Unit): PreparedDownloadedPair {
        val key = directoryKey(path)
        require(stageNames(path) == leaves)
        readExactReceipt(path.resolve(RECEIPT), receiptBytes(spec), check)
        verifyFile(path.resolve(param), spec.paramSize, spec.paramSha256, check)
        verifyParamHeader(path.resolve(param))
        verifyFile(path.resolve(bin), spec.binSize, spec.binSha256, check)
        require(directoryKey(path) == key && stageNames(path) == leaves)
        check()
        return PreparedDownloadedPair(path.resolve(param), path.resolve(bin), path.resolve(RECEIPT))
    }

    // Track every successfully created file identity before writing any
    // bytes. Failure before identity capture leaves an unknown leaf, so
    // reclamation refuses all entries rather than guessing ownership.
    private class OwnedStage(val path: Path, val key: Any) {
        val created = linkedMapOf<String, Any>()
        fun create(name: String): FileChannel {
            require(name in leaves && name !in created && directoryKey(path) == key)
            val output = FileChannel.open(path.resolve(name), StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
            try {
                created[name] = fileKey(path.resolve(name))
                return output
            } catch (failure: Throwable) {
                output.close()
                throw failure
            }
        }
        fun reprove(name: String) {
            require(directoryKey(path) == key && fileKey(path.resolve(name)) == created[name])
        }
        fun reclaimCurrentOnly() {
            require(!Files.notExists(path, LinkOption.NOFOLLOW_LINKS))
            require(directoryKey(path) == key && stageNames(path) == created.keys)
            // All known live identities proved before any deletion.
            for (name in created.keys) reprove(name)
            for (name in created.keys) {
                reprove(name)
                Files.delete(path.resolve(name))
                require(Files.notExists(path.resolve(name), LinkOption.NOFOLLOW_LINKS))
                forceDirectory(path)
            }
            require(directoryKey(path) == key && stageNames(path).isEmpty())
            Files.delete(path)
            require(Files.notExists(path, LinkOption.NOFOLLOW_LINKS))
        }
    }

    private fun prepareLocked(scope: Scope, root: Path, spec: DownloadPairSpec, check: () -> Unit,
        openParam: () -> InputStream, openBin: () -> InputStream): PreparedDownloadedPair {
        val rootKey = directoryKey(root)
        val names = rootNames(root)
        // Any stale pending state is quarantined. No auto-reaping or
        // alternate stage; explicit recovery is a separate reviewed action.
        require(PENDING !in names)
        val target = root.resolve(finalDirectoryName(spec))
        if (target.fileName.toString() in names) {
            val existing = verifyPair(target, spec, check)
            require(directoryKey(root) == rootKey && rootNames(root) == names)
            scope.syncRoot(root)
            check()
            return existing
        }
        require(names.count { finalName.matches(it) } < MAX_FINAL_PAIRS)
        require(root.toFile().usableSpace >= spec.paramSize + spec.binSize + STORAGE_MARGIN)
        check()
        val pending = root.resolve(PENDING)
        Files.createDirectory(pending)
        val stage = OwnedStage(pending, directoryKey(pending))
        var promoted = false
        try {
            val receipt = receiptBytes(spec)
            require(receipt.size in 1..MAX_RECEIPT)
            stage.create(RECEIPT).use { channel ->
                val bytes = ByteBuffer.wrap(receipt)
                while (bytes.hasRemaining()) {
                    check()
                    require(channel.write(bytes) > 0)
                }
                channel.force(true)
            }
            stage.reprove(RECEIPT)
            readExactReceipt(pending.resolve(RECEIPT), receipt, check)
            fun copy(name: String, size: Long, sha: String, open: () -> InputStream) {
                check()
                stage.create(name).use { channel ->
                    val output = Channels.newOutputStream(channel)
                    open().use { input ->
                        ReleaseContract.copyExact(input, output, size, sha, check)
                    }
                    channel.force(true)
                }
                stage.reprove(name)
                verifyFile(pending.resolve(name), size, sha, check)
            }
            copy(param, spec.paramSize, spec.paramSha256, openParam)
            verifyParamHeader(pending.resolve(param))
            copy(bin, spec.binSize, spec.binSha256, openBin)
            verifyPair(pending, spec, check)
            for (name in stage.created.keys) stage.reprove(name)
            forceDirectory(pending)
            check()
            require(directoryKey(root) == rootKey && rootNames(root) == names + PENDING &&
                directoryKey(pending) == stage.key && Files.notExists(target, LinkOption.NOFOLLOW_LINKS))
            // Same-parent no-replacement move, as in the existing packaged
            // cache. Do not use ATOMIC_MOVE (Java permits overwriting an
            // existing target with it). No portable guarantee of atomic
            // rename: after crash only a complete exact final pair qualifies.
            Files.move(pending, target)
            promoted = true
            require(directoryKey(target) == stage.key)
            for ((name,key) in stage.created) require(fileKey(target.resolve(name)) == key)
            scope.syncRoot(root)
            val verified = verifyPair(target, spec, check)
            require(directoryKey(root) == rootKey && rootNames(root) == names + target.fileName.toString())
            return verified
        } finally {
            if (!promoted) {
                // Only this invocation's exact partial stage, never stale
                // pending or unknown files. Failed reclaim leaves HOLD.
                var removed = false
                try {
                    require(directoryKey(root) == rootKey)
                    stage.reclaimCurrentOnly()
                    removed = true
                    scope.syncRoot(root)
                } catch (_: Exception) {
                    // A known pending directory is itself the durable HOLD.
                    // If it is gone, replaced, or cannot be reproved, the
                    // process must not admit another transaction even if
                    // the original operation reported only cancellation.
                    val retained = try {
                        directoryKey(root) == rootKey && directoryKey(pending) == stage.key
                    } catch (_: Exception) { false }
                    if (removed || !retained) scope.uncertainCleanup.set(true)
                }
            }
        }
    }
}
